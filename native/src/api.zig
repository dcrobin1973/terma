const std = @import("std");
pub const abi = @import("abi.zig");

export fn terma_abi_version() callconv(.c) i32 {
    return abi.TERMA_ABI_VERSION;
}

export fn terma_cell_sizeof() callconv(.c) i32 {
    return @intCast(@sizeOf(abi.TermaCell));
}

export fn terma_init(
    font_family: ?[*:0]const u8,
    font_size: f32,
    ligatures: u8,
    win_w: i32,
    win_h: i32,
) callconv(.c) i32 {
    _ = font_family;
    _ = font_size;
    _ = ligatures;
    _ = win_w;
    _ = win_h;
    return -1;
}

export fn terma_shutdown() callconv(.c) void {}

export fn terma_pty_spawn(
    shell: ?[*:0]const u8,
    cols: u16,
    rows: u16,
) callconv(.c) i32 {
    _ = shell;
    _ = cols;
    _ = rows;
    return -1;
}

export fn terma_pty_read(buf: ?[*]u8, cap: usize) callconv(.c) isize {
    _ = buf;
    _ = cap;
    return -1;
}

export fn terma_pty_write(buf: ?[*]const u8, len: usize) callconv(.c) isize {
    _ = buf;
    _ = len;
    return -1;
}

export fn terma_pty_resize(cols: u16, rows: u16, px_w: u16, px_h: u16) callconv(.c) i32 {
    _ = cols;
    _ = rows;
    _ = px_w;
    _ = px_h;
    return -1;
}

export fn terma_pty_is_alive() callconv(.c) u8 {
    return 0;
}

export fn terma_pty_close() callconv(.c) void {}

export fn terma_wait_events(
    timeout_ms: i32,
    out_events: ?[*]abi.TermaEvent,
    cap: i32,
) callconv(.c) i32 {
    _ = timeout_ms;
    _ = out_events;
    _ = cap;
    return 0;
}

export fn terma_render_frame(
    shell_cells: ?[*]const abi.TermaCell,
    rows: i32,
    cols: i32,
    shell_bg_rgba: u32,
    cursor: ?*const abi.TermaCursor,
    deck_frame: ?*const abi.TermaDeckFrame,
) callconv(.c) void {
    _ = shell_cells;
    _ = rows;
    _ = cols;
    _ = shell_bg_rgba;
    _ = cursor;
    _ = deck_frame;
}

export fn terma_load_logo_image(path: ?[*:0]const u8) callconv(.c) u32 {
    _ = path;
    return 0;
}

export fn terma_unload_logo_image(tex_id: u32) callconv(.c) void {
    _ = tex_id;
}

export fn terma_reload_font(
    font_family: ?[*:0]const u8,
    font_size: f32,
    ligatures: u8,
) callconv(.c) i32 {
    _ = font_family;
    _ = font_size;
    _ = ligatures;
    return -1;
}

export fn terma_poll_telemetry(out_stats: ?*abi.TermaTelemetry) callconv(.c) i32 {
    _ = out_stats;
    return -1;
}

export fn terma_get_static_sysinfo(out_info: ?*abi.TermaStaticSysInfo) callconv(.c) i32 {
    _ = out_info;
    return -1;
}

export fn terma_clipboard_get(buf: ?[*]u8, cap: usize) callconv(.c) i32 {
    _ = buf;
    _ = cap;
    return -1;
}

export fn terma_clipboard_set(text: ?[*:0]const u8) callconv(.c) i32 {
    _ = text;
    return -1;
}

export fn terma_set_window_title(title: ?[*:0]const u8) callconv(.c) void {
    _ = title;
}

export fn terma_get_metrics(out_metrics: ?*abi.TermaMetrics) callconv(.c) i32 {
    _ = out_metrics;
    return -1;
}

test "terma_abi_version and terma_cell_sizeof" {
    try std.testing.expectEqual(@as(i32, 1), terma_abi_version());
    try std.testing.expectEqual(@as(i32, 16), terma_cell_sizeof());
}

test {
    std.testing.refAllDecls(abi);
    _ = abi;
}
