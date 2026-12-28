const std = @import("std");
pub const abi = @import("abi.zig");
pub const pty = @import("pty.zig");
pub const telemetry = @import("telemetry.zig");
pub const image = @import("image.zig");
pub const font = @import("font.zig");
pub const renderer = @import("renderer.zig");
pub const window = @import("window.zig");

const allocator = std.heap.c_allocator;

var telemetry_collector: telemetry.TelemetryCollector = .{};
var active_window: ?window.Window = null;
var active_font: ?font.FontEngine = null;
var active_renderer: ?renderer.Renderer = null;
var padding_x: i32 = 0;
var padding_y: i32 = 0;

export fn terma_abi_version() callconv(.c) i32 {
    return abi.TERMA_ABI_VERSION;
}

export fn terma_cell_sizeof() callconv(.c) i32 {
    return @intCast(@sizeOf(abi.TermaCell));
}

fn initInner(
    font_family: ?[*:0]const u8,
    font_size: f32,
    ligatures: u8,
    win_w: i32,
    win_h: i32,
) !void {
    if (win_w <= 0 or win_h <= 0) return error.InvalidWindowSize;
    terma_shutdown();

    var win = try window.Window.init(win_w, win_h);
    errdefer win.deinit();

    const family_slice: []const u8 = if (font_family) |p| std.mem.span(p) else "monospace";
    const dpi_scale: f32 = if (win.metrics.dpi_scale > 0.0) win.metrics.dpi_scale else 1.0;

    var fe = try font.FontEngine.init(allocator, family_slice, font_size, dpi_scale, ligatures != 0);
    errdefer fe.deinit();

    var rend = try renderer.Renderer.init(allocator);
    errdefer rend.deinit();
    rend.setPadding(padding_x, padding_y);

    win.setPtyFd(pty.masterFd());

    active_window = win;
    active_font = fe;
    active_renderer = rend;
}

extern fn terma_sdl_set_app_id(app_id: ?[*:0]const u8) void;

export fn terma_set_app_id(app_id: ?[*:0]const u8) callconv(.c) void {
    terma_sdl_set_app_id(app_id);
}

export fn terma_init(
    font_family: ?[*:0]const u8,
    font_size: f32,
    ligatures: u8,
    win_w: i32,
    win_h: i32,
) callconv(.c) i32 {
    initInner(font_family, font_size, ligatures, win_w, win_h) catch return -1;
    return 0;
}

export fn terma_shutdown() callconv(.c) void {
    if (active_window) |*w| {
        w.setPtyFd(null);
    }
    if (active_renderer) |*r| {
        r.deinit();
        active_renderer = null;
    }
    if (active_font) |*f| {
        f.deinit();
        active_font = null;
    }
    if (active_window) |*w| {
        w.deinit();
        active_window = null;
    }
}

export fn terma_pty_spawn(
    shell: ?[*:0]const u8,
    cols: u16,
    rows: u16,
) callconv(.c) i32 {
    if (active_window) |*w| {
        w.setPtyFd(null);
    }
    const rc = pty.spawnActive(shell, cols, rows);
    if (rc == 0) {
        if (active_window) |*w| {
            w.setPtyFd(pty.masterFd());
        }
    }
    return rc;
}

export fn terma_pty_spawn_argv(
    argv: ?[*]const ?[*:0]const u8,
    argc: i32,
    cols: u16,
    rows: u16,
) callconv(.c) i32 {
    if (active_window) |*w| {
        w.setPtyFd(null);
    }
    const rc = pty.spawnActiveArgv(argv, argc, cols, rows);
    if (rc == 0) {
        if (active_window) |*w| {
            w.setPtyFd(pty.masterFd());
        }
    }
    return rc;
}

export fn terma_pty_read(buf: ?[*]u8, cap: usize) callconv(.c) isize {
    const fd = pty.masterFd();
    const n = pty.readActive(buf, cap);
    if (n < 0) {
        if (active_window) |*w| {
            if (fd) |f| w.markPtyEof(f);
        }
    }
    return n;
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
    if (active_window) |*w| {
        w.setPtyFd(null);
    }
    pty.closeActive();
}

export fn terma_wait_events(
    timeout_ms: i32,
    out_events: ?[*]abi.TermaEvent,
    cap: i32,
) callconv(.c) i32 {
    const ptr = out_events orelse return 0;
    if (cap <= 0) return 0;
    if (active_window) |*w| {
        return w.waitEvents(timeout_ms, ptr, cap);
    }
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
    if (active_window) |*w| {
        if (active_renderer) |*r| {
            if (active_font) |*f| {
                w.refreshMetrics();
                if (w.metrics.pixel_w <= 0 or w.metrics.pixel_h <= 0) return;
                r.renderFrame(
                    f,
                    w.metrics.pixel_w,
                    w.metrics.pixel_h,
                    shell_cells,
                    rows,
                    cols,
                    shell_bg_rgba,
                    cursor,
                    deck_frame,
                );
                w.swap();
            }
        }
    }
}

export fn terma_load_logo_image(path: ?[*:0]const u8) callconv(.c) u32 {
    const p = path orelse return 0;
    if (active_renderer) |*r| {
        return r.loadLogo(std.mem.span(p));
    }
    return 0;
}

export fn terma_unload_logo_image(tex_id: u32) callconv(.c) void {
    if (active_renderer) |*r| {
        r.unloadLogo(tex_id);
    }
}

export fn terma_reload_font(
    font_family: ?[*:0]const u8,
    font_size: f32,
    ligatures: u8,
) callconv(.c) i32 {
    if (active_window) |*w| {
        if (active_font) |*f| {
            w.refreshMetrics();
            const family_slice: []const u8 = if (font_family) |p| std.mem.span(p) else "monospace";
            const dpi_scale: f32 = if (w.metrics.dpi_scale > 0.0) w.metrics.dpi_scale else 1.0;
            f.reload(family_slice, font_size, dpi_scale, ligatures != 0) catch return -1;
            return 0;
        }
    }
    return -1;
}

export fn terma_set_padding(pad_x: i32, pad_y: i32) callconv(.c) void {
    padding_x = @max(@as(i32, 0), pad_x);
    padding_y = @max(@as(i32, 0), pad_y);
    if (active_renderer) |*r| {
        r.setPadding(padding_x, padding_y);
    }
}

export fn terma_poll_telemetry(out_stats: ?*abi.TermaTelemetry) callconv(.c) i32 {
    const stats = out_stats orelse return -1;
    return telemetry_collector.poll(stats);
}

export fn terma_get_static_sysinfo(out_info: ?*abi.TermaStaticSysInfo) callconv(.c) i32 {
    const info = out_info orelse return -1;
    return telemetry.readStaticSysInfo(info);
}

export fn terma_get_active_shell(buf: ?[*]u8, cap: usize) callconv(.c) i32 {
    const dst = buf orelse return -1;
    if (cap == 0) return -1;
    var tmp: [128]u8 = undefined;
    const name = telemetry.detectLiveShell(pty.masterFd(), pty.childPid(), &tmp);
    const n = @min(name.len, cap - 1);
    @memcpy(dst[0..n], name[0..n]);
    dst[n] = 0;
    return @intCast(n);
}

export fn terma_clipboard_get(buf: ?[*]u8, cap: usize) callconv(.c) i32 {
    const ptr = buf orelse return -1;
    if (cap == 0) return -1;
    if (active_window) |*w| {
        return w.clipboardGet(ptr, cap);
    }
    return -1;
}

export fn terma_clipboard_set(text: ?[*:0]const u8) callconv(.c) i32 {
    const ptr = text orelse return -1;
    if (active_window) |*w| {
        return w.clipboardSet(ptr);
    }
    return -1;
}

export fn terma_set_window_title(title: ?[*:0]const u8) callconv(.c) void {
    const ptr = title orelse return;
    if (active_window) |*w| {
        w.setTitle(ptr);
    }
}

export fn terma_get_metrics(out_metrics: ?*abi.TermaMetrics) callconv(.c) i32 {
    const out = out_metrics orelse return -1;
    if (active_window) |*w| {
        if (active_font) |*f| {
            w.refreshMetrics();
            const cm = f.cellMetrics();
            out.* = .{
                .cell_w = cm.w,
                .cell_h = cm.h,
                .win_w = w.metrics.pixel_w,
                .win_h = w.metrics.pixel_h,
                .dpi_scale = w.metrics.dpi_scale,
            };
            return 0;
        }
    }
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

test "terma_get_active_shell tracks live PTY shell switch and ignores transient child command" {
    try std.testing.expectEqual(@as(i32, -1), terma_get_active_shell(null, 32));
    try std.testing.expectEqual(@as(i32, -1), terma_get_active_shell(@ptrFromInt(1), 0));

    // Spawn sh which switches into bash (with job control so it takes foreground pgrp)
    // running a transient sleep; live shell must report "bash" (not "sh", "fish", or "sleep").
    const argv = [_]?[*:0]const u8{ "/bin/sh", "-c", "bash -m -c 'sleep 0.4; true'; true" };
    try std.testing.expectEqual(@as(i32, 0), terma_pty_spawn_argv(&argv, 3, 80, 24));
    defer terma_pty_close();

    var shell_buf: [64]u8 = undefined;
    var saw_bash = false;
    var attempts: usize = 0;
    while (attempts < 40) : (attempts += 1) {
        const n = terma_get_active_shell(&shell_buf, shell_buf.len);
        if (n > 0 and std.mem.eql(u8, shell_buf[0..@intCast(n)], "bash")) {
            saw_bash = true;
            break;
        }
        var empty = [_]std.posix.pollfd{};
        _ = std.posix.poll(&empty, 15) catch 0;
    }
    try std.testing.expect(saw_bash);
}

test "uninitialized window/renderer C ABI exports fail safely without crashing" {
    try std.testing.expectEqual(@as(i32, -1), terma_init("monospace", 12.0, 1, 0, 100));
    try std.testing.expectEqual(@as(i32, 0), terma_wait_events(0, null, 0));
    terma_render_frame(null, 0, 0, 0, null, null);
    try std.testing.expectEqual(@as(u32, 0), terma_load_logo_image(null));
    try std.testing.expectEqual(@as(u32, 0), terma_load_logo_image("/nonexistent/logo.png"));
    terma_unload_logo_image(0);
    try std.testing.expectEqual(@as(i32, -1), terma_reload_font("monospace", 12.0, 1));
    terma_set_padding(-4, 8);
    try std.testing.expectEqual(@as(i32, 0), padding_x);
    try std.testing.expectEqual(@as(i32, 8), padding_y);
    terma_set_padding(0, 0);
    var clip: [16]u8 = undefined;
    try std.testing.expectEqual(@as(i32, -1), terma_clipboard_get(&clip, clip.len));
    try std.testing.expectEqual(@as(i32, -1), terma_clipboard_set("hello"));
    terma_set_window_title(null);
    var metrics: abi.TermaMetrics = undefined;
    try std.testing.expectEqual(@as(i32, -1), terma_get_metrics(&metrics));
    terma_shutdown();
}

test {
    std.testing.refAllDecls(abi);
    std.testing.refAllDecls(pty);
    std.testing.refAllDecls(telemetry);
    std.testing.refAllDecls(image);
    std.testing.refAllDecls(font);
    std.testing.refAllDecls(renderer);
    std.testing.refAllDecls(window);
    _ = abi;
    _ = pty;
    _ = telemetry;
    _ = image;
    _ = font;
    _ = renderer;
    _ = window;
}
