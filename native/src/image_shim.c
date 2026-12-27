#include <limits.h>
#include <setjmp.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <jerror.h>
#include <jpeglib.h>
#include <png.h>
#include <webp/decode.h>

#define TERMA_MAX_IMAGE_DIM 16384u
#define TERMA_IMG_OK 0
#define TERMA_IMG_INVALID -1
#define TERMA_IMG_OOM -2

static int terma_checked_rgba_size(uint32_t w, uint32_t h, size_t *out_size) {
    if (w == 0 || h == 0 || w > TERMA_MAX_IMAGE_DIM || h > TERMA_MAX_IMAGE_DIM) {
        return 0;
    }
    size_t pixels = (size_t)w * (size_t)h;
    if (pixels > SIZE_MAX / 4u) {
        return 0;
    }
    *out_size = pixels * 4u;
    return 1;
}

typedef struct {
    const uint8_t *data;
    size_t len;
    size_t offset;
} TermaPngReader;

static void terma_png_read_cb(png_structp png_ptr, png_bytep dst, size_t length) {
    TermaPngReader *reader = (TermaPngReader *)png_get_io_ptr(png_ptr);
    if (length > reader->len - reader->offset) {
        png_error(png_ptr, "truncated PNG data");
    }
    memcpy(dst, reader->data + reader->offset, length);
    reader->offset += length;
}

static void terma_png_error_cb(png_structp png_ptr, png_const_charp msg) {
    (void)msg;
    longjmp(png_jmpbuf(png_ptr), 1);
}

static void terma_png_warn_cb(png_structp png_ptr, png_const_charp msg) {
    (void)png_ptr;
    (void)msg;
}

int terma_img_decode_png(
    const uint8_t *data,
    size_t len,
    uint32_t *out_w,
    uint32_t *out_h,
    uint8_t **out_rgba
) {
    png_structp png_ptr = png_create_read_struct(
        PNG_LIBPNG_VER_STRING,
        NULL,
        terma_png_error_cb,
        terma_png_warn_cb
    );
    if (!png_ptr) {
        return TERMA_IMG_OOM;
    }
    png_infop info_ptr = png_create_info_struct(png_ptr);
    if (!info_ptr) {
        png_destroy_read_struct(&png_ptr, NULL, NULL);
        return TERMA_IMG_OOM;
    }

    png_bytep *volatile rows = NULL;
    uint8_t *volatile rgba = NULL;
    volatile int status = TERMA_IMG_INVALID;

    if (setjmp(png_jmpbuf(png_ptr))) {
        free(rows);
        free(rgba);
        png_destroy_read_struct(&png_ptr, &info_ptr, NULL);
        return status;
    }

    png_set_user_limits(png_ptr, TERMA_MAX_IMAGE_DIM, TERMA_MAX_IMAGE_DIM);

    TermaPngReader reader = { data, len, 0 };
    png_set_read_fn(png_ptr, &reader, terma_png_read_cb);
    png_read_info(png_ptr, info_ptr);

    uint32_t w = (uint32_t)png_get_image_width(png_ptr, info_ptr);
    uint32_t h = (uint32_t)png_get_image_height(png_ptr, info_ptr);
    png_byte color_type = png_get_color_type(png_ptr, info_ptr);
    png_byte bit_depth = png_get_bit_depth(png_ptr, info_ptr);

    size_t buf_size = 0;
    if (!terma_checked_rgba_size(w, h, &buf_size)) {
        png_destroy_read_struct(&png_ptr, &info_ptr, NULL);
        return TERMA_IMG_INVALID;
    }

    if (bit_depth == 16) {
        png_set_strip_16(png_ptr);
    }
    if (color_type == PNG_COLOR_TYPE_PALETTE) {
        png_set_palette_to_rgb(png_ptr);
    }
    if (color_type == PNG_COLOR_TYPE_GRAY && bit_depth < 8) {
        png_set_expand_gray_1_2_4_to_8(png_ptr);
    }
    if (png_get_valid(png_ptr, info_ptr, PNG_INFO_tRNS)) {
        png_set_tRNS_to_alpha(png_ptr);
    }
    if (color_type == PNG_COLOR_TYPE_RGB ||
        color_type == PNG_COLOR_TYPE_GRAY ||
        color_type == PNG_COLOR_TYPE_PALETTE) {
        png_set_filler(png_ptr, 0xFF, PNG_FILLER_AFTER);
    }
    if (color_type == PNG_COLOR_TYPE_GRAY ||
        color_type == PNG_COLOR_TYPE_GRAY_ALPHA) {
        png_set_gray_to_rgb(png_ptr);
    }

    (void)png_set_interlace_handling(png_ptr);
    png_read_update_info(png_ptr, info_ptr);

    size_t row_bytes = png_get_rowbytes(png_ptr, info_ptr);
    if (row_bytes != (size_t)w * 4u) {
        png_destroy_read_struct(&png_ptr, &info_ptr, NULL);
        return TERMA_IMG_INVALID;
    }

    rgba = (uint8_t *)malloc(buf_size);
    if (!rgba) {
        status = TERMA_IMG_OOM;
        longjmp(png_jmpbuf(png_ptr), 1);
    }
    rows = (png_bytep *)malloc((size_t)h * sizeof(png_bytep));
    if (!rows) {
        status = TERMA_IMG_OOM;
        longjmp(png_jmpbuf(png_ptr), 1);
    }
    for (uint32_t y = 0; y < h; y++) {
        rows[y] = rgba + (size_t)y * row_bytes;
    }

    png_read_image(png_ptr, rows);
    png_read_end(png_ptr, NULL);

    free(rows);
    png_destroy_read_struct(&png_ptr, &info_ptr, NULL);

    *out_w = w;
    *out_h = h;
    *out_rgba = rgba;
    return TERMA_IMG_OK;
}

typedef struct {
    struct jpeg_error_mgr pub;
    jmp_buf env;
} TermaJpegErr;

static void terma_jpeg_error_exit(j_common_ptr cinfo) {
    TermaJpegErr *err = (TermaJpegErr *)cinfo->err;
    longjmp(err->env, 1);
}

static void terma_jpeg_output_message(j_common_ptr cinfo) {
    (void)cinfo;
}

static void terma_jpeg_emit_message(j_common_ptr cinfo, int msg_level) {
    if (msg_level < 0 && cinfo->err->msg_code == JWRN_JPEG_EOF) {
        terma_jpeg_error_exit(cinfo);
    }
}

int terma_img_decode_jpeg(
    const uint8_t *data,
    size_t len,
    uint32_t *out_w,
    uint32_t *out_h,
    uint8_t **out_rgba
) {
    struct jpeg_decompress_struct cinfo;
    TermaJpegErr jerr;
    memset(&cinfo, 0, sizeof(cinfo));

    uint8_t *volatile rgba = NULL;
    uint8_t *volatile scan = NULL;
    volatile int created = 0;
    volatile int status = TERMA_IMG_INVALID;

    cinfo.err = jpeg_std_error(&jerr.pub);
    jerr.pub.error_exit = terma_jpeg_error_exit;
    jerr.pub.output_message = terma_jpeg_output_message;
    jerr.pub.emit_message = terma_jpeg_emit_message;

    if (setjmp(jerr.env)) {
        if (created) {
            jpeg_destroy_decompress(&cinfo);
        }
        free(scan);
        free(rgba);
        return status;
    }

    jpeg_create_decompress(&cinfo);
    created = 1;

    jpeg_mem_src(&cinfo, data, (unsigned long)len);
    if (jpeg_read_header(&cinfo, TRUE) != JPEG_HEADER_OK) {
        jpeg_destroy_decompress(&cinfo);
        return TERMA_IMG_INVALID;
    }

    size_t header_buf_size = 0;
    if (!terma_checked_rgba_size((uint32_t)cinfo.image_width, (uint32_t)cinfo.image_height, &header_buf_size)) {
        jpeg_destroy_decompress(&cinfo);
        return TERMA_IMG_INVALID;
    }

    int is_cmyk = (cinfo.jpeg_color_space == JCS_CMYK || cinfo.jpeg_color_space == JCS_YCCK);
    cinfo.out_color_space = is_cmyk ? JCS_CMYK : JCS_RGB;

    jpeg_start_decompress(&cinfo);

    uint32_t w = (uint32_t)cinfo.output_width;
    uint32_t h = (uint32_t)cinfo.output_height;
    int comps = cinfo.output_components;

    size_t buf_size = 0;
    if (!terma_checked_rgba_size(w, h, &buf_size) || (is_cmyk ? comps != 4 : comps != 3)) {
        jpeg_destroy_decompress(&cinfo);
        return TERMA_IMG_INVALID;
    }

    rgba = (uint8_t *)malloc(buf_size);
    if (!rgba) {
        status = TERMA_IMG_OOM;
        longjmp(jerr.env, 1);
    }

    size_t scan_bytes = (size_t)w * (size_t)comps;
    scan = (uint8_t *)malloc(scan_bytes);
    if (!scan) {
        status = TERMA_IMG_OOM;
        longjmp(jerr.env, 1);
    }

    while (cinfo.output_scanline < cinfo.output_height) {
        JDIMENSION row_idx = cinfo.output_scanline;
        JSAMPROW row_ptr = (JSAMPROW)scan;
        JDIMENSION read_rows = jpeg_read_scanlines(&cinfo, &row_ptr, 1);
        if (read_rows != 1) {
            longjmp(jerr.env, 1);
        }

        uint8_t *dst = rgba + (size_t)row_idx * (size_t)w * 4u;
        if (is_cmyk) {
            for (uint32_t x = 0; x < w; x++) {
                uint32_t c = scan[(size_t)x * 4u + 0u];
                uint32_t m = scan[(size_t)x * 4u + 1u];
                uint32_t y = scan[(size_t)x * 4u + 2u];
                uint32_t k = scan[(size_t)x * 4u + 3u];
                dst[(size_t)x * 4u + 0u] = (uint8_t)((c * k) / 255u);
                dst[(size_t)x * 4u + 1u] = (uint8_t)((m * k) / 255u);
                dst[(size_t)x * 4u + 2u] = (uint8_t)((y * k) / 255u);
                dst[(size_t)x * 4u + 3u] = 0xFFu;
            }
        } else {
            for (uint32_t x = 0; x < w; x++) {
                dst[(size_t)x * 4u + 0u] = scan[(size_t)x * 3u + 0u];
                dst[(size_t)x * 4u + 1u] = scan[(size_t)x * 3u + 1u];
                dst[(size_t)x * 4u + 2u] = scan[(size_t)x * 3u + 2u];
                dst[(size_t)x * 4u + 3u] = 0xFFu;
            }
        }
    }

    jpeg_finish_decompress(&cinfo);
    jpeg_destroy_decompress(&cinfo);
    free(scan);

    *out_w = w;
    *out_h = h;
    *out_rgba = rgba;
    return TERMA_IMG_OK;
}

int terma_img_decode_webp(
    const uint8_t *data,
    size_t len,
    uint32_t *out_w,
    uint32_t *out_h,
    uint8_t **out_rgba
) {
    int iw = 0;
    int ih = 0;
    if (!WebPGetInfo(data, len, &iw, &ih) || iw <= 0 || ih <= 0) {
        return TERMA_IMG_INVALID;
    }

    uint32_t w = (uint32_t)iw;
    uint32_t h = (uint32_t)ih;
    size_t buf_size = 0;
    if (!terma_checked_rgba_size(w, h, &buf_size)) {
        return TERMA_IMG_INVALID;
    }
    if ((size_t)w * 4u > INT_MAX) {
        return TERMA_IMG_INVALID;
    }

    uint8_t *rgba = (uint8_t *)malloc(buf_size);
    if (!rgba) {
        return TERMA_IMG_OOM;
    }

    if (!WebPDecodeRGBAInto(data, len, rgba, buf_size, (int)(w * 4u))) {
        free(rgba);
        return TERMA_IMG_INVALID;
    }

    *out_w = w;
    *out_h = h;
    *out_rgba = rgba;
    return TERMA_IMG_OK;
}

void terma_img_free(uint8_t *ptr) {
    free(ptr);
}
