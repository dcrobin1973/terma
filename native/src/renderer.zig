const std = @import("std");
const abi = @import("abi.zig");
const font = @import("font.zig");
const image = @import("image.zig");

const shim = struct {
    extern fn terma_gl_renderer_create(out_handle: *?*anyopaque) c_int;
    extern fn terma_gl_renderer_destroy(handle: ?*anyopaque) void;
    extern fn terma_gl_begin_frame(handle: ?*anyopaque, win_w: i32, win_h: i32) void;
    extern fn terma_gl_draw_quads(
        handle: ?*anyopaque,
        win_w: i32,
        win_h: i32,
        quads: [*]const QuadInstance,
        count: usize,
    ) void;
    extern fn terma_gl_draw_glyphs(
        handle: ?*anyopaque,
        win_w: i32,
        win_h: i32,
        atlas_tex_id: u32,
        glyphs: [*]const GlyphInstance,
        count: usize,
    ) void;
    extern fn terma_gl_draw_logo(
        handle: ?*anyopaque,
        win_w: i32,
        win_h: i32,
        logo_tex_id: u32,
        x: f32,
        y: f32,
        w: f32,
        h: f32,
    ) void;
    extern fn terma_gl_upload_rgba_texture(
        handle: ?*anyopaque,
        width: u32,
        height: u32,
        rgba: [*]const u8,
    ) u32;
    extern fn terma_gl_delete_texture(handle: ?*anyopaque, tex_id: u32) void;
};

pub const Rect = struct {
    x: f32,
    y: f32,
    w: f32,
    h: f32,
};

pub const ResolvedColors = struct {
    fg_rgba: u32,
    bg_rgba: u32,
    bg_inherited: bool,
};

pub const QuadInstance = extern struct {
    x: f32,
    y: f32,
    w: f32,
    h: f32,
    r: f32,
    g: f32,
    b: f32,
    a: f32,
};

pub const GlyphInstance = extern struct {
    x: f32,
    y: f32,
    w: f32,
    h: f32,
    u0: f32,
    v0: f32,
    u1: f32,
    v1: f32,
    r: f32,
    g: f32,
    b: f32,
    a: f32,
};

pub const LogoMeta = struct {
    width: u32,
    height: u32,
};

pub fn computeLogoDestRect(
    slot_x: i32,
    slot_y: i32,
    slot_w: i32,
    slot_h: i32,
    img_w: u32,
    img_h: u32,
) ?Rect {
    if (slot_w <= 0 or slot_h <= 0 or img_w == 0 or img_h == 0) return null;

    const sw: f32 = @floatFromInt(slot_w);
    const sh: f32 = @floatFromInt(slot_h);
    const iw: f32 = @floatFromInt(img_w);
    const ih: f32 = @floatFromInt(img_h);

    const scale = @min(sw / iw, sh / ih);
    const dw = iw * scale;
    const dh = ih * scale;
    const dx = @as(f32, @floatFromInt(slot_x)) + (sw - dw) * 0.5;
    const dy = @as(f32, @floatFromInt(slot_y)) + (sh - dh) * 0.5;
    return .{
        .x = dx,
        .y = dy,
        .w = dw,
        .h = dh,
    };
}

pub fn unpackRgba(rgba: u32) [4]f32 {
    const inv = 1.0 / 255.0;
    return .{
        @as(f32, @floatFromInt((rgba >> 24) & 0xFF)) * inv,
        @as(f32, @floatFromInt((rgba >> 16) & 0xFF)) * inv,
        @as(f32, @floatFromInt((rgba >> 8) & 0xFF)) * inv,
        @as(f32, @floatFromInt(rgba & 0xFF)) * inv,
    };
}

fn lerpChannel(a: u32, b: u32, num: u32, den: u32) u32 {
    return (a * (den - num) + b * num) / den;
}

fn blendRgba(bg: u32, fg: u32, num: u32, den: u32) u32 {
    const r = lerpChannel((bg >> 24) & 0xFF, (fg >> 24) & 0xFF, num, den);
    const g = lerpChannel((bg >> 16) & 0xFF, (fg >> 16) & 0xFF, num, den);
    const b = lerpChannel((bg >> 8) & 0xFF, (fg >> 8) & 0xFF, num, den);
    const a = @max((bg & 0xFF), 0xE6);
    return (r << 24) | (g << 16) | (b << 8) | a;
}

fn dimRgba(rgba: u32) u32 {
    const r = (((rgba >> 24) & 0xFF) * 166 + 127) / 255;
    const g = (((rgba >> 16) & 0xFF) * 166 + 127) / 255;
    const b = (((rgba >> 8) & 0xFF) * 166 + 127) / 255;
    const a = rgba & 0xFF;
    return (r << 24) | (g << 16) | (b << 8) | a;
}

pub fn resolveCellColors(cell: abi.TermaCell, pane_bg_rgba: u32) ResolvedColors {
    var fg = cell.fg_rgba;
    var bg = cell.bg_rgba;
    var bg_inherited = (bg & 0xFF) == 0;
    const is_inverse = (cell.flags & abi.TERMA_FLAG_INVERSE) != 0;
    const is_selected = (cell.flags & abi.TERMA_FLAG_SELECTED) != 0;
    const is_dim = (cell.flags & abi.TERMA_FLAG_DIM) != 0;

    if (bg_inherited) {
        bg = pane_bg_rgba;
    }

    if (is_inverse) {
        const eff_bg = if (bg_inherited) (pane_bg_rgba | 0xFF) else bg;
        bg = fg;
        fg = eff_bg;
        bg_inherited = false;
    }

    if (is_selected) {
        if (!is_inverse) {
            const eff_bg = if (bg_inherited) (pane_bg_rgba | 0xFF) else bg;
            bg = fg;
            fg = eff_bg;
            bg_inherited = false;
        } else {
            // Keep selected inverse cells visibly distinct from unselected inverse cells.
            bg = blendRgba(bg, fg, 45, 100);
        }
    }

    if (is_dim) {
        fg = dimRgba(fg);
    }

    return .{
        .fg_rgba = fg,
        .bg_rgba = bg,
        .bg_inherited = bg_inherited,
    };
}

pub fn computeCursorRect(
    cursor: abi.TermaCursor,
    rows: i32,
    cols: i32,
    cell_w: i32,
    cell_h: i32,
    origin_x: f32,
    origin_y: f32,
    is_wide: bool,
) ?Rect {
    if (cursor.visible == 0) return null;
    if (rows <= 0 or cols <= 0 or cell_w <= 0 or cell_h <= 0) return null;
    if (cursor.row < 0 or cursor.row >= rows or cursor.col < 0 or cursor.col >= cols) return null;

    const cw: f32 = @floatFromInt(cell_w);
    const ch: f32 = @floatFromInt(cell_h);
    const x: f32 = origin_x + @as(f32, @floatFromInt(cursor.col)) * cw;
    const y: f32 = origin_y + @as(f32, @floatFromInt(cursor.row)) * ch;
    const span_w: f32 = if (is_wide) cw * 2.0 else cw;

    return switch (cursor.style) {
        abi.TERMA_CURSOR_BAR => .{
            .x = x,
            .y = y,
            .w = @max(2.0, @floor(cw * 0.125)),
            .h = ch,
        },
        abi.TERMA_CURSOR_UNDERLINE => blk: {
            const thick = @max(2.0, @floor(ch * 0.125));
            break :blk .{
                .x = x,
                .y = y + ch - thick,
                .w = span_w,
                .h = thick,
            };
        },
        else => .{
            .x = x,
            .y = y,
            .w = span_w,
            .h = ch,
        },
    };
}

pub const Renderer = struct {
    allocator: std.mem.Allocator,
    gl_handle: ?*anyopaque,
    bg_quads: std.ArrayList(QuadInstance),
    fg_quads: std.ArrayList(QuadInstance),
    glyphs: std.ArrayList(GlyphInstance),
    row_cps: std.ArrayList(u32),
    row_flags: std.ArrayList(u32),
    shaped_buf: std.ArrayList(font.ShapedGlyph),
    logos: std.AutoHashMapUnmanaged(u32, LogoMeta),
    pad_x: i32 = 0,
    pad_y: i32 = 0,

    pub fn setPadding(self: *Renderer, pad_x: i32, pad_y: i32) void {
        self.pad_x = @max(@as(i32, 0), pad_x);
        self.pad_y = @max(@as(i32, 0), pad_y);
    }

    pub fn init(alloc: std.mem.Allocator) error{GlInitFailed}!Renderer {
        var handle: ?*anyopaque = null;
        if (shim.terma_gl_renderer_create(&handle) != 0 or handle == null) {
            return error.GlInitFailed;
        }
        return .{
            .allocator = alloc,
            .gl_handle = handle,
            .bg_quads = .empty,
            .fg_quads = .empty,
            .glyphs = .empty,
            .row_cps = .empty,
            .row_flags = .empty,
            .shaped_buf = .empty,
            .logos = .empty,
        };
    }

    pub fn deinit(self: *Renderer) void {
        var it = self.logos.keyIterator();
        while (it.next()) |tex_id| {
            shim.terma_gl_delete_texture(self.gl_handle, tex_id.*);
        }
        self.logos.deinit(self.allocator);
        self.bg_quads.deinit(self.allocator);
        self.fg_quads.deinit(self.allocator);
        self.glyphs.deinit(self.allocator);
        self.row_cps.deinit(self.allocator);
        self.row_flags.deinit(self.allocator);
        self.shaped_buf.deinit(self.allocator);
        if (self.gl_handle != null) {
            shim.terma_gl_renderer_destroy(self.gl_handle);
            self.gl_handle = null;
        }
    }

    pub fn loadLogo(self: *Renderer, path: []const u8) u32 {
        if (self.gl_handle == null or path.len == 0) return 0;
        var decoded = image.decodeFile(self.allocator, path) catch return 0;
        defer decoded.deinit();

        const tex_id = shim.terma_gl_upload_rgba_texture(
            self.gl_handle,
            decoded.width,
            decoded.height,
            decoded.rgba.ptr,
        );
        if (tex_id == 0) return 0;

        self.logos.put(self.allocator, tex_id, .{
            .width = decoded.width,
            .height = decoded.height,
        }) catch {
            shim.terma_gl_delete_texture(self.gl_handle, tex_id);
            return 0;
        };
        return tex_id;
    }

    pub fn unloadLogo(self: *Renderer, tex_id: u32) void {
        if (tex_id == 0 or self.gl_handle == null) return;
        _ = self.logos.remove(tex_id);
        shim.terma_gl_delete_texture(self.gl_handle, tex_id);
    }

    fn appendQuad(self: *Renderer, list: *std.ArrayList(QuadInstance), rect: Rect, rgba: u32) void {
        const c = unpackRgba(rgba);
        list.append(self.allocator, .{
            .x = rect.x,
            .y = rect.y,
            .w = rect.w,
            .h = rect.h,
            .r = c[0],
            .g = c[1],
            .b = c[2],
            .a = c[3],
        }) catch {};
    }

    fn buildRegionQuads(
        self: *Renderer,
        cells: [*]const abi.TermaCell,
        rows: i32,
        cols: i32,
        origin_x: f32,
        origin_y: f32,
        cell_w: i32,
        cell_h: i32,
        baseline: i32,
        pane_bg_rgba: u32,
        invert_cursor_row: i32,
        invert_cursor_col: i32,
        invert_cursor_wide: bool,
        invert_fg_rgba: u32,
    ) void {
        const cw: f32 = @floatFromInt(cell_w);
        const ch: f32 = @floatFromInt(cell_h);
        const ul_y_off: f32 = @floatFromInt(std.math.clamp(baseline + 2, 0, cell_h - 1));
        const strike_y_off: f32 = @floatFromInt(@divTrunc(cell_h, 2));

        const cols_usize: usize = @intCast(cols);
        var r: i32 = 0;
        while (r < rows) : (r += 1) {
            const row_top = origin_y + @as(f32, @floatFromInt(r)) * ch;
            const row_base: usize = @as(usize, @intCast(r)) * cols_usize;
            var col: i32 = 0;
            while (col < cols) : (col += 1) {
                const cell = cells[row_base + @as(usize, @intCast(col))];
                const colors = resolveCellColors(cell, pane_bg_rgba);
                const x = origin_x + @as(f32, @floatFromInt(col)) * cw;

                if (!colors.bg_inherited) {
                    self.appendQuad(&self.bg_quads, .{
                        .x = x,
                        .y = row_top,
                        .w = cw,
                        .h = ch,
                    }, colors.bg_rgba);
                }

                const covered_by_block = r == invert_cursor_row and
                    (col == invert_cursor_col or (invert_cursor_wide and col == invert_cursor_col + 1));
                const fg = if (covered_by_block) invert_fg_rgba else colors.fg_rgba;

                if ((cell.flags & abi.TERMA_FLAG_UNDERLINE) != 0) {
                    self.appendQuad(&self.fg_quads, .{
                        .x = x,
                        .y = row_top + ul_y_off,
                        .w = cw,
                        .h = 1.0,
                    }, fg);
                }
                if ((cell.flags & abi.TERMA_FLAG_STRIKE) != 0) {
                    self.appendQuad(&self.fg_quads, .{
                        .x = x,
                        .y = row_top + strike_y_off,
                        .w = cw,
                        .h = 1.0,
                    }, fg);
                }
            }
        }
    }

    fn buildRegionGlyphs(
        self: *Renderer,
        font_engine: *font.FontEngine,
        cells: [*]const abi.TermaCell,
        rows: i32,
        cols: i32,
        origin_x: f32,
        origin_y: f32,
        cell_w: i32,
        cell_h: i32,
        baseline: i32,
        pane_bg_rgba: u32,
        invert_cursor_row: i32,
        invert_cursor_col: i32,
        invert_cursor_wide: bool,
        invert_fg_rgba: u32,
    ) void {
        const cols_usize: usize = @intCast(cols);
        self.row_cps.resize(self.allocator, cols_usize) catch return;
        self.row_flags.resize(self.allocator, cols_usize) catch return;

        const cw: f32 = @floatFromInt(cell_w);
        const ch: f32 = @floatFromInt(cell_h);

        var r: i32 = 0;
        while (r < rows) : (r += 1) {
            const row_base: usize = @as(usize, @intCast(r)) * cols_usize;
            var col: usize = 0;
            while (col < cols_usize) : (col += 1) {
                const cell = cells[row_base + col];
                self.row_cps.items[col] = cell.codepoint;
                self.row_flags.items[col] = cell.flags;
            }

            font_engine.shapeRow(self.row_cps.items, self.row_flags.items, &self.shaped_buf) catch continue;
            const row_top = origin_y + @as(f32, @floatFromInt(r)) * ch;

            for (self.shaped_buf.items) |g| {
                const entry = font_engine.ensureGlyph(g.face_idx, g.glyph_id, g.codepoint) catch continue;
                if (entry.width <= 0 or entry.height <= 0) continue;

                const cell_col: usize = @min(@as(usize, g.col_start), cols_usize - 1);
                const cell = cells[row_base + cell_col];
                const colors = resolveCellColors(cell, pane_bg_rgba);
                const cell_col_i32: i32 = @intCast(cell_col);
                const covered_by_block = r == invert_cursor_row and
                    (cell_col_i32 == invert_cursor_col or (invert_cursor_wide and cell_col_i32 == invert_cursor_col + 1));
                const fg = unpackRgba(if (covered_by_block) invert_fg_rgba else colors.fg_rgba);

                // Exact placement formula from native/src/font.zig.
                const draw_x = origin_x +
                    @as(f32, @floatFromInt(g.col_start)) * cw +
                    g.pen_x_offset +
                    @as(f32, @floatFromInt(g.x_offset)) +
                    @as(f32, @floatFromInt(entry.bearing_x));
                const draw_y = row_top + @as(f32, @floatFromInt(baseline - entry.bearing_y - g.y_offset));

                self.glyphs.append(self.allocator, .{
                    .x = draw_x,
                    .y = draw_y,
                    .w = @floatFromInt(entry.width),
                    .h = @floatFromInt(entry.height),
                    .u0 = entry.u0,
                    .v0 = entry.v0,
                    .u1 = entry.u1,
                    .v1 = entry.v1,
                    .r = fg[0],
                    .g = fg[1],
                    .b = fg[2],
                    .a = fg[3],
                }) catch {};
            }
        }
    }

    const FrameLayout = struct {
        deck_h: i32,
        has_deck: bool,
        deck_origin_x: f32,
        deck_origin_y: f32,
        shell_origin_x: f32,
        shell_origin_y: f32,
        invert_cursor_row: i32,
        invert_cursor_col: i32,
        invert_cursor_wide: bool,
        invert_fg_rgba: u32,
    };

    fn buildFrameQuads(
        self: *Renderer,
        cell_w: i32,
        cell_h: i32,
        baseline: i32,
        win_w: i32,
        win_h: i32,
        shell_cells: ?[*]const abi.TermaCell,
        rows: i32,
        cols: i32,
        shell_bg_rgba: u32,
        cursor: ?*const abi.TermaCursor,
        deck_frame: ?*const abi.TermaDeckFrame,
    ) FrameLayout {
        self.bg_quads.clearRetainingCapacity();
        self.fg_quads.clearRetainingCapacity();

        const win_wf: f32 = @floatFromInt(win_w);
        const win_hf: f32 = @floatFromInt(win_h);
        const pad_xf: f32 = @floatFromInt(@max(@as(i32, 0), self.pad_x));
        const pad_yf: f32 = @floatFromInt(@max(@as(i32, 0), self.pad_y));

        var deck_h: i32 = 0;
        var has_deck = false;
        if (deck_frame) |df| {
            if (df.visible != 0 and df.height_px > 0) {
                has_deck = true;
                deck_h = @min(df.height_px, win_h);
                self.appendQuad(&self.bg_quads, .{
                    .x = 0.0,
                    .y = 0.0,
                    .w = win_wf,
                    .h = @floatFromInt(deck_h),
                }, df.bg_rgba);

                if (df.cells != null and df.rows > 0 and df.cols > 0) {
                    self.buildRegionQuads(
                        df.cells.?,
                        df.rows,
                        df.cols,
                        pad_xf,
                        pad_yf,
                        cell_w,
                        cell_h,
                        baseline,
                        df.bg_rgba,
                        -1,
                        -1,
                        false,
                        0,
                    );
                }

                if ((df.border_rgba & 0xFF) != 0) {
                    self.appendQuad(&self.bg_quads, .{
                        .x = 0.0,
                        .y = @floatFromInt(deck_h - 1),
                        .w = win_wf,
                        .h = 1.0,
                    }, df.border_rgba);
                }
            }
        }

        const shell_pane_y: f32 = @floatFromInt(deck_h);
        const shell_h_px: f32 = win_hf - shell_pane_y;
        if (shell_h_px > 0.0) {
            self.appendQuad(&self.bg_quads, .{
                .x = 0.0,
                .y = shell_pane_y,
                .w = win_wf,
                .h = shell_h_px,
            }, shell_bg_rgba);
        }
        const shell_origin_x: f32 = pad_xf;
        const shell_origin_y: f32 = shell_pane_y + pad_yf;

        var invert_cursor_row: i32 = -1;
        var invert_cursor_col: i32 = -1;
        var invert_cursor_wide = false;
        const invert_fg_rgba = shell_bg_rgba | 0xFF;
        var block_cursor_rect: ?Rect = null;
        var block_cursor_rgba: u32 = 0;

        if (cursor) |cur| {
            if (cur.visible != 0 and cur.row >= 0 and cur.col >= 0 and cur.row < rows and cur.col < cols) {
                var is_wide = false;
                if (shell_cells) |cells| {
                    const idx: usize = @as(usize, @intCast(cur.row)) * @as(usize, @intCast(cols)) + @as(usize, @intCast(cur.col));
                    is_wide = (cells[idx].flags & abi.TERMA_FLAG_WIDE_LEAD) != 0;
                }
                if (computeCursorRect(cur.*, rows, cols, cell_w, cell_h, shell_origin_x, shell_origin_y, is_wide)) |crect| {
                    if (cur.style == abi.TERMA_CURSOR_BLOCK) {
                        block_cursor_rect = crect;
                        block_cursor_rgba = cur.rgba;
                        if ((cur.rgba & 0xFF) >= 0xC0) {
                            invert_cursor_row = cur.row;
                            invert_cursor_col = cur.col;
                            invert_cursor_wide = is_wide;
                        }
                    } else {
                        self.appendQuad(&self.fg_quads, crect, cur.rgba);
                    }
                }
            }
        }

        if (shell_cells != null and rows > 0 and cols > 0) {
            self.buildRegionQuads(
                shell_cells.?,
                rows,
                cols,
                shell_origin_x,
                shell_origin_y,
                cell_w,
                cell_h,
                baseline,
                shell_bg_rgba,
                invert_cursor_row,
                invert_cursor_col,
                invert_cursor_wide,
                invert_fg_rgba,
            );
        }

        // Emit block cursor after cell background/INVERSE/SELECTED quads so it is never occluded,
        // while still staying in bg_quads so foreground glyphs draw cleanly on top.
        if (block_cursor_rect) |crect| {
            self.appendQuad(&self.bg_quads, crect, block_cursor_rgba);
        }

        return .{
            .deck_h = deck_h,
            .has_deck = has_deck,
            .deck_origin_x = pad_xf,
            .deck_origin_y = pad_yf,
            .shell_origin_x = shell_origin_x,
            .shell_origin_y = shell_origin_y,
            .invert_cursor_row = invert_cursor_row,
            .invert_cursor_col = invert_cursor_col,
            .invert_cursor_wide = invert_cursor_wide,
            .invert_fg_rgba = invert_fg_rgba,
        };
    }

    pub fn renderFrame(
        self: *Renderer,
        font_engine: *font.FontEngine,
        win_w: i32,
        win_h: i32,
        shell_cells: ?[*]const abi.TermaCell,
        rows: i32,
        cols: i32,
        shell_bg_rgba: u32,
        cursor: ?*const abi.TermaCursor,
        deck_frame: ?*const abi.TermaDeckFrame,
    ) void {
        if (self.gl_handle == null or win_w <= 0 or win_h <= 0) return;

        const metrics = font_engine.cellMetrics();
        const cell_w = @max(@as(i32, 1), metrics.w);
        const cell_h = @max(@as(i32, 1), metrics.h);
        const baseline = metrics.baseline;

        const layout = self.buildFrameQuads(
            cell_w,
            cell_h,
            baseline,
            win_w,
            win_h,
            shell_cells,
            rows,
            cols,
            shell_bg_rgba,
            cursor,
            deck_frame,
        );

        // Build glyph instances; if FontEngine grows or resets its atlas mid-frame, rebuild once
        // so every instance's UVs reference the current atlas texture.
        var attempt: u8 = 0;
        while (attempt < 2) : (attempt += 1) {
            self.glyphs.clearRetainingCapacity();
            const gen_before = font_engine.atlasGeneration();

            if (layout.has_deck) {
                const df = deck_frame.?;
                if (df.cells != null and df.rows > 0 and df.cols > 0) {
                    self.buildRegionGlyphs(
                        font_engine,
                        df.cells.?,
                        df.rows,
                        df.cols,
                        layout.deck_origin_x,
                        layout.deck_origin_y,
                        cell_w,
                        cell_h,
                        baseline,
                        df.bg_rgba,
                        -1,
                        -1,
                        false,
                        0,
                    );
                }
            }

            if (shell_cells != null and rows > 0 and cols > 0) {
                self.buildRegionGlyphs(
                    font_engine,
                    shell_cells.?,
                    rows,
                    cols,
                    layout.shell_origin_x,
                    layout.shell_origin_y,
                    cell_w,
                    cell_h,
                    baseline,
                    shell_bg_rgba,
                    layout.invert_cursor_row,
                    layout.invert_cursor_col,
                    layout.invert_cursor_wide,
                    layout.invert_fg_rgba,
                );
            }

            if (font_engine.atlasGeneration() == gen_before) break;
        }

        shim.terma_gl_begin_frame(self.gl_handle, win_w, win_h);
        if (self.bg_quads.items.len > 0) {
            shim.terma_gl_draw_quads(
                self.gl_handle,
                win_w,
                win_h,
                self.bg_quads.items.ptr,
                self.bg_quads.items.len,
            );
        }

        const atlas_tex = font_engine.atlasTextureId();
        if (atlas_tex != 0 and self.glyphs.items.len > 0) {
            shim.terma_gl_draw_glyphs(
                self.gl_handle,
                win_w,
                win_h,
                atlas_tex,
                self.glyphs.items.ptr,
                self.glyphs.items.len,
            );
        }

        if (self.fg_quads.items.len > 0) {
            shim.terma_gl_draw_quads(
                self.gl_handle,
                win_w,
                win_h,
                self.fg_quads.items.ptr,
                self.fg_quads.items.len,
            );
        }

        if (layout.has_deck) {
            const df = deck_frame.?;
            if (df.logo_tex_id != 0) {
                if (self.logos.get(df.logo_tex_id)) |meta| {
                    if (computeLogoDestRect(
                        df.logo_x,
                        df.logo_y,
                        df.logo_w,
                        df.logo_h,
                        meta.width,
                        meta.height,
                    )) |dest| {
                        shim.terma_gl_draw_logo(
                            self.gl_handle,
                            win_w,
                            win_h,
                            df.logo_tex_id,
                            dest.x,
                            dest.y,
                            dest.w,
                            dest.h,
                        );
                    }
                }
            }
        }
    }
};

test "computeLogoDestRect preserves aspect ratio inside deck logo slot" {
    const wide = computeLogoDestRect(10, 20, 100, 100, 200, 100) orelse return error.ExpectedRect;
    try std.testing.expectApproxEqAbs(@as(f32, 10.0), wide.x, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 45.0), wide.y, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 100.0), wide.w, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 50.0), wide.h, 0.001);

    const tall = computeLogoDestRect(10, 20, 100, 100, 100, 200) orelse return error.ExpectedRect;
    try std.testing.expectApproxEqAbs(@as(f32, 35.0), tall.x, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 20.0), tall.y, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 50.0), tall.w, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 100.0), tall.h, 0.001);

    const exact = computeLogoDestRect(0, 0, 160, 80, 80, 40) orelse return error.ExpectedRect;
    try std.testing.expectApproxEqAbs(@as(f32, 0.0), exact.x, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 0.0), exact.y, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 160.0), exact.w, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 80.0), exact.h, 0.001);

    try std.testing.expect(computeLogoDestRect(0, 0, 0, 100, 10, 10) == null);
    try std.testing.expect(computeLogoDestRect(0, 0, 100, -5, 10, 10) == null);
    try std.testing.expect(computeLogoDestRect(0, 0, 100, 100, 0, 10) == null);
    try std.testing.expect(computeLogoDestRect(0, 0, 100, 100, 10, 0) == null);
}

test "unpackRgba converts 0xRRGGBBAA to normalized floats" {
    const c = unpackRgba(0xFF8040CC);
    try std.testing.expectApproxEqAbs(@as(f32, 1.0), c[0], 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 128.0 / 255.0), c[1], 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 64.0 / 255.0), c[2], 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 204.0 / 255.0), c[3], 0.001);
}

test "resolveCellColors handles bg inheritance, inverse, selection, and dim" {
    const pane_bg: u32 = 0x1E1E2ED9;
    const fg: u32 = 0xCDD6F4FF;

    const normal = resolveCellColors(.{ .codepoint = 'A', .fg_rgba = fg, .bg_rgba = 0, .flags = 0 }, pane_bg);
    try std.testing.expectEqual(fg, normal.fg_rgba);
    try std.testing.expectEqual(pane_bg, normal.bg_rgba);
    try std.testing.expect(normal.bg_inherited);

    const explicit = resolveCellColors(.{ .codepoint = 'A', .fg_rgba = fg, .bg_rgba = 0x112233FF, .flags = 0 }, pane_bg);
    try std.testing.expectEqual(@as(u32, 0x112233FF), explicit.bg_rgba);
    try std.testing.expect(!explicit.bg_inherited);

    const inv_inherit = resolveCellColors(.{
        .codepoint = 'A',
        .fg_rgba = fg,
        .bg_rgba = 0,
        .flags = abi.TERMA_FLAG_INVERSE,
    }, pane_bg);
    try std.testing.expectEqual(pane_bg | 0xFF, inv_inherit.fg_rgba);
    try std.testing.expectEqual(fg, inv_inherit.bg_rgba);
    try std.testing.expect(!inv_inherit.bg_inherited);

    const sel = resolveCellColors(.{
        .codepoint = 'A',
        .fg_rgba = fg,
        .bg_rgba = 0,
        .flags = abi.TERMA_FLAG_SELECTED,
    }, pane_bg);
    try std.testing.expect(!sel.bg_inherited);
    try std.testing.expect(sel.bg_rgba != pane_bg);
    try std.testing.expect(sel.fg_rgba != sel.bg_rgba);

    const sel_inv = resolveCellColors(.{
        .codepoint = 'A',
        .fg_rgba = fg,
        .bg_rgba = 0,
        .flags = abi.TERMA_FLAG_INVERSE | abi.TERMA_FLAG_SELECTED,
    }, pane_bg);
    try std.testing.expect(!sel_inv.bg_inherited);
    try std.testing.expect(sel_inv.bg_rgba != inv_inherit.bg_rgba or sel_inv.fg_rgba != inv_inherit.fg_rgba);

    const dim = resolveCellColors(.{
        .codepoint = 'A',
        .fg_rgba = 0xFFFFFFFF,
        .bg_rgba = 0,
        .flags = abi.TERMA_FLAG_DIM,
    }, pane_bg);
    const dim_r: u32 = (dim.fg_rgba >> 24) & 0xFF;
    try std.testing.expect(dim_r >= 160 and dim_r <= 172);
    try std.testing.expectEqual(@as(u32, 0xFF), dim.fg_rgba & 0xFF);
}

test "computeCursorRect computes block, bar, underline, wide lead, and bounds checks" {
    const base: abi.TermaCursor = .{
        .row = 2,
        .col = 5,
        .rgba = 0xFFFFFFFF,
        .style = abi.TERMA_CURSOR_BLOCK,
        .visible = 1,
    };

    const block = computeCursorRect(base, 24, 80, 10, 20, 12.0, 100.0, false) orelse return error.ExpectedRect;
    try std.testing.expectApproxEqAbs(@as(f32, 62.0), block.x, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 140.0), block.y, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 10.0), block.w, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 20.0), block.h, 0.001);

    const wide = computeCursorRect(base, 24, 80, 10, 20, 0.0, 100.0, true) orelse return error.ExpectedRect;
    try std.testing.expectApproxEqAbs(@as(f32, 20.0), wide.w, 0.001);

    var bar_cur = base;
    bar_cur.style = abi.TERMA_CURSOR_BAR;
    const bar = computeCursorRect(bar_cur, 24, 80, 10, 20, 0.0, 0.0, false) orelse return error.ExpectedRect;
    try std.testing.expect(bar.w >= 1.0 and bar.w <= 4.0);
    try std.testing.expectApproxEqAbs(@as(f32, 20.0), bar.h, 0.001);

    var ul_cur = base;
    ul_cur.style = abi.TERMA_CURSOR_UNDERLINE;
    const ul = computeCursorRect(ul_cur, 24, 80, 10, 20, 0.0, 0.0, false) orelse return error.ExpectedRect;
    try std.testing.expect(ul.h >= 1.0 and ul.h <= 4.0);
    try std.testing.expectApproxEqAbs(@as(f32, 60.0), ul.y + ul.h, 0.001);

    var hidden = base;
    hidden.visible = 0;
    try std.testing.expect(computeCursorRect(hidden, 24, 80, 10, 20, 0.0, 0.0, false) == null);

    var oob = base;
    oob.row = 24;
    try std.testing.expect(computeCursorRect(oob, 24, 80, 10, 20, 0.0, 0.0, false) == null);
}

test "buildFrameQuads emits TERMA_CURSOR_BLOCK after cell background quads" {
    var r: Renderer = .{
        .allocator = std.testing.allocator,
        .gl_handle = null,
        .bg_quads = .empty,
        .fg_quads = .empty,
        .glyphs = .empty,
        .row_cps = .empty,
        .row_flags = .empty,
        .shaped_buf = .empty,
        .logos = .empty,
    };
    defer r.deinit();

    const cells = [_]abi.TermaCell{
        .{ .codepoint = 'A', .fg_rgba = 0xFFFFFFFF, .bg_rgba = 0x112233FF, .flags = abi.TERMA_FLAG_INVERSE },
        .{ .codepoint = 'B', .fg_rgba = 0xFFFFFFFF, .bg_rgba = 0x445566FF, .flags = abi.TERMA_FLAG_SELECTED },
    };
    const cursor: abi.TermaCursor = .{
        .row = 0,
        .col = 0,
        .rgba = 0xFF00AAFF,
        .style = abi.TERMA_CURSOR_BLOCK,
        .visible = 1,
    };

    const layout = r.buildFrameQuads(10, 20, 16, 200, 100, &cells, 1, 2, 0x000000CC, &cursor, null);
    try std.testing.expectEqual(@as(i32, 0), layout.invert_cursor_row);
    try std.testing.expectEqual(@as(i32, 0), layout.invert_cursor_col);
    // Expected order in bg_quads: [0] shell pane bg, [1] cell 0 bg, [2] cell 1 bg, [3] block cursor.
    try std.testing.expectEqual(@as(usize, 4), r.bg_quads.items.len);
    const cursor_quad = r.bg_quads.items[r.bg_quads.items.len - 1];
    try std.testing.expectApproxEqAbs(@as(f32, 0.0), cursor_quad.x, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 0.0), cursor_quad.y, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 10.0), cursor_quad.w, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 20.0), cursor_quad.h, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 1.0), cursor_quad.r, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 0.0), cursor_quad.g, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 170.0 / 255.0), cursor_quad.b, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 1.0), cursor_quad.a, 0.001);
}

test "buildFrameQuads applies padding to deck, shell, and cursor while keeping backdrops full-width" {
    var r: Renderer = .{
        .allocator = std.testing.allocator,
        .gl_handle = null,
        .bg_quads = .empty,
        .fg_quads = .empty,
        .glyphs = .empty,
        .row_cps = .empty,
        .row_flags = .empty,
        .shaped_buf = .empty,
        .logos = .empty,
    };
    defer r.deinit();
    r.setPadding(12, 8);

    const deck_cells = [_]abi.TermaCell{
        .{ .codepoint = 'D', .fg_rgba = 0xFFFFFFFF, .bg_rgba = 0x223344FF, .flags = 0 },
    };
    const shell_cells = [_]abi.TermaCell{
        .{ .codepoint = 'S', .fg_rgba = 0xFFFFFFFF, .bg_rgba = 0x556677FF, .flags = 0 },
    };
    const deck_h: i32 = 20 + 2 * 8 + 1;
    const deck_frame: abi.TermaDeckFrame = .{
        .visible = 1,
        .height_px = deck_h,
        .bg_rgba = 0x101010E0,
        .border_rgba = 0x333333FF,
        .cells = &deck_cells,
        .rows = 1,
        .cols = 1,
        .logo_tex_id = 0,
        .logo_x = 0,
        .logo_y = 0,
        .logo_w = 0,
        .logo_h = 0,
    };
    const cursor: abi.TermaCursor = .{
        .row = 0,
        .col = 0,
        .rgba = 0xFF00AAFF,
        .style = abi.TERMA_CURSOR_BLOCK,
        .visible = 1,
    };

    const layout = r.buildFrameQuads(10, 20, 16, 200, 120, &shell_cells, 1, 1, 0x000000CC, &cursor, &deck_frame);
    try std.testing.expectApproxEqAbs(@as(f32, 12.0), layout.deck_origin_x, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 8.0), layout.deck_origin_y, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 12.0), layout.shell_origin_x, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, @floatFromInt(deck_h + 8)), layout.shell_origin_y, 0.001);

    // Order: [0] deck backdrop, [1] deck cell, [2] deck divider, [3] shell backdrop, [4] shell cell, [5] block cursor.
    try std.testing.expectEqual(@as(usize, 6), r.bg_quads.items.len);
    try std.testing.expectApproxEqAbs(@as(f32, 0.0), r.bg_quads.items[0].x, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 200.0), r.bg_quads.items[0].w, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 12.0), r.bg_quads.items[1].x, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 8.0), r.bg_quads.items[1].y, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 0.0), r.bg_quads.items[2].x, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, @floatFromInt(deck_h - 1)), r.bg_quads.items[2].y, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 200.0), r.bg_quads.items[2].w, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 0.0), r.bg_quads.items[3].x, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, @floatFromInt(deck_h)), r.bg_quads.items[3].y, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 12.0), r.bg_quads.items[4].x, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, @floatFromInt(deck_h + 8)), r.bg_quads.items[4].y, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, 12.0), r.bg_quads.items[5].x, 0.001);
    try std.testing.expectApproxEqAbs(@as(f32, @floatFromInt(deck_h + 8)), r.bg_quads.items[5].y, 0.001);
}
