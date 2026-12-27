const std = @import("std");
pub const abi = @import("abi.zig");
pub const pty = @import("pty.zig");
pub const telemetry = @import("telemetry.zig");
pub const image = @import("image.zig");

var telemetry_collector: telemetry.TelemetryCollector = .{};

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
    return pty.spawnActive(shell, cols, rows);
}

export fn terma_pty_read(buf: ?[*]u8, cap: usize) callconv(.c) isize {
    return pty.readActive(buf, cap);
}

export fn terma_pty_write(buf: ?[*]const u8, len: usize) callconv(.c) isize {
    return pty.writeActive(buf, len);
}

export fn terma_pty_resize(cols: u16, rows: u16, px_w: u16, px_h: u16) callconv(.c) i32 {
    return pty.resizeActive(cols, rows, px_w, px_h);
}

export fn terma_pty_is_alive() callconv(.c) u8 {
    return pty.isAliveActive();
}

export fn terma_pty_close() callconv(.c) void {
    pty.closeActive();
}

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
    const stats = out_stats orelse return -1;
    return telemetry_collector.poll(stats);
}

export fn terma_get_static_sysinfo(out_info: ?*abi.TermaStaticSysInfo) callconv(.c) i32 {
    const info = out_info orelse return -1;
    return telemetry.readStaticSysInfo(info);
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

test "terma_pty C ABI lifecycle and masterFd helper" {
    try std.testing.expectEqual(@as(u8, 0), terma_pty_is_alive());
    try std.testing.expect(pty.masterFd() == null);
    try std.testing.expectEqual(@as(i32, 0), terma_pty_spawn("/bin/sh", 80, 24));
    defer terma_pty_close();

    try std.testing.expectEqual(@as(u8, 1), terma_pty_is_alive());
    const fd = pty.masterFd() orelse return error.MissingMasterFd;
    try std.testing.expectEqual(@as(i32, 0), terma_pty_resize(95, 31, 760, 496));

    const cmd = "printf TERMA_ABI_OK; stty size; exit\n";
    try std.testing.expectEqual(@as(isize, cmd.len), terma_pty_write(cmd.ptr, cmd.len));

    var buf: [4096]u8 = undefined;
    var total: usize = 0;
    var fds = [_]std.posix.pollfd{.{
        .fd = fd,
        .events = std.posix.POLL.IN | std.posix.POLL.HUP | std.posix.POLL.ERR,
        .revents = 0,
    }};
    var eof_seen = false;
    var attempts: usize = 0;
    while (attempts < 200 and !(eof_seen and terma_pty_is_alive() == 0)) : (attempts += 1) {
        if (!eof_seen) {
            fds[0].revents = 0;
            _ = std.posix.poll(&fds, 20) catch 0;
            while (total < buf.len) {
                const n = terma_pty_read(buf[total..].ptr, buf.len - total);
                if (n > 0) {
                    total += @intCast(n);
                } else if (n == 0) {
                    break;
                } else {
                    eof_seen = true;
                    break;
                }
            }
        } else {
            var empty = [_]std.posix.pollfd{};
            _ = std.posix.poll(&empty, 5) catch 0;
        }
    }

    const output = buf[0..total];
    try std.testing.expect(std.mem.indexOf(u8, output, "TERMA_ABI_OK") != null);
    try std.testing.expect(std.mem.indexOf(u8, output, "31 95") != null);
    try std.testing.expectEqual(@as(u8, 0), terma_pty_is_alive());

    terma_pty_close();
    try std.testing.expect(pty.masterFd() == null);
    try std.testing.expectEqual(@as(u8, 0), terma_pty_is_alive());
}

test "terma_poll_telemetry and terma_get_static_sysinfo C ABI" {
    try std.testing.expectEqual(@as(i32, -1), terma_poll_telemetry(null));
    try std.testing.expectEqual(@as(i32, -1), terma_get_static_sysinfo(null));

    var stats: abi.TermaTelemetry = undefined;
    try std.testing.expectEqual(@as(i32, 0), terma_poll_telemetry(&stats));
    try std.testing.expect(stats.mem_total_bytes > 0);
    try std.testing.expect(stats.mem_used_bytes <= stats.mem_total_bytes);

    var info: abi.TermaStaticSysInfo = undefined;
    try std.testing.expectEqual(@as(i32, 0), terma_get_static_sysinfo(&info));
    try std.testing.expect(std.mem.sliceTo(&info.os_name, 0).len > 0);
    try std.testing.expect(std.mem.sliceTo(&info.kernel, 0).len > 0);
}

test {
    std.testing.refAllDecls(abi);
    std.testing.refAllDecls(pty);
    std.testing.refAllDecls(telemetry);
    std.testing.refAllDecls(image);
    _ = abi;
    _ = pty;
    _ = telemetry;
    _ = image;
}
