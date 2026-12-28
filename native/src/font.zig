const std = @import("std");
const abi = @import("abi.zig");

pub const box_drawing_start: u32 = 0x2500;
pub const box_drawing_end: u32 = 0x259F;
pub const default_atlas_size: u32 = 2048;
pub const max_atlas_size: u32 = 4096;
pub const atlas_padding: u32 = 1;

const style_break_mask: u32 =
    abi.TERMA_FLAG_BOLD |
    abi.TERMA_FLAG_ITALIC |
    abi.TERMA_FLAG_UNDERLINE |
    abi.TERMA_FLAG_STRIKE |
    abi.TERMA_FLAG_INVERSE |
    abi.TERMA_FLAG_SELECTED |
    abi.TERMA_FLAG_DIM;

const shim = struct {
    const ok: c_int = 0;
    const oom: c_int = -2;
    const need_more: c_int = 1;

    const HbGlyphOut = extern struct {
        glyph_id: u32,
        cluster: u32,
        x_offset: i16,
        y_offset: i16,
        x_advance: i16,
    };

    const GlyphBitmap = extern struct {
        pixels: ?[*]const u8,
        width: u32,
        height: u32,
        bearing_x: i32,
        bearing_y: i32,
    };

    extern fn terma_font_create(
        family: [*:0]const u8,
        size_pt: f32,
        dpi_scale: f32,
        out_handle: *?*anyopaque,
    ) c_int;
    extern fn terma_font_destroy(handle: ?*anyopaque) void;
    extern fn terma_font_get_metrics(
        handle: ?*const anyopaque,
        out_w: *i32,
        out_h: *i32,
        out_baseline: *i32,
    ) void;
    extern fn terma_font_primary_path(handle: ?*const anyopaque) [*:0]const u8;
    extern fn terma_font_face_count(handle: ?*const anyopaque) usize;
    extern fn terma_font_resolve_glyph(
        handle: ?*anyopaque,
        codepoint: u32,
        style_bucket: u8,
        out_face_idx: *u16,
        out_glyph_id: *u32,
    ) void;
    extern fn terma_font_shape_run(
        handle: ?*anyopaque,
        face_idx: u16,
        codepoints: [*]const u32,
        count: usize,
        ligatures: u8,
        out_buf: [*]HbGlyphOut,
        out_cap: usize,
        out_count: *usize,
    ) c_int;
    extern fn terma_font_rasterize_glyph(
        handle: ?*anyopaque,
        face_idx: u16,
        glyph_id: u32,
        out_bitmap: *GlyphBitmap,
    ) c_int;
    extern fn terma_font_gl_has_context() c_int;
    extern fn terma_font_gl_create_atlas(size: u32, pixels: [*]const u8) u32;
    extern fn terma_font_gl_upload_subimage(
        tex_id: u32,
        x: u32,
        y: u32,
        w: u32,
        h: u32,
        pixels: [*]const u8,
    ) void;
    extern fn terma_font_gl_delete_atlas(tex_id: u32) void;
};

pub const FontError = error{
    InvalidFontSize,
    InvalidDpiScale,
    InvalidFamily,
    InvalidInput,
    FontInitFailed,
    FontNotFound,
    GlyphLoadFailed,
    AtlasFull,
    OutOfMemory,
};

pub const CellMetrics = struct {
    w: i32,
    h: i32,
    baseline: i32,
};

/// Placement formula for renderers:
///   draw_x = @as(f32, @floatFromInt(col_start)) * @as(f32, @floatFromInt(cell_w)) + pen_x_offset + @as(f32, @floatFromInt(x_offset)) + @as(f32, @floatFromInt(entry.bearing_x))
///   draw_y = row_top + @as(f32, @floatFromInt(baseline - entry.bearing_y - y_offset))
/// For multi-glyph clusters emitted by HarfBuzz (same `cluster` value), `pen_x_offset`
/// accumulates prior glyphs' `x_advance` within the cluster and resets when `cluster` advances.
/// `col_span` carries the cluster's logical cell span on the first glyph of the cluster and `0`
/// on subsequent glyphs sharing that same cluster.
pub const ShapedGlyph = struct {
    face_idx: u16,
    glyph_id: u32,
    codepoint: u32,
    col_start: u32,
    col_span: u16,
    pen_x_offset: f32,
    x_offset: i16,
    y_offset: i16,
    x_advance: i16,
    flags: u32,
};

pub const AtlasEntry = struct {
    u0: f32,
    v0: f32,
    u1: f32,
    v1: f32,
    width: i32,
    height: i32,
    bearing_x: i32,
    bearing_y: i32,
};

pub const AtlasRect = struct {
    x: u32,
    y: u32,
    w: u32,
    h: u32,
};

pub const ShelfPacker = struct {
    width: u32,
    height: u32,
    padding: u32,
    cursor_x: u32,
    cursor_y: u32,
    shelf_h: u32,

    pub fn init(width: u32, height: u32, padding: u32) ShelfPacker {
        return .{
            .width = width,
            .height = height,
            .padding = padding,
            .cursor_x = padding,
            .cursor_y = padding,
            .shelf_h = 0,
        };
    }

    pub fn reset(self: *ShelfPacker) void {
        self.cursor_x = self.padding;
        self.cursor_y = self.padding;
        self.shelf_h = 0;
    }

    pub fn alloc(self: *ShelfPacker, w: u32, h: u32) ?AtlasRect {
        if (w == 0 or h == 0) return null;

        const w64: u64 = w;
        const h64: u64 = h;
        const p64: u64 = self.padding;
        const width64: u64 = self.width;
        const height64: u64 = self.height;

        if (w64 + 2 * p64 > width64 or h64 + 2 * p64 > height64) {
            return null;
        }

        var x: u64 = self.cursor_x;
        var y: u64 = self.cursor_y;
        var shelf_h: u64 = self.shelf_h;

        if (x + w64 + p64 > width64) {
            x = p64;
            y += shelf_h + p64;
            shelf_h = 0;
        }

        if (y + h64 + p64 > height64) {
            return null;
        }

        const rect: AtlasRect = .{
            .x = @intCast(x),
            .y = @intCast(y),
            .w = w,
            .h = h,
        };
        self.cursor_x = @intCast(x + w64 + p64);
        self.cursor_y = @intCast(y);
        self.shelf_h = @intCast(@max(shelf_h, h64));
        return rect;
    }
};

pub fn isBoxDrawing(cp: u32) bool {
    return cp >= box_drawing_start and cp <= box_drawing_end;
}

const Weight = enum(u2) {
    none = 0,
    light = 1,
    heavy = 2,
    double = 3,
};

const BoxSpec = struct {
    up: Weight = .none,
    down: Weight = .none,
    left: Weight = .none,
    right: Weight = .none,
};

const N: Weight = .none;
const L: Weight = .light;
const H: Weight = .heavy;
const D: Weight = .double;

// Exact Unicode table for U+250C..U+254B (64 entries).
const box_specs_250c_254b = [64]BoxSpec{
    .{ .down = L, .right = L }, // 250C ┌
    .{ .down = L, .right = H }, // 250D ┍
    .{ .down = H, .right = L }, // 250E ┎
    .{ .down = H, .right = H }, // 250F ┏
    .{ .down = L, .left = L }, // 2510 ┐
    .{ .down = L, .left = H }, // 2511 ┑
    .{ .down = H, .left = L }, // 2512 ┒
    .{ .down = H, .left = H }, // 2513 ┓
    .{ .up = L, .right = L }, // 2514 └
    .{ .up = L, .right = H }, // 2515 ┕
    .{ .up = H, .right = L }, // 2516 ┖
    .{ .up = H, .right = H }, // 2517 ┗
    .{ .up = L, .left = L }, // 2518 ┘
    .{ .up = L, .left = H }, // 2519 ┙
    .{ .up = H, .left = L }, // 251A ┚
    .{ .up = H, .left = H }, // 251B ┛
    .{ .up = L, .down = L, .right = L }, // 251C ├
    .{ .up = L, .down = L, .right = H }, // 251D ┝
    .{ .up = H, .down = L, .right = L }, // 251E ┞
    .{ .up = L, .down = H, .right = L }, // 251F ┟
    .{ .up = H, .down = H, .right = L }, // 2520 ┠
    .{ .up = H, .down = L, .right = H }, // 2521 ┡
    .{ .up = L, .down = H, .right = H }, // 2522 ┢
    .{ .up = H, .down = H, .right = H }, // 2523 ┣
    .{ .up = L, .down = L, .left = L }, // 2524 ┤
    .{ .up = L, .down = L, .left = H }, // 2525 ┥
    .{ .up = H, .down = L, .left = L }, // 2526 ┦
    .{ .up = L, .down = H, .left = L }, // 2527 ┧
    .{ .up = H, .down = H, .left = L }, // 2528 ┨
    .{ .up = H, .down = L, .left = H }, // 2529 ┩
    .{ .up = L, .down = H, .left = H }, // 252A ┪
    .{ .up = H, .down = H, .left = H }, // 252B ┫
    .{ .down = L, .left = L, .right = L }, // 252C ┬
    .{ .down = L, .left = H, .right = L }, // 252D ┭
    .{ .down = L, .left = L, .right = H }, // 252E ┮
    .{ .down = L, .left = H, .right = H }, // 252F ┯
    .{ .down = H, .left = L, .right = L }, // 2530 ┰
    .{ .down = H, .left = H, .right = L }, // 2531 ┱
    .{ .down = H, .left = L, .right = H }, // 2532 ┲
    .{ .down = H, .left = H, .right = H }, // 2533 ┳
    .{ .up = L, .left = L, .right = L }, // 2534 ┴
    .{ .up = L, .left = H, .right = L }, // 2535 ┵
    .{ .up = L, .left = L, .right = H }, // 2536 ┶
    .{ .up = L, .left = H, .right = H }, // 2537 ┷
    .{ .up = H, .left = L, .right = L }, // 2538 ┸
    .{ .up = H, .left = H, .right = L }, // 2539 ┹
    .{ .up = H, .left = L, .right = H }, // 253A ┺
    .{ .up = H, .left = H, .right = H }, // 253B ┻
    .{ .up = L, .down = L, .left = L, .right = L }, // 253C ┼
    .{ .up = L, .down = L, .left = H, .right = L }, // 253D ┽
    .{ .up = L, .down = L, .left = L, .right = H }, // 253E ┾
    .{ .up = L, .down = L, .left = H, .right = H }, // 253F ┿
    .{ .up = H, .down = L, .left = L, .right = L }, // 2540 ╀
    .{ .up = L, .down = H, .left = L, .right = L }, // 2541 ╁
    .{ .up = H, .down = H, .left = L, .right = L }, // 2542 ╂
    .{ .up = H, .down = L, .left = H, .right = L }, // 2543 ╃
    .{ .up = H, .down = L, .left = L, .right = H }, // 2544 ╄
    .{ .up = L, .down = H, .left = H, .right = L }, // 2545 ╅
    .{ .up = L, .down = H, .left = L, .right = H }, // 2546 ╆
    .{ .up = H, .down = L, .left = H, .right = H }, // 2547 ╇
    .{ .up = L, .down = H, .left = H, .right = H }, // 2548 ╈
    .{ .up = H, .down = H, .left = H, .right = L }, // 2549 ╉
    .{ .up = H, .down = H, .left = L, .right = H }, // 254A ╊
    .{ .up = H, .down = H, .left = H, .right = H }, // 254B ╋
};

// Exact Unicode table for U+2550..U+256C (29 entries).
const box_specs_2550_256c = [29]BoxSpec{
    .{ .left = D, .right = D }, // 2550 ═
    .{ .up = D, .down = D }, // 2551 ║
    .{ .down = L, .right = D }, // 2552 ╒
    .{ .down = D, .right = L }, // 2553 ╓
    .{ .down = D, .right = D }, // 2554 ╔
    .{ .down = L, .left = D }, // 2555 ╕
    .{ .down = D, .left = L }, // 2556 ╖
    .{ .down = D, .left = D }, // 2557 ╗
    .{ .up = L, .right = D }, // 2558 ╘
    .{ .up = D, .right = L }, // 2559 ╙
    .{ .up = D, .right = D }, // 255A ╚
    .{ .up = L, .left = D }, // 255B ╛
    .{ .up = D, .left = L }, // 255C ╜
    .{ .up = D, .left = D }, // 255D ╝
    .{ .up = L, .down = L, .right = D }, // 255E ╞
    .{ .up = D, .down = D, .right = L }, // 255F ╟
    .{ .up = D, .down = D, .right = D }, // 2560 ╠
    .{ .up = L, .down = L, .left = D }, // 2561 ╡
    .{ .up = D, .down = D, .left = L }, // 2562 ╢
    .{ .up = D, .down = D, .left = D }, // 2563 ╣
    .{ .down = L, .left = D, .right = D }, // 2564 ╤
    .{ .down = D, .left = L, .right = L }, // 2565 ╥
    .{ .down = D, .left = D, .right = D }, // 2566 ╦
    .{ .up = L, .left = D, .right = D }, // 2567 ╧
    .{ .up = D, .left = L, .right = L }, // 2568 ╨
    .{ .up = D, .left = D, .right = D }, // 2569 ╩
    .{ .up = L, .down = L, .left = D, .right = D }, // 256A ╪
    .{ .up = D, .down = D, .left = L, .right = L }, // 256B ╫
    .{ .up = D, .down = D, .left = D, .right = D }, // 256C ╬
};

fn fillRect(buf: []u8, cw: u32, ch: u32, x0: u32, y0: u32, x1: u32, y1: u32, val: u8) void {
    const sx = @min(x0, cw);
    const sy = @min(y0, ch);
    const ex = @min(x1, cw);
    const ey = @min(y1, ch);
    var y: u32 = sy;
    while (y < ey) : (y += 1) {
        const row = buf[@as(usize, y) * cw ..][0..cw];
        var x: u32 = sx;
        while (x < ex) : (x += 1) {
            if (val > row[x]) row[x] = val;
        }
    }
}

fn fillSpan(w: Weight, center: u32, t: u32, ht: u32, total: u32) struct { a0: u32, a1: u32, b0: u32, b1: u32, is_double: bool } {
    const lt0 = center -| (t / 2);
    const lt1 = @min(total, lt0 + t);
    const ht0 = center -| (ht / 2);
    const ht1 = @min(total, ht0 + ht);
    const gap = @max(@as(u32, 1), t);
    const d0_start = center -| (t + (gap + 1) / 2);
    const d0_end = @min(total, d0_start + t);
    const d1_start = @min(total, d0_end + gap);
    const d1_end = @min(total, d1_start + t);
    return switch (w) {
        .none => .{ .a0 = lt0, .a1 = lt0, .b0 = lt0, .b1 = lt0, .is_double = false },
        .light => .{ .a0 = lt0, .a1 = lt1, .b0 = lt0, .b1 = lt1, .is_double = false },
        .heavy => .{ .a0 = ht0, .a1 = ht1, .b0 = ht0, .b1 = ht1, .is_double = false },
        .double => .{ .a0 = d0_start, .a1 = d0_end, .b0 = d1_start, .b1 = d1_end, .is_double = true },
    };
}

fn drawBoxSpec(buf: []u8, cw: u32, ch: u32, spec: BoxSpec) void {
    const cx = cw / 2;
    const cy = ch / 2;
    const t = @max(@as(u32, 1), @min(cw, ch) / 8);
    const ht = @max(t + 1, t * 2);

    const ls = fillSpan(spec.left, cy, t, ht, ch);
    const rs = fillSpan(spec.right, cy, t, ht, ch);
    const us = fillSpan(spec.up, cx, t, ht, cw);
    const ds = fillSpan(spec.down, cx, t, ht, cw);

    // Intersection envelope so single/heavy arms always join solidly without notch gaps.
    const h_min_x = if (spec.up == D or spec.down == D)
        @min(us.a0, ds.a0)
    else if (spec.up != N or spec.down != N)
        @min(if (spec.up != N) us.a0 else cw, if (spec.down != N) ds.a0 else cw)
    else
        cx -| (t / 2);
    const h_join_l = if (spec.up == D or spec.down == D)
        @max(us.b1, ds.b1)
    else if (spec.up != N or spec.down != N)
        @max(if (spec.up != N) us.b1 else 0, if (spec.down != N) ds.b1 else 0)
    else
        @min(cw, cx -| (t / 2) + t);
    const h_join_r = if (spec.up != N or spec.down != N) h_min_x else cx -| (t / 2);

    const v_min_y = if (spec.left == D or spec.right == D)
        @min(ls.a0, rs.a0)
    else if (spec.left != N or spec.right != N)
        @min(if (spec.left != N) ls.a0 else ch, if (spec.right != N) rs.a0 else ch)
    else
        cy -| (t / 2);
    const v_join_u = if (spec.left == D or spec.right == D)
        @max(ls.b1, rs.b1)
    else if (spec.left != N or spec.right != N)
        @max(if (spec.left != N) ls.b1 else 0, if (spec.right != N) rs.b1 else 0)
    else
        @min(ch, cy -| (t / 2) + t);
    const v_join_d = if (spec.left != N or spec.right != N) v_min_y else cy -| (t / 2);

    if (spec.left != N) {
        if (spec.left == D) {
            const e_top = if (spec.up == D) us.a1 else if (spec.down == D) ds.b1 else h_join_l;
            const e_bot = if (spec.down == D) ds.a1 else if (spec.up == D) us.b1 else h_join_l;
            fillRect(buf, cw, ch, 0, ls.a0, e_top, ls.a1, 255);
            fillRect(buf, cw, ch, 0, ls.b0, e_bot, ls.b1, 255);
        } else {
            fillRect(buf, cw, ch, 0, ls.a0, h_join_l, ls.a1, 255);
        }
    }
    if (spec.right != N) {
        if (spec.right == D) {
            const s_top = if (spec.up == D) us.b0 else if (spec.down == D) ds.a0 else h_join_r;
            const s_bot = if (spec.down == D) ds.b0 else if (spec.up == D) us.a0 else h_join_r;
            fillRect(buf, cw, ch, s_top, rs.a0, cw, rs.a1, 255);
            fillRect(buf, cw, ch, s_bot, rs.b0, cw, rs.b1, 255);
        } else {
            fillRect(buf, cw, ch, h_join_r, rs.a0, cw, rs.a1, 255);
        }
    }
    if (spec.up != N) {
        if (spec.up == D) {
            const e_left = if (spec.left == D) ls.a1 else if (spec.right == D) rs.b1 else v_join_u;
            const e_right = if (spec.right == D) rs.a1 else if (spec.left == D) ls.b1 else v_join_u;
            fillRect(buf, cw, ch, us.a0, 0, us.a1, e_left, 255);
            fillRect(buf, cw, ch, us.b0, 0, us.b1, e_right, 255);
        } else {
            fillRect(buf, cw, ch, us.a0, 0, us.a1, v_join_u, 255);
        }
    }
    if (spec.down != N) {
        if (spec.down == D) {
            const s_left = if (spec.left == D) ls.b0 else if (spec.right == D) rs.a0 else v_join_d;
            const s_right = if (spec.right == D) rs.b0 else if (spec.left == D) ls.a0 else v_join_d;
            fillRect(buf, cw, ch, ds.a0, s_left, ds.a1, ch, 255);
            fillRect(buf, cw, ch, ds.b0, s_right, ds.b1, ch, 255);
        } else {
            fillRect(buf, cw, ch, ds.a0, v_join_d, ds.a1, ch, 255);
        }
    }
}

fn drawDashedH(buf: []u8, cw: u32, ch: u32, weight: Weight, dashes: u32) void {
    const cy = ch / 2;
    const t = @max(@as(u32, 1), @min(cw, ch) / 8);
    const ht = @max(t + 1, t * 2);
    const s = fillSpan(weight, cy, t, ht, ch);
    const seg_w = @max(@as(u32, 1), cw / (dashes * 2));
    var i: u32 = 0;
    while (i < dashes) : (i += 1) {
        const x0 = (i * cw) / dashes;
        const x1 = @min(cw, x0 + @max(@as(u32, 1), (cw / dashes) -| seg_w));
        fillRect(buf, cw, ch, x0, s.a0, x1, s.a1, 255);
    }
}

fn drawDashedV(buf: []u8, cw: u32, ch: u32, weight: Weight, dashes: u32) void {
    const cx = cw / 2;
    const t = @max(@as(u32, 1), @min(cw, ch) / 8);
    const ht = @max(t + 1, t * 2);
    const s = fillSpan(weight, cx, t, ht, cw);
    const seg_h = @max(@as(u32, 1), ch / (dashes * 2));
    var i: u32 = 0;
    while (i < dashes) : (i += 1) {
        const y0 = (i * ch) / dashes;
        const y1 = @min(ch, y0 + @max(@as(u32, 1), (ch / dashes) -| seg_h));
        fillRect(buf, cw, ch, s.a0, y0, s.a1, y1, 255);
    }
}

fn drawRoundedCorner(buf: []u8, cw: u32, ch: u32, down: bool, right: bool) void {
    const t = @max(@as(u32, 1), @min(cw, ch) / 8);
    const tf = @as(f32, @floatFromInt(t));
    const lt_x0 = (cw / 2) -| (t / 2);
    const lt_y0 = (ch / 2) -| (t / 2);
    const cx_i = @as(f32, @floatFromInt(lt_x0)) + tf * 0.5;
    const cy_i = @as(f32, @floatFromInt(lt_y0)) + tf * 0.5;
    const r = @max(2.0, @as(f32, @floatFromInt(@min(cw, ch) / 2)));

    const arc_cx = if (right) cx_i + r else cx_i - r;
    const arc_cy = if (down) cy_i + r else cy_i - r;

    var y: u32 = 0;
    while (y < ch) : (y += 1) {
        const py = @as(f32, @floatFromInt(y)) + 0.5;
        var x: u32 = 0;
        while (x < cw) : (x += 1) {
            const px = @as(f32, @floatFromInt(x)) + 0.5;
            const in_h_straight = if (right) px >= arc_cx else px <= arc_cx;
            const in_v_straight = if (down) py >= arc_cy else py <= arc_cy;
            var alpha: u8 = 0;
            if (in_h_straight and !in_v_straight) {
                const d = @abs(py - cy_i);
                if (d <= tf * 0.5) alpha = 255;
            } else if (in_v_straight and !in_h_straight) {
                const d = @abs(px - cx_i);
                if (d <= tf * 0.5) alpha = 255;
            } else if (!in_h_straight and !in_v_straight) {
                const dx = px - arc_cx;
                const dy = py - arc_cy;
                const dist = @sqrt(dx * dx + dy * dy);
                const err = @abs(dist - r) - tf * 0.5;
                if (err <= -0.5) {
                    alpha = 255;
                } else if (err < 0.5) {
                    alpha = @intFromFloat(@round((0.5 - err) * 255.0));
                }
            }
            const idx = @as(usize, y) * cw + x;
            if (alpha > buf[idx]) buf[idx] = alpha;
        }
    }
    // Guarantee exact edge pixels match U+2500 / U+2502 endpoints.
    if (down) {
        fillRect(buf, cw, ch, lt_x0, @intFromFloat(@min(@as(f32, @floatFromInt(ch)), arc_cy)), lt_x0 + t, ch, 255);
    } else {
        fillRect(buf, cw, ch, lt_x0, 0, lt_x0 + t, @intFromFloat(@max(0.0, arc_cy)), 255);
    }
    if (right) {
        fillRect(buf, cw, ch, @intFromFloat(@min(@as(f32, @floatFromInt(cw)), arc_cx)), lt_y0, cw, lt_y0 + t, 255);
    } else {
        fillRect(buf, cw, ch, 0, lt_y0, @intFromFloat(@max(0.0, arc_cx)), lt_y0 + t, 255);
    }
}

fn drawDiagonal(buf: []u8, cw: u32, ch: u32, slash: bool) void {
    const t = @max(@as(f32, 1.0), @as(f32, @floatFromInt(@min(cw, ch) / 8)));
    const wf = @as(f32, @floatFromInt(cw));
    const hf = @as(f32, @floatFromInt(ch));
    const ax: f32 = 0.0;
    const ay: f32 = if (slash) hf else 0.0;
    const bx: f32 = wf;
    const by: f32 = if (slash) 0.0 else hf;
    const abx = bx - ax;
    const aby = by - ay;
    const ab_len = @max(1.0, @sqrt(abx * abx + aby * aby));

    var y: u32 = 0;
    while (y < ch) : (y += 1) {
        const py = @as(f32, @floatFromInt(y)) + 0.5;
        var x: u32 = 0;
        while (x < cw) : (x += 1) {
            const px = @as(f32, @floatFromInt(x)) + 0.5;
            const dist = @abs(abx * (ay - py) - (ax - px) * aby) / ab_len;
            const err = dist - t * 0.5;
            if (err < 0.5) {
                const alpha: u8 = if (err <= -0.5) 255 else @intFromFloat(@round((0.5 - err) * 255.0));
                const idx = @as(usize, y) * cw + x;
                if (alpha > buf[idx]) buf[idx] = alpha;
            }
        }
    }
}

pub fn rasterizeBoxDrawing(cp: u32, cell_w: u32, cell_h: u32, out_buf: []u8) bool {
    if (!isBoxDrawing(cp) or cell_w == 0 or cell_h == 0) return false;
    const total = @as(usize, cell_w) * @as(usize, cell_h);
    if (out_buf.len < total) return false;

    const buf = out_buf[0..total];
    @memset(buf, 0);

    switch (cp) {
        0x2500 => drawBoxSpec(buf, cell_w, cell_h, .{ .left = L, .right = L }),
        0x2501 => drawBoxSpec(buf, cell_w, cell_h, .{ .left = H, .right = H }),
        0x2502 => drawBoxSpec(buf, cell_w, cell_h, .{ .up = L, .down = L }),
        0x2503 => drawBoxSpec(buf, cell_w, cell_h, .{ .up = H, .down = H }),
        0x2504 => drawDashedH(buf, cell_w, cell_h, L, 3),
        0x2505 => drawDashedH(buf, cell_w, cell_h, H, 3),
        0x2506 => drawDashedV(buf, cell_w, cell_h, L, 3),
        0x2507 => drawDashedV(buf, cell_w, cell_h, H, 3),
        0x2508 => drawDashedH(buf, cell_w, cell_h, L, 4),
        0x2509 => drawDashedH(buf, cell_w, cell_h, H, 4),
        0x250A => drawDashedV(buf, cell_w, cell_h, L, 4),
        0x250B => drawDashedV(buf, cell_w, cell_h, H, 4),
        0x250C...0x254B => drawBoxSpec(buf, cell_w, cell_h, box_specs_250c_254b[cp - 0x250C]),
        0x254C => drawDashedH(buf, cell_w, cell_h, L, 2),
        0x254D => drawDashedH(buf, cell_w, cell_h, H, 2),
        0x254E => drawDashedV(buf, cell_w, cell_h, L, 2),
        0x254F => drawDashedV(buf, cell_w, cell_h, H, 2),
        0x2550...0x256C => drawBoxSpec(buf, cell_w, cell_h, box_specs_2550_256c[cp - 0x2550]),
        0x256D => drawRoundedCorner(buf, cell_w, cell_h, true, true), // ╭
        0x256E => drawRoundedCorner(buf, cell_w, cell_h, true, false), // ╮
        0x256F => drawRoundedCorner(buf, cell_w, cell_h, false, false), // ╯
        0x2570 => drawRoundedCorner(buf, cell_w, cell_h, false, true), // ╰
        0x2571 => drawDiagonal(buf, cell_w, cell_h, true),
        0x2572 => drawDiagonal(buf, cell_w, cell_h, false),
        0x2573 => {
            drawDiagonal(buf, cell_w, cell_h, true);
            drawDiagonal(buf, cell_w, cell_h, false);
        },
        0x2574 => drawBoxSpec(buf, cell_w, cell_h, .{ .left = L }),
        0x2575 => drawBoxSpec(buf, cell_w, cell_h, .{ .up = L }),
        0x2576 => drawBoxSpec(buf, cell_w, cell_h, .{ .right = L }),
        0x2577 => drawBoxSpec(buf, cell_w, cell_h, .{ .down = L }),
        0x2578 => drawBoxSpec(buf, cell_w, cell_h, .{ .left = H }),
        0x2579 => drawBoxSpec(buf, cell_w, cell_h, .{ .up = H }),
        0x257A => drawBoxSpec(buf, cell_w, cell_h, .{ .right = H }),
        0x257B => drawBoxSpec(buf, cell_w, cell_h, .{ .down = H }),
        0x257C => drawBoxSpec(buf, cell_w, cell_h, .{ .left = L, .right = H }),
        0x257D => drawBoxSpec(buf, cell_w, cell_h, .{ .up = L, .down = H }),
        0x257E => drawBoxSpec(buf, cell_w, cell_h, .{ .left = H, .right = L }),
        0x257F => drawBoxSpec(buf, cell_w, cell_h, .{ .up = H, .down = L }),
        // Block elements U+2580..U+259F
        0x2580 => fillRect(buf, cell_w, cell_h, 0, 0, cell_w, cell_h / 2, 255),
        0x2581...0x2588 => {
            const eighths = cp - 0x2580; // 1..8
            const bh = @max(@as(u32, 1), (cell_h * eighths + 4) / 8);
            fillRect(buf, cell_w, cell_h, 0, cell_h -| bh, cell_w, cell_h, 255);
        },
        0x2589...0x258F => {
            const eighths = 8 - (cp - 0x2588); // 7..1
            const bw = @max(@as(u32, 1), (cell_w * eighths + 4) / 8);
            fillRect(buf, cell_w, cell_h, 0, 0, bw, cell_h, 255);
        },
        0x2590 => fillRect(buf, cell_w, cell_h, cell_w / 2, 0, cell_w, cell_h, 255),
        0x2591 => @memset(buf, 64),
        0x2592 => @memset(buf, 128),
        0x2593 => @memset(buf, 191),
        0x2594 => {
            const bh = @max(@as(u32, 1), (cell_h + 4) / 8);
            fillRect(buf, cell_w, cell_h, 0, 0, cell_w, bh, 255);
        },
        0x2595 => {
            const bw = @max(@as(u32, 1), (cell_w + 4) / 8);
            fillRect(buf, cell_w, cell_h, cell_w -| bw, 0, cell_w, cell_h, 255);
        },
        0x2596...0x259F => {
            // Bitmask: bit0=UL, bit1=UR, bit2=LL, bit3=LR
            const masks = [10]u4{
                0b0100, // 2596 ▖
                0b1000, // 2597 ▗
                0b0001, // 2598 ▘
                0b1101, // 2599 ▙
                0b1001, // 259A ▚
                0b0111, // 259B ▛
                0b1011, // 259C ▜
                0b0010, // 259D ▝
                0b0110, // 259E ▞
                0b1110, // 259F ▟
            };
            const mask = masks[cp - 0x2596];
            const mx = cell_w / 2;
            const my = cell_h / 2;
            if ((mask & 0b0001) != 0) fillRect(buf, cell_w, cell_h, 0, 0, mx, my, 255);
            if ((mask & 0b0010) != 0) fillRect(buf, cell_w, cell_h, mx, 0, cell_w, my, 255);
            if ((mask & 0b0100) != 0) fillRect(buf, cell_w, cell_h, 0, my, mx, cell_h, 255);
            if ((mask & 0b1000) != 0) fillRect(buf, cell_w, cell_h, mx, my, cell_w, cell_h, 255);
        },
        else => unreachable,
    }
    return true;
}

const GlyphCacheKey = struct {
    face_idx: u16,
    glyph_id: u32,
    box_cp: u32,
};

const StoredGlyph = struct {
    x: u32,
    y: u32,
    w: u32,
    h: u32,
    bearing_x: i32,
    bearing_y: i32,
};

const ResolvedGlyph = struct {
    face_idx: u16,
    glyph_id: u32,
};

const ResolveCacheKey = struct {
    codepoint: u32,
    style_bucket: u8,
};

fn styleBucket(flags: u32) u8 {
    var b: u8 = 0;
    if ((flags & abi.TERMA_FLAG_BOLD) != 0) b |= 1;
    if ((flags & abi.TERMA_FLAG_ITALIC) != 0) b |= 2;
    return b;
}

fn validateParams(family: []const u8, size_pt: f32, dpi_scale: f32) FontError!void {
    if (!std.math.isFinite(size_pt) or size_pt <= 0.0) return error.InvalidFontSize;
    if (!std.math.isFinite(dpi_scale) or dpi_scale <= 0.0) return error.InvalidDpiScale;
    if (std.mem.indexOfScalar(u8, family, 0) != null) return error.InvalidFamily;
}

pub const FontEngine = struct {
    allocator: std.mem.Allocator,
    handle: ?*anyopaque,
    metrics: CellMetrics,
    ligatures: bool,
    atlas_size: u32,
    atlas_generation: u32,
    atlas_pixels: []u8,
    packer: ShelfPacker,
    gl_tex_id: u32,
    glyph_cache: std.AutoHashMapUnmanaged(GlyphCacheKey, StoredGlyph),
    resolve_cache: std.AutoHashMapUnmanaged(ResolveCacheKey, ResolvedGlyph),
    hb_out_buf: std.ArrayList(shim.HbGlyphOut),
    run_cps_buf: std.ArrayList(u32),
    box_scratch: std.ArrayList(u8),

    pub fn init(
        alloc: std.mem.Allocator,
        family: []const u8,
        size_pt: f32,
        dpi_scale: f32,
        ligatures: bool,
    ) FontError!FontEngine {
        try validateParams(family, size_pt, dpi_scale);

        const family_z = try alloc.dupeSentinel(u8, family, 0);
        defer alloc.free(family_z);

        var handle: ?*anyopaque = null;
        const rc = shim.terma_font_create(family_z.ptr, size_pt, dpi_scale, &handle);
        if (rc == shim.oom) return error.OutOfMemory;
        if (rc != shim.ok or handle == null) return error.FontInitFailed;
        errdefer shim.terma_font_destroy(handle);

        var w: i32 = 0;
        var h: i32 = 0;
        var baseline: i32 = 0;
        shim.terma_font_get_metrics(handle, &w, &h, &baseline);

        const atlas_bytes = @as(usize, default_atlas_size) * @as(usize, default_atlas_size);
        const pixels = try alloc.alloc(u8, atlas_bytes);
        @memset(pixels, 0);

        return .{
            .allocator = alloc,
            .handle = handle,
            .metrics = .{ .w = w, .h = h, .baseline = baseline },
            .ligatures = ligatures,
            .atlas_size = default_atlas_size,
            .atlas_generation = 1,
            .atlas_pixels = pixels,
            .packer = ShelfPacker.init(default_atlas_size, default_atlas_size, atlas_padding),
            .gl_tex_id = 0,
            .glyph_cache = .empty,
            .resolve_cache = .empty,
            .hb_out_buf = .empty,
            .run_cps_buf = .empty,
            .box_scratch = .empty,
        };
    }

    pub fn reload(
        self: *FontEngine,
        family: []const u8,
        size_pt: f32,
        dpi_scale: f32,
        ligatures: bool,
    ) FontError!void {
        var next = try FontEngine.init(self.allocator, family, size_pt, dpi_scale, ligatures);
        // Preserve next generation monotonically across reloads.
        next.atlas_generation = self.atlas_generation +% 1;

        if (self.gl_tex_id != 0 and shim.terma_font_gl_has_context() != 0) {
            next.gl_tex_id = shim.terma_font_gl_create_atlas(next.atlas_size, next.atlas_pixels.ptr);
        }

        var old = self.*;
        self.* = next;
        old.deinit();
    }

    pub fn cellMetrics(self: *const FontEngine) CellMetrics {
        return self.metrics;
    }

    fn resolveGlyph(self: *FontEngine, cp: u32, flags: u32) FontError!ResolvedGlyph {
        const key: ResolveCacheKey = .{
            .codepoint = cp,
            .style_bucket = styleBucket(flags),
        };
        if (self.resolve_cache.get(key)) |cached| {
            return cached;
        }
        var face_idx: u16 = 0;
        var glyph_id: u32 = 0;
        shim.terma_font_resolve_glyph(self.handle, cp, key.style_bucket, &face_idx, &glyph_id);
        const resolved: ResolvedGlyph = .{ .face_idx = face_idx, .glyph_id = glyph_id };
        try self.resolve_cache.put(self.allocator, key, resolved);
        return resolved;
    }

    fn emitShapedClusterSlice(
        alloc: std.mem.Allocator,
        face_idx: u16,
        run_start_col: u32,
        run_flags: u32,
        cps: []const u32,
        hb_glyphs: []const shim.HbGlyphOut,
        out_glyphs: *std.ArrayList(ShapedGlyph),
    ) FontError!void {
        if (cps.len == 0 or hb_glyphs.len == 0) return;

        const max_cluster: u32 = @intCast(cps.len - 1);
        const cps_len_u32: u32 = @intCast(cps.len);

        var start: usize = 0;
        while (start < hb_glyphs.len) {
            const cluster = @min(hb_glyphs[start].cluster, max_cluster);
            var end: usize = start + 1;
            while (end < hb_glyphs.len and @min(hb_glyphs[end].cluster, max_cluster) == cluster) : (end += 1) {}

            const next_cluster: u32 = if (end < hb_glyphs.len) blk: {
                const candidate = @min(hb_glyphs[end].cluster, max_cluster);
                break :blk if (candidate > cluster) candidate else cluster + 1;
            } else cps_len_u32;

            const group_span: u16 = @intCast(@max(@as(u32, 1), next_cluster -| cluster));
            var pen_x: f32 = 0.0;
            var k: usize = start;
            while (k < end) : (k += 1) {
                const g = hb_glyphs[k];
                try out_glyphs.append(alloc, .{
                    .face_idx = face_idx,
                    .glyph_id = g.glyph_id,
                    .codepoint = cps[cluster],
                    .col_start = run_start_col + cluster,
                    .col_span = if (k == start) group_span else 0,
                    .pen_x_offset = pen_x,
                    .x_offset = g.x_offset,
                    .y_offset = g.y_offset,
                    .x_advance = g.x_advance,
                    .flags = run_flags,
                });
                pen_x += @as(f32, @floatFromInt(g.x_advance));
            }
            start = end;
        }
    }

    fn shapeContiguousRun(
        self: *FontEngine,
        face_idx: u16,
        run_start_col: u32,
        run_flags: u32,
        cps: []const u32,
        out_glyphs: *std.ArrayList(ShapedGlyph),
    ) FontError!void {
        if (cps.len == 0) return;

        if (self.hb_out_buf.capacity < cps.len + 4) {
            try self.hb_out_buf.ensureTotalCapacity(self.allocator, cps.len + 4);
        }

        while (true) {
            var needed: usize = 0;
            const rc = shim.terma_font_shape_run(
                self.handle,
                face_idx,
                cps.ptr,
                cps.len,
                1,
                self.hb_out_buf.items.ptr,
                self.hb_out_buf.capacity,
                &needed,
            );
            if (rc == shim.need_more) {
                try self.hb_out_buf.ensureTotalCapacity(self.allocator, needed);
                continue;
            }
            if (rc != shim.ok) return error.GlyphLoadFailed;

            const out_slice = self.hb_out_buf.items.ptr[0..needed];
            try emitShapedClusterSlice(
                self.allocator,
                face_idx,
                run_start_col,
                run_flags,
                cps,
                out_slice,
                out_glyphs,
            );
            return;
        }
    }

    pub fn shapeRow(
        self: *FontEngine,
        codepoints: []const u32,
        flags: []const u32,
        out_glyphs: *std.ArrayList(ShapedGlyph),
    ) FontError!void {
        if (codepoints.len != flags.len) return error.InvalidInput;
        out_glyphs.clearRetainingCapacity();
        if (codepoints.len == 0) return;

        const cell_w_i16: i16 = @intCast(std.math.clamp(self.metrics.w, 1, 32767));
        const wide_w_i16: i16 = @intCast(std.math.clamp(@as(i64, self.metrics.w) * 2, 1, 32767));

        var i: usize = 0;
        while (i < codepoints.len) {
            const cp = codepoints[i];
            const flag = flags[i];

            if ((flag & abi.TERMA_FLAG_WIDE_TAIL) != 0) {
                i += 1;
                continue;
            }
            if (cp == 0 or cp == ' ' or cp == '\t') {
                i += 1;
                continue;
            }
            if (isBoxDrawing(cp)) {
                try out_glyphs.append(self.allocator, .{
                    .face_idx = 0,
                    .glyph_id = cp,
                    .codepoint = cp,
                    .col_start = @intCast(i),
                    .col_span = 1,
                    .pen_x_offset = 0.0,
                    .x_offset = 0,
                    .y_offset = 0,
                    .x_advance = cell_w_i16,
                    .flags = flag,
                });
                i += 1;
                continue;
            }

            const is_wide = (flag & abi.TERMA_FLAG_WIDE_LEAD) != 0;
            if (is_wide or !self.ligatures) {
                const resolved = try self.resolveGlyph(cp, flag);
                const has_tail = is_wide and i + 1 < flags.len and (flags[i + 1] & abi.TERMA_FLAG_WIDE_TAIL) != 0;
                const span: u16 = if (is_wide) 2 else 1;
                try out_glyphs.append(self.allocator, .{
                    .face_idx = resolved.face_idx,
                    .glyph_id = resolved.glyph_id,
                    .codepoint = cp,
                    .col_start = @intCast(i),
                    .col_span = span,
                    .pen_x_offset = 0.0,
                    .x_offset = 0,
                    .y_offset = 0,
                    .x_advance = if (is_wide) wide_w_i16 else cell_w_i16,
                    .flags = flag,
                });
                i += if (has_tail) 2 else 1;
                continue;
            }

            // Collect contiguous run sharing style mask and resolved face.
            const run_style = flag & style_break_mask;
            const first_resolved = try self.resolveGlyph(cp, flag);
            const run_face = first_resolved.face_idx;
            const run_start = i;

            self.run_cps_buf.clearRetainingCapacity();
            try self.run_cps_buf.append(self.allocator, cp);
            i += 1;

            while (i < codepoints.len) {
                const next_cp = codepoints[i];
                const next_flag = flags[i];
                if (next_cp == 0 or next_cp == ' ' or next_cp == '\t') break;
                if (isBoxDrawing(next_cp)) break;
                if ((next_flag & (abi.TERMA_FLAG_WIDE_LEAD | abi.TERMA_FLAG_WIDE_TAIL)) != 0) break;
                if ((next_flag & style_break_mask) != run_style) break;
                const next_resolved = try self.resolveGlyph(next_cp, next_flag);
                if (next_resolved.face_idx != run_face) break;
                try self.run_cps_buf.append(self.allocator, next_cp);
                i += 1;
            }

            if (self.run_cps_buf.items.len == 1) {
                try out_glyphs.append(self.allocator, .{
                    .face_idx = first_resolved.face_idx,
                    .glyph_id = first_resolved.glyph_id,
                    .codepoint = cp,
                    .col_start = @intCast(run_start),
                    .col_span = 1,
                    .pen_x_offset = 0.0,
                    .x_offset = 0,
                    .y_offset = 0,
                    .x_advance = cell_w_i16,
                    .flags = flag,
                });
            } else {
                try self.shapeContiguousRun(
                    run_face,
                    @intCast(run_start),
                    flag,
                    self.run_cps_buf.items,
                    out_glyphs,
                );
            }
        }
    }

    fn makeAtlasEntry(self: *const FontEngine, stored: StoredGlyph) AtlasEntry {
        if (stored.w == 0 or stored.h == 0) {
            return .{
                .u0 = 0.0,
                .v0 = 0.0,
                .u1 = 0.0,
                .v1 = 0.0,
                .width = 0,
                .height = 0,
                .bearing_x = stored.bearing_x,
                .bearing_y = stored.bearing_y,
            };
        }
        const inv = 1.0 / @as(f32, @floatFromInt(self.atlas_size));
        return .{
            .u0 = @as(f32, @floatFromInt(stored.x)) * inv,
            .v0 = @as(f32, @floatFromInt(stored.y)) * inv,
            .u1 = @as(f32, @floatFromInt(stored.x + stored.w)) * inv,
            .v1 = @as(f32, @floatFromInt(stored.y + stored.h)) * inv,
            .width = @intCast(stored.w),
            .height = @intCast(stored.h),
            .bearing_x = stored.bearing_x,
            .bearing_y = stored.bearing_y,
        };
    }

    fn growOrResetAtlas(self: *FontEngine, needed_w: u32, needed_h: u32) FontError!AtlasRect {
        if (needed_w + 2 * atlas_padding > max_atlas_size or needed_h + 2 * atlas_padding > max_atlas_size) {
            return error.AtlasFull;
        }

        if (self.atlas_size < max_atlas_size) {
            const old_size = self.atlas_size;
            const new_size = @min(max_atlas_size, old_size * 2);
            const new_bytes = @as(usize, new_size) * @as(usize, new_size);
            const new_pixels = try self.allocator.alloc(u8, new_bytes);
            @memset(new_pixels, 0);

            var y: u32 = 0;
            while (y < old_size) : (y += 1) {
                const src = self.atlas_pixels[@as(usize, y) * old_size ..][0..old_size];
                const dst = new_pixels[@as(usize, y) * new_size ..][0..old_size];
                @memcpy(dst, src);
            }

            self.allocator.free(self.atlas_pixels);
            self.atlas_pixels = new_pixels;
            self.atlas_size = new_size;
            self.packer.width = new_size;
            self.packer.height = new_size;
            self.atlas_generation +%= 1;

            if (self.gl_tex_id != 0) {
                if (shim.terma_font_gl_has_context() != 0) {
                    const new_tex = shim.terma_font_gl_create_atlas(self.atlas_size, self.atlas_pixels.ptr);
                    shim.terma_font_gl_delete_atlas(self.gl_tex_id);
                    // On failure new_tex is 0, so atlasTextureId() lazily rebuilds instead of keeping a stale size.
                    self.gl_tex_id = new_tex;
                } else {
                    self.gl_tex_id = 0;
                }
            }

            if (self.packer.alloc(needed_w, needed_h)) |rect| {
                return rect;
            }
        }

        // At max_atlas_size: clear cache & reset packer cleanly.
        self.glyph_cache.clearRetainingCapacity();
        @memset(self.atlas_pixels, 0);
        self.packer.reset();
        self.atlas_generation +%= 1;

        if (self.gl_tex_id != 0) {
            if (shim.terma_font_gl_has_context() != 0) {
                // Reuse existing texture storage in place to avoid transient double VRAM allocation.
                shim.terma_font_gl_upload_subimage(
                    self.gl_tex_id,
                    0,
                    0,
                    self.atlas_size,
                    self.atlas_size,
                    self.atlas_pixels.ptr,
                );
            } else {
                self.gl_tex_id = 0;
            }
        }

        return self.packer.alloc(needed_w, needed_h) orelse error.AtlasFull;
    }

    pub fn ensureGlyph(
        self: *FontEngine,
        face_idx: u16,
        glyph_id: u32,
        cp: u32,
    ) FontError!AtlasEntry {
        const use_box = isBoxDrawing(cp);
        const key: GlyphCacheKey = if (use_box)
            .{ .face_idx = 0, .glyph_id = 0, .box_cp = cp }
        else
            .{ .face_idx = face_idx, .glyph_id = glyph_id, .box_cp = 0 };

        if (self.glyph_cache.get(key)) |cached| {
            return self.makeAtlasEntry(cached);
        }

        var pixels: []const u8 = &.{};
        var gw: u32 = 0;
        var gh: u32 = 0;
        var bearing_x: i32 = 0;
        var bearing_y: i32 = 0;

        if (use_box) {
            gw = @intCast(@max(1, self.metrics.w));
            gh = @intCast(@max(1, self.metrics.h));
            const needed = @as(usize, gw) * @as(usize, gh);
            try self.box_scratch.resize(self.allocator, needed);
            if (!rasterizeBoxDrawing(cp, gw, gh, self.box_scratch.items)) {
                return error.GlyphLoadFailed;
            }
            pixels = self.box_scratch.items[0..needed];
            bearing_x = 0;
            bearing_y = self.metrics.baseline;
        } else {
            var bm: shim.GlyphBitmap = undefined;
            const rc = shim.terma_font_rasterize_glyph(self.handle, face_idx, glyph_id, &bm);
            if (rc == shim.oom) return error.OutOfMemory;
            if (rc != shim.ok) return error.GlyphLoadFailed;

            gw = bm.width;
            gh = bm.height;
            bearing_x = bm.bearing_x;
            bearing_y = bm.bearing_y;
            if (gw > 0 and gh > 0 and bm.pixels != null) {
                pixels = bm.pixels.?[0 .. @as(usize, gw) * @as(usize, gh)];
            }
        }

        if (gw == 0 or gh == 0) {
            const empty_stored: StoredGlyph = .{
                .x = 0,
                .y = 0,
                .w = 0,
                .h = 0,
                .bearing_x = bearing_x,
                .bearing_y = bearing_y,
            };
            try self.glyph_cache.put(self.allocator, key, empty_stored);
            return self.makeAtlasEntry(empty_stored);
        }

        const rect = self.packer.alloc(gw, gh) orelse try self.growOrResetAtlas(gw, gh);

        // Copy glyph rows into CPU shadow atlas (and tightly packed GL upload slice).
        var y: u32 = 0;
        while (y < gh) : (y += 1) {
            const src = pixels[@as(usize, y) * gw ..][0..gw];
            const dst = self.atlas_pixels[@as(usize, rect.y + y) * self.atlas_size + rect.x ..][0..gw];
            @memcpy(dst, src);
        }

        if (self.gl_tex_id != 0 and shim.terma_font_gl_has_context() != 0) {
            shim.terma_font_gl_upload_subimage(self.gl_tex_id, rect.x, rect.y, rect.w, rect.h, pixels.ptr);
        }

        const stored: StoredGlyph = .{
            .x = rect.x,
            .y = rect.y,
            .w = rect.w,
            .h = rect.h,
            .bearing_x = bearing_x,
            .bearing_y = bearing_y,
        };
        try self.glyph_cache.put(self.allocator, key, stored);
        return self.makeAtlasEntry(stored);
    }

    pub fn atlasTextureId(self: *FontEngine) u32 {
        if (self.gl_tex_id == 0 and shim.terma_font_gl_has_context() != 0) {
            self.gl_tex_id = shim.terma_font_gl_create_atlas(self.atlas_size, self.atlas_pixels.ptr);
        }
        return self.gl_tex_id;
    }

    pub fn atlasGeneration(self: *const FontEngine) u32 {
        return self.atlas_generation;
    }

    pub fn atlasSize(self: *const FontEngine) u32 {
        return self.atlas_size;
    }

    pub fn primaryFontPath(self: *const FontEngine) []const u8 {
        return std.mem.span(shim.terma_font_primary_path(self.handle));
    }

    pub fn faceCount(self: *const FontEngine) usize {
        return shim.terma_font_face_count(self.handle);
    }

    pub fn deinit(self: *FontEngine) void {
        if (self.gl_tex_id != 0) {
            if (shim.terma_font_gl_has_context() != 0) {
                shim.terma_font_gl_delete_atlas(self.gl_tex_id);
            }
            self.gl_tex_id = 0;
        }
        self.glyph_cache.deinit(self.allocator);
        self.resolve_cache.deinit(self.allocator);
        self.hb_out_buf.deinit(self.allocator);
        self.run_cps_buf.deinit(self.allocator);
        self.box_scratch.deinit(self.allocator);
        if (self.atlas_pixels.len > 0) {
            self.allocator.free(self.atlas_pixels);
            self.atlas_pixels = &.{};
        }
        if (self.handle != null) {
            shim.terma_font_destroy(self.handle);
            self.handle = null;
        }
    }
};

fn rectsOverlapWithPadding(a: AtlasRect, b: AtlasRect, pad: u32) bool {
    const a_x1 = a.x + a.w + pad;
    const a_y1 = a.y + a.h + pad;
    const b_x1 = b.x + b.w + pad;
    const b_y1 = b.y + b.h + pad;
    return !(a_x1 <= b.x or b_x1 <= a.x or a_y1 <= b.y or b_y1 <= a.y);
}

test "Fontconfig resolves a valid monospace font path and non-zero cell metrics" {
    const alloc = std.testing.allocator;
    var engine = try FontEngine.init(alloc, "monospace", 12.0, 1.0, true);
    defer engine.deinit();

    const path = engine.primaryFontPath();
    try std.testing.expect(path.len > 0);
    const path_z = try alloc.dupeSentinel(u8, path, 0);
    defer alloc.free(path_z);
    const fd = std.c.open(path_z, .{ .ACCMODE = .RDONLY, .CLOEXEC = true });
    try std.testing.expect(fd >= 0);
    _ = std.c.close(fd);

    try std.testing.expect(engine.faceCount() >= 1);
    const metrics = engine.cellMetrics();
    try std.testing.expect(metrics.w > 0);
    try std.testing.expect(metrics.h > 0);
    try std.testing.expect(metrics.baseline > 0);
    try std.testing.expect(metrics.baseline <= metrics.h);
    try std.testing.expectEqual(@as(u32, 0), engine.atlasTextureId());
    try std.testing.expectEqual(default_atlas_size, engine.atlasSize());
}

test "ShelfPacker allocates non-overlapping rects and reports full when exhausted" {
    var packer = ShelfPacker.init(64, 32, 1);

    try std.testing.expect(packer.alloc(0, 10) == null);
    try std.testing.expect(packer.alloc(10, 0) == null);
    try std.testing.expect(packer.alloc(64, 8) == null);
    try std.testing.expect(packer.alloc(8, 32) == null);

    var rects: std.ArrayList(AtlasRect) = .empty;
    defer rects.deinit(std.testing.allocator);

    const sizes = [_][2]u32{
        .{ 10, 8 },
        .{ 12, 12 },
        .{ 16, 6 },
        .{ 18, 10 },
        .{ 14, 14 },
        .{ 12, 10 },
    };

    for (sizes) |sz| {
        const r = packer.alloc(sz[0], sz[1]) orelse return error.UnexpectedAtlasFull;
        try std.testing.expect(r.x >= 1 and r.y >= 1);
        try std.testing.expect(r.x + r.w + 1 <= packer.width);
        try std.testing.expect(r.y + r.h + 1 <= packer.height);
        for (rects.items) |prev| {
            try std.testing.expect(!rectsOverlapWithPadding(prev, r, packer.padding));
        }
        try rects.append(std.testing.allocator, r);
    }

    // Exhaust the remaining space.
    var filled: usize = 0;
    while (packer.alloc(8, 8)) |r| : (filled += 1) {
        try std.testing.expect(filled < 100);
        for (rects.items) |prev| {
            try std.testing.expect(!rectsOverlapWithPadding(prev, r, packer.padding));
        }
        try rects.append(std.testing.allocator, r);
    }
    try std.testing.expect(packer.alloc(8, 8) == null);

    packer.reset();
    const first_again = packer.alloc(10, 8) orelse return error.UnexpectedAtlasFull;
    try std.testing.expectEqual(rects.items[0], first_again);
}

test "Procedural box-drawing rasterizer draws continuous lines for U+2500 and U+2502" {
    const cw: u32 = 10;
    const ch: u32 = 20;
    var buf: [cw * ch]u8 = undefined;

    try std.testing.expect(!isBoxDrawing('A'));
    try std.testing.expect(!rasterizeBoxDrawing('A', cw, ch, &buf));

    // Every codepoint in U+2500..U+259F is handled.
    var cp: u32 = box_drawing_start;
    while (cp <= box_drawing_end) : (cp += 1) {
        try std.testing.expect(isBoxDrawing(cp));
        try std.testing.expect(rasterizeBoxDrawing(cp, cw, ch, &buf));
    }

    // U+2500 horizontal line spans x=0..cw-1 continuously.
    try std.testing.expect(rasterizeBoxDrawing(0x2500, cw, ch, &buf));
    var found_full_row = false;
    var y: u32 = 0;
    while (y < ch) : (y += 1) {
        var all_solid = true;
        var x: u32 = 0;
        while (x < cw) : (x += 1) {
            if (buf[y * cw + x] != 255) {
                all_solid = false;
                break;
            }
        }
        if (all_solid) found_full_row = true;
    }
    try std.testing.expect(found_full_row);
    try std.testing.expectEqual(@as(u8, 0), buf[0]);
    try std.testing.expectEqual(@as(u8, 0), buf[(ch - 1) * cw]);

    // U+2502 vertical line spans y=0..ch-1 continuously.
    try std.testing.expect(rasterizeBoxDrawing(0x2502, cw, ch, &buf));
    var found_full_col = false;
    var x: u32 = 0;
    while (x < cw) : (x += 1) {
        var all_solid = true;
        y = 0;
        while (y < ch) : (y += 1) {
            if (buf[y * cw + x] != 255) {
                all_solid = false;
                break;
            }
        }
        if (all_solid) found_full_col = true;
    }
    try std.testing.expect(found_full_col);
    try std.testing.expectEqual(@as(u8, 0), buf[0]);
    try std.testing.expectEqual(@as(u8, 0), buf[cw - 1]);

    // U+250C top-left corner touches right edge and bottom edge.
    try std.testing.expect(rasterizeBoxDrawing(0x250C, cw, ch, &buf));
    var touches_right = false;
    var touches_bottom = false;
    y = 0;
    while (y < ch) : (y += 1) {
        if (buf[y * cw + (cw - 1)] == 255) touches_right = true;
    }
    x = 0;
    while (x < cw) : (x += 1) {
        if (buf[(ch - 1) * cw + x] == 255) touches_bottom = true;
    }
    try std.testing.expect(touches_right and touches_bottom);

    // U+2550 double horizontal has two distinct solid rows.
    try std.testing.expect(rasterizeBoxDrawing(0x2550, cw, ch, &buf));
    var full_rows: usize = 0;
    y = 0;
    while (y < ch) : (y += 1) {
        var all_solid = true;
        x = 0;
        while (x < cw) : (x += 1) {
            if (buf[y * cw + x] != 255) all_solid = false;
        }
        if (all_solid) full_rows += 1;
    }
    try std.testing.expect(full_rows >= 2);

    // U+2566 double down-tee (╦): top rail solid across width, center gap open on bottom rail.
    try std.testing.expect(rasterizeBoxDrawing(0x2566, cw, ch, &buf));
    try std.testing.expectEqual(@as(u8, 255), buf[8 * cw + 0]);
    try std.testing.expectEqual(@as(u8, 255), buf[8 * cw + 4]);
    try std.testing.expectEqual(@as(u8, 255), buf[8 * cw + 9]);
    try std.testing.expectEqual(@as(u8, 0), buf[10 * cw + 4]);
    try std.testing.expectEqual(@as(u8, 255), buf[10 * cw + 3]);
    try std.testing.expectEqual(@as(u8, 255), buf[10 * cw + 5]);

    // Block elements: full, upper half, lower half, and shades.
    try std.testing.expect(rasterizeBoxDrawing(0x2588, cw, ch, &buf));
    for (buf) |px| try std.testing.expectEqual(@as(u8, 255), px);

    try std.testing.expect(rasterizeBoxDrawing(0x2580, cw, ch, &buf));
    try std.testing.expectEqual(@as(u8, 255), buf[0]);
    try std.testing.expectEqual(@as(u8, 0), buf[(ch - 1) * cw]);

    try std.testing.expect(rasterizeBoxDrawing(0x2584, cw, ch, &buf));
    try std.testing.expectEqual(@as(u8, 0), buf[0]);
    try std.testing.expectEqual(@as(u8, 255), buf[(ch - 1) * cw]);

    try std.testing.expect(rasterizeBoxDrawing(0x2591, cw, ch, &buf));
    const s1 = buf[0];
    try std.testing.expect(rasterizeBoxDrawing(0x2592, cw, ch, &buf));
    const s2 = buf[0];
    try std.testing.expect(rasterizeBoxDrawing(0x2593, cw, ch, &buf));
    const s3 = buf[0];
    try std.testing.expect(s1 > 0 and s1 < s2 and s2 < s3 and s3 < 255);
}

test "FontEngine shapes rows with ligatures toggle, style breaks, wide glyphs, and caches atlas entries" {
    const alloc = std.testing.allocator;
    var engine = try FontEngine.init(alloc, "monospace", 12.0, 1.0, true);
    defer engine.deinit();

    var glyphs: std.ArrayList(ShapedGlyph) = .empty;
    defer glyphs.deinit(alloc);

    const row_cps = [_]u32{ 'a', '-', '>', ' ', 0x2500, 'b', 0x4E2D, 0, 'c' };
    const row_flags = [_]u32{
        0,
        0,
        0,
        0,
        0,
        abi.TERMA_FLAG_BOLD,
        abi.TERMA_FLAG_WIDE_LEAD,
        abi.TERMA_FLAG_WIDE_TAIL,
        abi.TERMA_FLAG_ITALIC,
    };

    try engine.shapeRow(&row_cps, &row_flags, &glyphs);
    try std.testing.expect(glyphs.items.len >= 5);

    // Space and WIDE_TAIL must not emit glyphs.
    for (glyphs.items) |g| {
        try std.testing.expect(g.col_start != 3);
        try std.testing.expect(g.col_start != 7);
    }

    // Box drawing U+2500 gets exact cell metric atlas entry.
    var saw_box = false;
    var saw_wide = false;
    const m = engine.cellMetrics();
    for (glyphs.items) |g| {
        const entry = try engine.ensureGlyph(g.face_idx, g.glyph_id, g.codepoint);
        try std.testing.expect(entry.u0 >= 0.0 and entry.u1 <= 1.0 and entry.u0 <= entry.u1);
        try std.testing.expect(entry.v0 >= 0.0 and entry.v1 <= 1.0 and entry.v0 <= entry.v1);
        if (g.col_start == 4 and g.codepoint == 0x2500) {
            saw_box = true;
            try std.testing.expectEqual(m.w, entry.width);
            try std.testing.expectEqual(m.h, entry.height);
            try std.testing.expectEqual(@as(i32, 0), entry.bearing_x);
            try std.testing.expectEqual(m.baseline, entry.bearing_y);
        }
        if (g.col_start == 6) {
            saw_wide = true;
            try std.testing.expectEqual(@as(u16, 2), g.col_span);
        }
    }
    try std.testing.expect(saw_box);
    try std.testing.expect(saw_wide);

    // Repeated ensureGlyph returns cached identical entry.
    const first_a = glyphs.items[0];
    const e1 = try engine.ensureGlyph(first_a.face_idx, first_a.glyph_id, first_a.codepoint);
    const e2 = try engine.ensureGlyph(first_a.face_idx, first_a.glyph_id, first_a.codepoint);
    try std.testing.expectEqual(e1, e2);

    // Direct lookup mode (ligatures = false) emits exactly one glyph per non-blank non-tail cell.
    try engine.reload("monospace", 12.0, 1.0, false);
    try engine.shapeRow(&row_cps, &row_flags, &glyphs);
    try std.testing.expectEqual(@as(usize, 7), glyphs.items.len);

    // Fallback resolves CJK & Nerd Font icons when present, and handles unknown codepoints safely.
    try engine.shapeRow(&.{ 0x4E2D, 0, 0xF015, 0x10FFFF }, &.{ abi.TERMA_FLAG_WIDE_LEAD, abi.TERMA_FLAG_WIDE_TAIL, 0, 0 }, &glyphs);
    try std.testing.expectEqual(@as(usize, 3), glyphs.items.len);
    for (glyphs.items) |g| {
        const entry = try engine.ensureGlyph(g.face_idx, g.glyph_id, g.codepoint);
        if (g.codepoint != 0x10FFFF) {
            try std.testing.expect(g.glyph_id != 0);
            try std.testing.expect(entry.width > 0 and entry.height > 0);
        }
    }

    // Mismatched slice lengths rejected cleanly.
    try std.testing.expectError(error.InvalidInput, engine.shapeRow(row_cps[0..2], row_flags[0..1], &glyphs));
}

test "FontEngine reload rebuilds cleanly and preserves existing state on failure" {
    const alloc = std.testing.allocator;
    var engine = try FontEngine.init(alloc, "monospace", 11.0, 1.0, true);
    defer engine.deinit();

    const m1 = engine.cellMetrics();
    try engine.reload("monospace", 22.0, 1.0, false);
    const m2 = engine.cellMetrics();
    try std.testing.expect(m2.h > m1.h);
    try std.testing.expect(m2.w > m1.w);

    const gen_before = engine.atlasGeneration();
    try std.testing.expectError(error.InvalidFontSize, engine.reload("monospace", -1.0, 1.0, true));
    try std.testing.expectError(error.InvalidFontSize, engine.reload("monospace", std.math.nan(f32), 1.0, true));
    try std.testing.expectError(error.InvalidDpiScale, engine.reload("monospace", 12.0, 0.0, true));
    try std.testing.expectError(error.InvalidFamily, engine.reload("bad\x00font", 12.0, 1.0, true));

    // Existing engine remains intact and usable after failed reloads.
    try std.testing.expectEqual(m2, engine.cellMetrics());
    try std.testing.expectEqual(gen_before, engine.atlasGeneration());

    var glyphs: std.ArrayList(ShapedGlyph) = .empty;
    defer glyphs.deinit(alloc);
    try engine.shapeRow(&.{ 'O', 'K' }, &.{ 0, 0 }, &glyphs);
    try std.testing.expectEqual(@as(usize, 2), glyphs.items.len);
    const entry = try engine.ensureGlyph(glyphs.items[0].face_idx, glyphs.items[0].glyph_id, 'O');
    try std.testing.expect(entry.width > 0 and entry.height > 0);
}

test "Same-cluster multi-glyph HarfBuzz output accumulates pen_x_offset and resets on next cluster" {
    const alloc = std.testing.allocator;
    var out: std.ArrayList(ShapedGlyph) = .empty;
    defer out.deinit(alloc);

    const cps = [_]u32{ '-', '>', 'x' };
    const hb_glyphs = [_]shim.HbGlyphOut{
        .{ .glyph_id = 100, .cluster = 0, .x_offset = 0, .y_offset = 0, .x_advance = 9 },
        .{ .glyph_id = 200, .cluster = 0, .x_offset = -1, .y_offset = 2, .x_advance = 11 },
        .{ .glyph_id = 300, .cluster = 2, .x_offset = 0, .y_offset = 0, .x_advance = 9 },
    };

    try FontEngine.emitShapedClusterSlice(alloc, 0, 4, abi.TERMA_FLAG_BOLD, &cps, &hb_glyphs, &out);
    try std.testing.expectEqual(@as(usize, 3), out.items.len);

    // First glyph in cluster 0 claims the 2-column span starting at col 4 with pen_x_offset = 0.
    try std.testing.expectEqual(@as(u32, 4), out.items[0].col_start);
    try std.testing.expectEqual(@as(u16, 2), out.items[0].col_span);
    try std.testing.expectEqual(@as(f32, 0.0), out.items[0].pen_x_offset);

    // Second glyph sharing cluster 0 advances by first glyph's x_advance (9.0) and sets col_span = 0.
    try std.testing.expectEqual(@as(u32, 4), out.items[1].col_start);
    try std.testing.expectEqual(@as(u16, 0), out.items[1].col_span);
    try std.testing.expectEqual(@as(f32, 9.0), out.items[1].pen_x_offset);
    try std.testing.expectEqual(@as(i16, -1), out.items[1].x_offset);
    try std.testing.expectEqual(@as(i16, 2), out.items[1].y_offset);

    // Next cluster resets pen_x_offset back to 0 and computes col_start = 4 + 2 = 6.
    try std.testing.expectEqual(@as(u32, 6), out.items[2].col_start);
    try std.testing.expectEqual(@as(u16, 1), out.items[2].col_span);
    try std.testing.expectEqual(@as(f32, 0.0), out.items[2].pen_x_offset);
}

test "Dashed box-drawing does not underflow on tiny 2x2 and 1x1 cells" {
    var buf: [4]u8 = undefined;
    const dashed_cps = [_]u32{ 0x2504, 0x2505, 0x2506, 0x2507, 0x2508, 0x2509, 0x250A, 0x250B, 0x254C, 0x254D, 0x254E, 0x254F };
    for (dashed_cps) |cp| {
        try std.testing.expect(rasterizeBoxDrawing(cp, 2, 2, buf[0..4]));
        try std.testing.expect(rasterizeBoxDrawing(cp, 1, 1, buf[0..1]));
    }
}
