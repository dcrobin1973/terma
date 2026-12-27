const std = @import("std");

pub const TERMA_ABI_VERSION: i32 = 1;

pub const TERMA_FLAG_BOLD: u32 = 1 << 0;
pub const TERMA_FLAG_ITALIC: u32 = 1 << 1;
pub const TERMA_FLAG_UNDERLINE: u32 = 1 << 2;
pub const TERMA_FLAG_STRIKE: u32 = 1 << 3;
pub const TERMA_FLAG_INVERSE: u32 = 1 << 4;
pub const TERMA_FLAG_WIDE_LEAD: u32 = 1 << 5;
pub const TERMA_FLAG_WIDE_TAIL: u32 = 1 << 6;
pub const TERMA_FLAG_SELECTED: u32 = 1 << 7;
pub const TERMA_FLAG_DIM: u32 = 1 << 8;

pub const TERMA_CURSOR_BLOCK: u8 = 0;
pub const TERMA_CURSOR_BAR: u8 = 1;
pub const TERMA_CURSOR_UNDERLINE: u8 = 2;

pub const TERMA_EVENT_NONE: u8 = 0;
pub const TERMA_EVENT_QUIT: u8 = 1;
pub const TERMA_EVENT_KEY: u8 = 2;
pub const TERMA_EVENT_TEXT: u8 = 3;
pub const TERMA_EVENT_MOUSE_DOWN: u8 = 4;
pub const TERMA_EVENT_MOUSE_UP: u8 = 5;
pub const TERMA_EVENT_MOUSE_MOVE: u8 = 6;
pub const TERMA_EVENT_MOUSE_WHEEL: u8 = 7;
pub const TERMA_EVENT_RESIZE: u8 = 8;
pub const TERMA_EVENT_FOCUS: u8 = 9;
pub const TERMA_EVENT_PTY_READABLE: u8 = 10;

pub const TermaCell = extern struct {
    codepoint: u32,
    fg_rgba: u32,
    bg_rgba: u32,
    flags: u32,
};

pub const TermaCursor = extern struct {
    row: i32,
    col: i32,
    rgba: u32,
    style: u8,
    visible: u8,
};

pub const TermaDeckFrame = extern struct {
    visible: u8,
    height_px: i32,
    bg_rgba: u32,
    border_rgba: u32,
    cells: ?[*]const TermaCell,
    rows: i32,
    cols: i32,
    logo_tex_id: u32,
    logo_x: i32,
    logo_y: i32,
    logo_w: i32,
    logo_h: i32,
};

pub const TermaTelemetry = extern struct {
    cpu_percent: f32,
    mem_used_bytes: u64,
    mem_total_bytes: u64,
    temp_celsius: f32,
    uptime_seconds: u64,
};

pub const TermaStaticSysInfo = extern struct {
    os_name: [128]u8,
    host_name: [128]u8,
    kernel: [128]u8,
    wm_name: [128]u8,
    shell_name: [128]u8,
};

pub const TermaEvent = extern struct {
    kind: u8,
    a: i32,
    b: i32,
    c: i32,
    mods: u32,
    text: [32]u8,
    text_len: u8,
};

pub const TermaMetrics = extern struct {
    cell_w: i32,
    cell_h: i32,
    win_w: i32,
    win_h: i32,
    dpi_scale: f32,
};

comptime {
    std.debug.assert(@sizeOf(TermaCell) == 16);
    std.debug.assert(@sizeOf(TermaCursor) == 16);
    std.debug.assert(@sizeOf(TermaDeckFrame) == 56);
    std.debug.assert(@sizeOf(TermaTelemetry) == 40);
    std.debug.assert(@sizeOf(TermaStaticSysInfo) == 640);
    std.debug.assert(@sizeOf(TermaEvent) == 56);
    std.debug.assert(@sizeOf(TermaMetrics) == 20);
}

test "ABI struct sizes and offsets match terma_native.h" {
    try std.testing.expectEqual(@as(usize, 16), @sizeOf(TermaCell));
    try std.testing.expectEqual(@as(usize, 0), @offsetOf(TermaCell, "codepoint"));
    try std.testing.expectEqual(@as(usize, 4), @offsetOf(TermaCell, "fg_rgba"));
    try std.testing.expectEqual(@as(usize, 8), @offsetOf(TermaCell, "bg_rgba"));
    try std.testing.expectEqual(@as(usize, 12), @offsetOf(TermaCell, "flags"));

    try std.testing.expectEqual(@as(usize, 16), @sizeOf(TermaCursor));
    try std.testing.expectEqual(@as(usize, 12), @offsetOf(TermaCursor, "style"));
    try std.testing.expectEqual(@as(usize, 13), @offsetOf(TermaCursor, "visible"));

    try std.testing.expectEqual(@as(usize, 56), @sizeOf(TermaDeckFrame));
    try std.testing.expectEqual(@as(usize, 4), @offsetOf(TermaDeckFrame, "height_px"));
    try std.testing.expectEqual(@as(usize, 16), @offsetOf(TermaDeckFrame, "cells"));
    try std.testing.expectEqual(@as(usize, 24), @offsetOf(TermaDeckFrame, "rows"));
    try std.testing.expectEqual(@as(usize, 32), @offsetOf(TermaDeckFrame, "logo_tex_id"));
    try std.testing.expectEqual(@as(usize, 48), @offsetOf(TermaDeckFrame, "logo_h"));

    try std.testing.expectEqual(@as(usize, 40), @sizeOf(TermaTelemetry));
    try std.testing.expectEqual(@as(usize, 8), @offsetOf(TermaTelemetry, "mem_used_bytes"));
    try std.testing.expectEqual(@as(usize, 16), @offsetOf(TermaTelemetry, "mem_total_bytes"));
    try std.testing.expectEqual(@as(usize, 24), @offsetOf(TermaTelemetry, "temp_celsius"));
    try std.testing.expectEqual(@as(usize, 32), @offsetOf(TermaTelemetry, "uptime_seconds"));

    try std.testing.expectEqual(@as(usize, 640), @sizeOf(TermaStaticSysInfo));
    try std.testing.expectEqual(@as(usize, 512), @offsetOf(TermaStaticSysInfo, "shell_name"));

    try std.testing.expectEqual(@as(usize, 56), @sizeOf(TermaEvent));
    try std.testing.expectEqual(@as(usize, 4), @offsetOf(TermaEvent, "a"));
    try std.testing.expectEqual(@as(usize, 20), @offsetOf(TermaEvent, "text"));
    try std.testing.expectEqual(@as(usize, 52), @offsetOf(TermaEvent, "text_len"));

    try std.testing.expectEqual(@as(usize, 20), @sizeOf(TermaMetrics));
    try std.testing.expectEqual(@as(usize, 16), @offsetOf(TermaMetrics, "dpi_scale"));
}
