#include <limits.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include <fontconfig/fontconfig.h>
#include <ft2build.h>
#include FT_FREETYPE_H
#include <hb.h>
#include <hb-ft.h>

#include <GL/gl.h>
#include <SDL3/SDL_video.h>

#ifndef GL_R8
#define GL_R8 0x8229
#endif
#ifndef GL_RED
#define GL_RED 0x1903
#endif
#ifndef GL_CLAMP_TO_EDGE
#define GL_CLAMP_TO_EDGE 0x812F
#endif
#ifndef GL_UNPACK_ROW_LENGTH
#define GL_UNPACK_ROW_LENGTH 0x0CF2
#endif
#ifndef GL_UNPACK_ALIGNMENT
#define GL_UNPACK_ALIGNMENT 0x0CF5
#endif

#define TERMA_MAX_FACES 128u
#define TERMA_MAX_GLYPH_DIM 2048u

#define TERMA_FONT_OK 0
#define TERMA_FONT_ERR -1
#define TERMA_FONT_OOM -2
#define TERMA_FONT_NEED_MORE 1

typedef struct {
    char *path;
    int face_index;
    FT_Face ft_face;
    hb_font_t *hb_font;
    int load_attempted;
    int load_failed;
} TermaFontFace;

typedef struct {
    FT_Library ft_lib;
    hb_buffer_t *hb_buf;
    TermaFontFace faces[TERMA_MAX_FACES];
    size_t face_count;
    uint16_t style_face[4]; /* 0=regular, 1=bold, 2=italic, 3=bold-italic */
    float size_pt;
    float dpi_scale;
    int32_t cell_w;
    int32_t cell_h;
    int32_t baseline;
    uint8_t *scratch;
    size_t scratch_cap;
} TermaFontCtx;

typedef struct {
    uint32_t glyph_id;
    uint32_t cluster;
    int16_t x_offset;
    int16_t y_offset;
    int16_t x_advance;
} TermaHbGlyphOut;

typedef struct {
    const uint8_t *pixels;
    uint32_t width;
    uint32_t height;
    int32_t bearing_x;
    int32_t bearing_y;
} TermaGlyphBitmap;

static int32_t terma_round_f26_6(FT_Pos v) {
    if (v >= 0) {
        return (int32_t)((v + 32) / 64);
    }
    return (int32_t)((v - 32) / 64);
}

static int32_t terma_ceil_f26_6(FT_Pos v) {
    if (v >= 0) {
        return (int32_t)((v + 63) / 64);
    }
    return (int32_t)(v / 64);
}

static int16_t terma_clamp_i16(int32_t v) {
    if (v < -32768) return -32768;
    if (v > 32767) return 32767;
    return (int16_t)v;
}

static char *terma_dup_cstr(const char *src) {
    size_t len = strlen(src);
    char *copy = (char *)malloc(len + 1u);
    if (!copy) return NULL;
    memcpy(copy, src, len + 1u);
    return copy;
}

static int terma_find_or_add_face(TermaFontCtx *ctx, const char *path, int face_index, uint16_t *out_idx) {
    if (!path || path[0] == '\0') return TERMA_FONT_ERR;

    for (size_t i = 0; i < ctx->face_count; i++) {
        if (ctx->faces[i].face_index == face_index && strcmp(ctx->faces[i].path, path) == 0) {
            if (out_idx) *out_idx = (uint16_t)i;
            return TERMA_FONT_OK;
        }
    }

    if (ctx->face_count >= TERMA_MAX_FACES) {
        if (out_idx) *out_idx = 0;
        return TERMA_FONT_ERR;
    }

    char *copy = terma_dup_cstr(path);
    if (!copy) return TERMA_FONT_OOM;

    size_t idx = ctx->face_count++;
    memset(&ctx->faces[idx], 0, sizeof(TermaFontFace));
    ctx->faces[idx].path = copy;
    ctx->faces[idx].face_index = face_index;
    if (out_idx) *out_idx = (uint16_t)idx;
    return TERMA_FONT_OK;
}

static int terma_extract_pat_file(FcPattern *pat, const char **out_path, int *out_index) {
    FcChar8 *file = NULL;
    if (FcPatternGetString(pat, FC_FILE, 0, &file) != FcResultMatch || !file) {
        return 0;
    }
    int index = 0;
    if (FcPatternGetInteger(pat, FC_INDEX, 0, &index) != FcResultMatch || index < 0) {
        index = 0;
    }
    *out_path = (const char *)file;
    *out_index = index;
    return 1;
}

static FcPattern *terma_build_query_pattern(const char *family, int weight, int slant) {
    FcPattern *pat = FcPatternCreate();
    if (!pat) return NULL;

    const char *req = (family && family[0] != '\0') ? family : "monospace";
    if (!FcPatternAddString(pat, FC_FAMILY, (const FcChar8 *)req)) {
        FcPatternDestroy(pat);
        return NULL;
    }
    if (!FcPatternAddInteger(pat, FC_WEIGHT, weight) ||
        !FcPatternAddInteger(pat, FC_SLANT, slant) ||
        !FcPatternAddBool(pat, FC_SCALABLE, FcTrue)) {
        FcPatternDestroy(pat);
        return NULL;
    }

    FcConfigSubstitute(NULL, pat, FcMatchPattern);
    FcDefaultSubstitute(pat);
    return pat;
}

static int terma_apply_face_size(FT_Face face, float size_pt, float dpi_scale) {
    double char_size_d = (double)size_pt * 64.0;
    if (char_size_d < 64.0) char_size_d = 64.0;
    if (char_size_d > 32768.0) char_size_d = 32768.0;
    FT_F26Dot6 char_size = (FT_F26Dot6)(char_size_d + 0.5);

    double dpi_d = 96.0 * (double)dpi_scale;
    if (dpi_d < 1.0) dpi_d = 1.0;
    if (dpi_d > 4096.0) dpi_d = 4096.0;
    FT_UInt dpi = (FT_UInt)(dpi_d + 0.5);

    if (FT_Set_Char_Size(face, 0, char_size, dpi, dpi) == 0) {
        return 1;
    }

    if (face->num_fixed_sizes > 0 && face->available_sizes != NULL) {
        double target_px = (double)size_pt * dpi_d / 72.0;
        int best_idx = 0;
        double best_diff = 1e9;
        for (int i = 0; i < face->num_fixed_sizes; i++) {
            double h = (double)face->available_sizes[i].height;
            double diff = h > target_px ? (h - target_px) : (target_px - h);
            if (diff < best_diff) {
                best_diff = diff;
                best_idx = i;
            }
        }
        if (FT_Select_Size(face, best_idx) == 0) {
            return 1;
        }
    }

    return 0;
}

static int terma_ensure_face_loaded(TermaFontCtx *ctx, size_t idx) {
    if (idx >= ctx->face_count) return 0;
    TermaFontFace *f = &ctx->faces[idx];
    if (f->load_attempted) {
        return !f->load_failed && f->ft_face != NULL && f->hb_font != NULL;
    }
    f->load_attempted = 1;

    FT_Face ft_face = NULL;
    if (FT_New_Face(ctx->ft_lib, f->path, (FT_Long)f->face_index, &ft_face) != 0 || !ft_face) {
        f->load_failed = 1;
        return 0;
    }

    if (!terma_apply_face_size(ft_face, ctx->size_pt, ctx->dpi_scale)) {
        FT_Done_Face(ft_face);
        f->load_failed = 1;
        return 0;
    }

    hb_font_t *hb_font = hb_ft_font_create_referenced(ft_face);
    if (!hb_font) {
        FT_Done_Face(ft_face);
        f->load_failed = 1;
        return 0;
    }
    hb_ft_font_set_load_flags(hb_font, FT_LOAD_DEFAULT);

    f->ft_face = ft_face;
    f->hb_font = hb_font;
    return 1;
}

static void terma_compute_cell_metrics(TermaFontCtx *ctx) {
    FT_Face face = ctx->faces[0].ft_face;
    const FT_Size_Metrics *m = &face->size->metrics;

    int32_t ascent = terma_ceil_f26_6(m->ascender);
    int32_t descent = m->descender < 0 ? terma_ceil_f26_6(-m->descender) : 0;
    int32_t height = terma_ceil_f26_6(m->height);

    int32_t cell_h = height;
    if (ascent + descent > cell_h) cell_h = ascent + descent;
    if (cell_h < 1) cell_h = 1;

    int32_t baseline = ascent;
    if (baseline < 1) baseline = 1;
    if (baseline > cell_h) baseline = cell_h;

    int32_t cell_w = 0;
    if (FT_Load_Char(face, 'M', FT_LOAD_DEFAULT) == 0 && face->glyph->advance.x > 0) {
        cell_w = terma_round_f26_6(face->glyph->advance.x);
    } else if (FT_Load_Char(face, '0', FT_LOAD_DEFAULT) == 0 && face->glyph->advance.x > 0) {
        cell_w = terma_round_f26_6(face->glyph->advance.x);
    } else if (FT_Load_Char(face, ' ', FT_LOAD_DEFAULT) == 0 && face->glyph->advance.x > 0) {
        cell_w = terma_round_f26_6(face->glyph->advance.x);
    } else if (m->max_advance > 0) {
        cell_w = terma_round_f26_6(m->max_advance);
    }
    if (cell_w < 1) {
        cell_w = cell_h / 2;
        if (cell_w < 1) cell_w = 1;
    }

    ctx->cell_w = cell_w;
    ctx->cell_h = cell_h;
    ctx->baseline = baseline;
}

static int terma_ensure_scratch(TermaFontCtx *ctx, size_t needed) {
    if (needed <= ctx->scratch_cap) return 1;
    size_t cap = ctx->scratch_cap > 0 ? ctx->scratch_cap : 1024u;
    while (cap < needed) {
        if (cap > SIZE_MAX / 2u) {
            cap = needed;
            break;
        }
        cap *= 2u;
    }
    uint8_t *buf = (uint8_t *)realloc(ctx->scratch, cap);
    if (!buf) return 0;
    ctx->scratch = buf;
    ctx->scratch_cap = cap;
    return 1;
}

void terma_font_destroy(void *handle) {
    if (!handle) return;
    TermaFontCtx *ctx = (TermaFontCtx *)handle;

    for (size_t i = 0; i < ctx->face_count; i++) {
        if (ctx->faces[i].hb_font) {
            hb_font_destroy(ctx->faces[i].hb_font);
        }
        if (ctx->faces[i].ft_face) {
            FT_Done_Face(ctx->faces[i].ft_face);
        }
        free(ctx->faces[i].path);
    }

    if (ctx->hb_buf) {
        hb_buffer_destroy(ctx->hb_buf);
    }
    if (ctx->ft_lib) {
        FT_Done_FreeType(ctx->ft_lib);
    }
    free(ctx->scratch);
    free(ctx);
}

int terma_font_create(const char *family, float size_pt, float dpi_scale, void **out_handle) {
    if (!out_handle) return TERMA_FONT_ERR;
    *out_handle = NULL;

    if (!FcInit()) {
        return TERMA_FONT_ERR;
    }

    TermaFontCtx *ctx = (TermaFontCtx *)calloc(1, sizeof(TermaFontCtx));
    if (!ctx) return TERMA_FONT_OOM;

    ctx->size_pt = size_pt;
    ctx->dpi_scale = dpi_scale;

    if (FT_Init_FreeType(&ctx->ft_lib) != 0 || !ctx->ft_lib) {
        terma_font_destroy(ctx);
        return TERMA_FONT_ERR;
    }

    ctx->hb_buf = hb_buffer_create();
    if (!ctx->hb_buf) {
        terma_font_destroy(ctx);
        return TERMA_FONT_OOM;
    }

    /* Style variant queries: regular, bold, italic, bold-italic */
    const int weights[4] = { FC_WEIGHT_REGULAR, FC_WEIGHT_BOLD, FC_WEIGHT_REGULAR, FC_WEIGHT_BOLD };
    const int slants[4] = { FC_SLANT_ROMAN, FC_SLANT_ROMAN, FC_SLANT_ITALIC, FC_SLANT_ITALIC };

    for (int s = 0; s < 4; s++) {
        FcPattern *pat = terma_build_query_pattern(family, weights[s], slants[s]);
        if (!pat) {
            if (s == 0) {
                terma_font_destroy(ctx);
                return TERMA_FONT_OOM;
            }
            ctx->style_face[s] = 0;
            continue;
        }

        FcResult res = FcResultNoMatch;
        FcPattern *match = FcFontMatch(NULL, pat, &res);
        FcPatternDestroy(pat);

        const char *path = NULL;
        int face_index = 0;
        if (match && terma_extract_pat_file(match, &path, &face_index)) {
            uint16_t idx = 0;
            int add_rc = terma_find_or_add_face(ctx, path, face_index, &idx);
            FcPatternDestroy(match);
            if (add_rc == TERMA_FONT_OK) {
                ctx->style_face[s] = idx;
            } else if (add_rc == TERMA_FONT_OOM) {
                terma_font_destroy(ctx);
                return TERMA_FONT_OOM;
            } else if (s == 0) {
                terma_font_destroy(ctx);
                return TERMA_FONT_ERR;
            } else {
                ctx->style_face[s] = 0;
            }
        } else {
            if (match) FcPatternDestroy(match);
            if (s == 0) {
                terma_font_destroy(ctx);
                return TERMA_FONT_ERR;
            }
            ctx->style_face[s] = 0;
        }
    }

    if (ctx->face_count == 0 || !terma_ensure_face_loaded(ctx, 0)) {
        terma_font_destroy(ctx);
        return TERMA_FONT_ERR;
    }

    /* Ordered fallback chain via FcFontSort (covers Nerd Font icons & CJK). */
    FcPattern *sort_pat = terma_build_query_pattern(family, FC_WEIGHT_REGULAR, FC_SLANT_ROMAN);
    if (sort_pat) {
        FcResult res = FcResultNoMatch;
        FcCharSet *cs = NULL;
        FcFontSet *fs = FcFontSort(NULL, sort_pat, FcTrue, &cs, &res);
        if (fs) {
            for (int i = 0; i < fs->nfont && ctx->face_count < TERMA_MAX_FACES; i++) {
                const char *path = NULL;
                int face_index = 0;
                if (terma_extract_pat_file(fs->fonts[i], &path, &face_index)) {
                    (void)terma_find_or_add_face(ctx, path, face_index, NULL);
                }
            }
            FcFontSetDestroy(fs);
        }
        if (cs) FcCharSetDestroy(cs);
        FcPatternDestroy(sort_pat);
    }

    terma_compute_cell_metrics(ctx);
    *out_handle = ctx;
    return TERMA_FONT_OK;
}

void terma_font_get_metrics(const void *handle, int32_t *out_w, int32_t *out_h, int32_t *out_baseline) {
    const TermaFontCtx *ctx = (const TermaFontCtx *)handle;
    if (out_w) *out_w = ctx->cell_w;
    if (out_h) *out_h = ctx->cell_h;
    if (out_baseline) *out_baseline = ctx->baseline;
}

const char *terma_font_primary_path(const void *handle) {
    const TermaFontCtx *ctx = (const TermaFontCtx *)handle;
    if (!ctx || ctx->face_count == 0 || !ctx->faces[0].path) return "";
    return ctx->faces[0].path;
}

size_t terma_font_face_count(const void *handle) {
    const TermaFontCtx *ctx = (const TermaFontCtx *)handle;
    return ctx ? ctx->face_count : 0u;
}

void terma_font_resolve_glyph(
    void *handle,
    uint32_t codepoint,
    uint8_t style_bucket,
    uint16_t *out_face_idx,
    uint32_t *out_glyph_id
) {
    TermaFontCtx *ctx = (TermaFontCtx *)handle;
    uint16_t preferred = ctx->style_face[style_bucket & 3u];

    if (terma_ensure_face_loaded(ctx, preferred)) {
        FT_UInt gid = FT_Get_Char_Index(ctx->faces[preferred].ft_face, (FT_ULong)codepoint);
        if (gid != 0) {
            *out_face_idx = preferred;
            *out_glyph_id = (uint32_t)gid;
            return;
        }
    }

    if (preferred != 0 && terma_ensure_face_loaded(ctx, 0)) {
        FT_UInt gid = FT_Get_Char_Index(ctx->faces[0].ft_face, (FT_ULong)codepoint);
        if (gid != 0) {
            *out_face_idx = 0;
            *out_glyph_id = (uint32_t)gid;
            return;
        }
    }

    for (size_t i = 1; i < ctx->face_count; i++) {
        if (i == preferred) continue;
        if (!terma_ensure_face_loaded(ctx, i)) continue;
        FT_UInt gid = FT_Get_Char_Index(ctx->faces[i].ft_face, (FT_ULong)codepoint);
        if (gid != 0) {
            *out_face_idx = (uint16_t)i;
            *out_glyph_id = (uint32_t)gid;
            return;
        }
    }

    *out_face_idx = 0;
    *out_glyph_id = 0;
}

int terma_font_shape_run(
    void *handle,
    uint16_t face_idx,
    const uint32_t *codepoints,
    size_t count,
    uint8_t ligatures,
    TermaHbGlyphOut *out_buf,
    size_t out_cap,
    size_t *out_count
) {
    TermaFontCtx *ctx = (TermaFontCtx *)handle;
    if (!out_count) return TERMA_FONT_ERR;
    *out_count = 0;

    if (count == 0) return TERMA_FONT_OK;
    if (count > (size_t)INT_MAX) return TERMA_FONT_ERR;
    if (!terma_ensure_face_loaded(ctx, face_idx)) {
        return TERMA_FONT_ERR;
    }

    hb_buffer_t *buf = ctx->hb_buf;
    hb_buffer_reset(buf);
    hb_buffer_add_codepoints(buf, codepoints, (int)count, 0, (int)count);
    hb_buffer_guess_segment_properties(buf);
    hb_buffer_set_direction(buf, HB_DIRECTION_LTR);

    hb_feature_t features[3];
    unsigned int num_features = 0;
    if (ligatures) {
        features[0] = (hb_feature_t){ HB_TAG('l', 'i', 'g', 'a'), 1, 0, HB_FEATURE_GLOBAL_END };
        features[1] = (hb_feature_t){ HB_TAG('c', 'a', 'l', 't'), 1, 0, HB_FEATURE_GLOBAL_END };
        features[2] = (hb_feature_t){ HB_TAG('c', 'l', 'i', 'g'), 1, 0, HB_FEATURE_GLOBAL_END };
        num_features = 3;
    } else {
        features[0] = (hb_feature_t){ HB_TAG('l', 'i', 'g', 'a'), 0, 0, HB_FEATURE_GLOBAL_END };
        features[1] = (hb_feature_t){ HB_TAG('c', 'a', 'l', 't'), 0, 0, HB_FEATURE_GLOBAL_END };
        features[2] = (hb_feature_t){ HB_TAG('c', 'l', 'i', 'g'), 0, 0, HB_FEATURE_GLOBAL_END };
        num_features = 3;
    }

    hb_shape(ctx->faces[face_idx].hb_font, buf, features, num_features);

    unsigned int glyph_len = 0;
    hb_glyph_info_t *infos = hb_buffer_get_glyph_infos(buf, &glyph_len);
    hb_glyph_position_t *pos = hb_buffer_get_glyph_positions(buf, &glyph_len);

    *out_count = (size_t)glyph_len;
    if ((size_t)glyph_len > out_cap) {
        return TERMA_FONT_NEED_MORE;
    }

    for (unsigned int i = 0; i < glyph_len; i++) {
        out_buf[i].glyph_id = infos[i].codepoint;
        out_buf[i].cluster = infos[i].cluster;
        out_buf[i].x_offset = terma_clamp_i16(terma_round_f26_6((FT_Pos)pos[i].x_offset));
        out_buf[i].y_offset = terma_clamp_i16(terma_round_f26_6((FT_Pos)pos[i].y_offset));
        out_buf[i].x_advance = terma_clamp_i16(terma_round_f26_6((FT_Pos)pos[i].x_advance));
    }
    return TERMA_FONT_OK;
}

int terma_font_rasterize_glyph(
    void *handle,
    uint16_t face_idx,
    uint32_t glyph_id,
    TermaGlyphBitmap *out_bitmap
) {
    TermaFontCtx *ctx = (TermaFontCtx *)handle;
    if (!out_bitmap) return TERMA_FONT_ERR;
    memset(out_bitmap, 0, sizeof(*out_bitmap));

    if (!terma_ensure_face_loaded(ctx, face_idx)) {
        return TERMA_FONT_ERR;
    }

    FT_Face face = ctx->faces[face_idx].ft_face;
    if (FT_Load_Glyph(face, (FT_UInt)glyph_id, FT_LOAD_DEFAULT | FT_LOAD_COLOR) != 0) {
        return TERMA_FONT_ERR;
    }

    FT_GlyphSlot slot = face->glyph;
    if (slot->format != FT_GLYPH_FORMAT_BITMAP) {
        if (FT_Render_Glyph(slot, FT_RENDER_MODE_NORMAL) != 0) {
            return TERMA_FONT_ERR;
        }
    }

    const FT_Bitmap *bm = &slot->bitmap;
    if (bm->width == 0 || bm->rows == 0 || !bm->buffer) {
        return TERMA_FONT_OK;
    }
    if (bm->width > TERMA_MAX_GLYPH_DIM || bm->rows > TERMA_MAX_GLYPH_DIM) {
        return TERMA_FONT_ERR;
    }

    uint32_t src_w = bm->width;
    uint32_t src_h = bm->rows;
    if (src_w > SIZE_MAX / src_h) {
        return TERMA_FONT_ERR;
    }

    size_t needed = (size_t)src_w * (size_t)src_h;
    if (!terma_ensure_scratch(ctx, needed)) {
        return TERMA_FONT_OOM;
    }

    int abs_pitch = bm->pitch >= 0 ? bm->pitch : -bm->pitch;
    for (uint32_t y = 0; y < src_h; y++) {
        const uint8_t *src_row = bm->pitch >= 0
            ? (bm->buffer + (size_t)y * (size_t)abs_pitch)
            : (bm->buffer + (size_t)(src_h - 1u - y) * (size_t)abs_pitch);
        uint8_t *dst_row = ctx->scratch + (size_t)y * (size_t)src_w;

        switch (bm->pixel_mode) {
            case FT_PIXEL_MODE_GRAY:
                if (bm->num_grays == 256 || bm->num_grays <= 1) {
                    memcpy(dst_row, src_row, src_w);
                } else {
                    unsigned int denom = (unsigned int)(bm->num_grays - 1);
                    for (uint32_t x = 0; x < src_w; x++) {
                        unsigned int val = ((unsigned int)src_row[x] * 255u) / denom;
                        dst_row[x] = (uint8_t)(val > 255u ? 255u : val);
                    }
                }
                break;
            case FT_PIXEL_MODE_MONO:
                for (uint32_t x = 0; x < src_w; x++) {
                    dst_row[x] = (src_row[x >> 3] & (uint8_t)(0x80u >> (x & 7u))) ? 255u : 0u;
                }
                break;
            case FT_PIXEL_MODE_BGRA:
                for (uint32_t x = 0; x < src_w; x++) {
                    dst_row[x] = src_row[(size_t)x * 4u + 3u];
                }
                break;
            default:
                memset(dst_row, 0, src_w);
                break;
        }
    }

    /* Downsample oversized bitmap glyphs (e.g. CBDT color emoji strikes) to cell height. */
    uint32_t max_h = (uint32_t)(ctx->cell_h > 0 ? ctx->cell_h : 1);
    if (bm->pixel_mode == FT_PIXEL_MODE_BGRA && src_h > max_h * 2u) {
        uint32_t dst_h = max_h;
        uint32_t dst_w = (uint32_t)(((uint64_t)src_w * (uint64_t)dst_h + (uint64_t)(src_h / 2u)) / (uint64_t)src_h);
        if (dst_w < 1u) dst_w = 1u;
        size_t dst_bytes = (size_t)dst_w * (size_t)dst_h;
        uint8_t *scaled = (uint8_t *)malloc(dst_bytes);
        if (!scaled) return TERMA_FONT_OOM;

        for (uint32_t dy = 0; dy < dst_h; dy++) {
            uint32_t sy0 = (uint32_t)(((uint64_t)dy * src_h) / dst_h);
            uint32_t sy1 = (uint32_t)(((uint64_t)(dy + 1u) * src_h) / dst_h);
            if (sy1 <= sy0) sy1 = sy0 + 1u;
            if (sy1 > src_h) sy1 = src_h;
            for (uint32_t dx = 0; dx < dst_w; dx++) {
                uint32_t sx0 = (uint32_t)(((uint64_t)dx * src_w) / dst_w);
                uint32_t sx1 = (uint32_t)(((uint64_t)(dx + 1u) * src_w) / dst_w);
                if (sx1 <= sx0) sx1 = sx0 + 1u;
                if (sx1 > src_w) sx1 = src_w;
                uint32_t sum = 0;
                uint32_t cnt = 0;
                for (uint32_t sy = sy0; sy < sy1; sy++) {
                    for (uint32_t sx = sx0; sx < sx1; sx++) {
                        sum += ctx->scratch[(size_t)sy * src_w + sx];
                        cnt++;
                    }
                }
                scaled[(size_t)dy * dst_w + dx] = (uint8_t)(cnt > 0 ? (sum / cnt) : 0u);
            }
        }
        memcpy(ctx->scratch, scaled, dst_bytes);
        free(scaled);

        out_bitmap->pixels = ctx->scratch;
        out_bitmap->width = dst_w;
        out_bitmap->height = dst_h;
        out_bitmap->bearing_x = 0;
        out_bitmap->bearing_y = ctx->baseline;
        return TERMA_FONT_OK;
    }

    out_bitmap->pixels = ctx->scratch;
    out_bitmap->width = src_w;
    out_bitmap->height = src_h;
    out_bitmap->bearing_x = (int32_t)slot->bitmap_left;
    out_bitmap->bearing_y = (int32_t)slot->bitmap_top;
    return TERMA_FONT_OK;
}

int terma_font_gl_has_context(void) {
    return SDL_GL_GetCurrentContext() != NULL ? 1 : 0;
}

uint32_t terma_font_gl_create_atlas(uint32_t size, const uint8_t *pixels) {
    if (size == 0 || !pixels || SDL_GL_GetCurrentContext() == NULL) return 0u;
    if (size > (uint32_t)INT_MAX) return 0u;

    GLint max_tex_size = 0;
    glGetIntegerv(GL_MAX_TEXTURE_SIZE, &max_tex_size);
    if (max_tex_size <= 0 || size > (uint32_t)max_tex_size) return 0u;

    for (int i = 0; i < 64 && glGetError() != GL_NO_ERROR; i++) {}

    GLuint tex = 0;
    glGenTextures(1, &tex);
    if (tex == 0) return 0u;

    GLint prev_tex = 0;
    GLint prev_align = 4;
    GLint prev_row_len = 0;
    glGetIntegerv(GL_TEXTURE_BINDING_2D, &prev_tex);
    glGetIntegerv(GL_UNPACK_ALIGNMENT, &prev_align);
    glGetIntegerv(GL_UNPACK_ROW_LENGTH, &prev_row_len);

    glBindTexture(GL_TEXTURE_2D, tex);
    glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
    glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glTexImage2D(
        GL_TEXTURE_2D,
        0,
        GL_R8,
        (GLsizei)size,
        (GLsizei)size,
        0,
        GL_RED,
        GL_UNSIGNED_BYTE,
        pixels
    );
    GLenum err = glGetError();

    glPixelStorei(GL_UNPACK_ALIGNMENT, prev_align);
    glPixelStorei(GL_UNPACK_ROW_LENGTH, prev_row_len);
    glBindTexture(GL_TEXTURE_2D, (GLuint)prev_tex);

    if (err != GL_NO_ERROR) {
        glDeleteTextures(1, &tex);
        return 0u;
    }
    return (uint32_t)tex;
}

void terma_font_gl_upload_subimage(
    uint32_t tex_id,
    uint32_t x,
    uint32_t y,
    uint32_t w,
    uint32_t h,
    const uint8_t *pixels
) {
    if (tex_id == 0 || w == 0 || h == 0 || !pixels || SDL_GL_GetCurrentContext() == NULL) return;

    GLint prev_tex = 0;
    GLint prev_align = 4;
    GLint prev_row_len = 0;
    glGetIntegerv(GL_TEXTURE_BINDING_2D, &prev_tex);
    glGetIntegerv(GL_UNPACK_ALIGNMENT, &prev_align);
    glGetIntegerv(GL_UNPACK_ROW_LENGTH, &prev_row_len);

    glBindTexture(GL_TEXTURE_2D, (GLuint)tex_id);
    glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
    glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
    glTexSubImage2D(
        GL_TEXTURE_2D,
        0,
        (GLint)x,
        (GLint)y,
        (GLsizei)w,
        (GLsizei)h,
        GL_RED,
        GL_UNSIGNED_BYTE,
        pixels
    );

    glPixelStorei(GL_UNPACK_ALIGNMENT, prev_align);
    glPixelStorei(GL_UNPACK_ROW_LENGTH, prev_row_len);
    glBindTexture(GL_TEXTURE_2D, (GLuint)prev_tex);
}

void terma_font_gl_delete_atlas(uint32_t tex_id) {
    if (tex_id == 0 || SDL_GL_GetCurrentContext() == NULL) return;
    GLuint tex = (GLuint)tex_id;
    glDeleteTextures(1, &tex);
}
