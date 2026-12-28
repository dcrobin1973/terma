const std = @import("std");
const abi = @import("abi.zig");

const RawKind = enum(u32) {
    none = 0,
    quit = 1,
    key_down = 2,
    text = 3,
    mouse_down = 4,
    mouse_up = 5,
    mouse_motion = 6,
    mouse_wheel = 7,
    resize = 8,
    focus_gained = 9,
    focus_lost = 10,
    pty_readable = 11,
};

const RawSdlEvent = extern struct {
    kind: u32,
    keycode: u32,
    scancode: u32,
    mods: u32,
    is_repeat: u8,
    button: u8,
    flipped: u8,
    reserved: u8,
    button_mask: u32,
    x: f32,
    y: f32,
    w: i32,
    h: i32,
    text: ?[*:0]const u8,
};

const shim = struct {
    extern fn terma_sdl_create_window_and_gl(
        win_w: i32,
        win_h: i32,
        out_window: *?*anyopaque,
        out_gl_ctx: *?*anyopaque,
        out_user_event_type: *u32,
    ) c_int;
    extern fn terma_sdl_destroy_window_and_gl(window: ?*anyopaque, gl_ctx: ?*anyopaque) void;
    extern fn terma_sdl_get_window_metrics(
        window: ?*anyopaque,
        out_log_w: *i32,
        out_log_h: *i32,
        out_px_w: *i32,
        out_px_h: *i32,
        out_dpi_scale: *f32,
    ) void;
    extern fn terma_sdl_swap_window(window: ?*anyopaque) void;
    extern fn terma_sdl_set_window_title(window: ?*anyopaque, title: [*:0]const u8) void;
    extern fn terma_sdl_clipboard_get(buf: [*]u8, cap: usize) i32;
    extern fn terma_sdl_clipboard_set(text: [*:0]const u8) i32;
    extern fn terma_sdl_wait_event(
        timeout_ms: i32,
        user_event_type: u32,
        out_ev: *RawSdlEvent,
    ) c_int;
    extern fn terma_sdl_poll_event(user_event_type: u32, out_ev: *RawSdlEvent) c_int;

    extern fn terma_pty_watcher_create(user_event_type: u32, out_handle: *?*anyopaque) c_int;
    extern fn terma_pty_watcher_destroy(handle: ?*anyopaque) void;
    extern fn terma_pty_watcher_set_fd(handle: ?*anyopaque, fd: i32) void;
    extern fn terma_pty_watcher_on_event_consumed(handle: ?*anyopaque) void;
    extern fn terma_pty_watcher_rearm(handle: ?*anyopaque) void;
    extern fn terma_pty_watcher_mark_eof(handle: ?*anyopaque, fd: i32) void;
};

pub const WindowMetrics = struct {
    logical_w: i32,
    logical_h: i32,
    pixel_w: i32,
    pixel_h: i32,
    dpi_scale: f32,
};

pub fn scaleToPixels(coord: f32, logical_size: i32, pixel_size: i32) i32 {
    if (logical_size <= 0 or pixel_size <= 0) {
        return @intFromFloat(@round(coord));
    }
    const scale = @as(f32, @floatFromInt(pixel_size)) / @as(f32, @floatFromInt(logical_size));
    return @intFromFloat(@round(coord * scale));
}

fn roundWheelDelta(delta: f32) i32 {
    if (delta == 0.0) return 0;
    const rounded = @round(delta);
    if (rounded == 0.0) {
        return if (delta > 0.0) 1 else -1;
    }
    return @intFromFloat(rounded);
}

fn utf8SafePrefixLen(utf8: []const u8, max_bytes: usize) usize {
    const cap = @min(utf8.len, max_bytes);
    if (cap == utf8.len) return cap;
    var len = cap;
    while (len > 0) {
        const b = utf8[len];
        if ((b & 0xC0) != 0x80) break;
        len -= 1;
    }
    return len;
}

pub fn translateSdlKeyEvent(
    sdl_keycode: u32,
    scancode: u32,
    mods: u32,
    is_repeat: bool,
) abi.TermaEvent {
    var ev = std.mem.zeroes(abi.TermaEvent);
    ev.kind = abi.TERMA_EVENT_KEY;
    ev.a = @bitCast(sdl_keycode);
    ev.b = if (is_repeat) 1 else 0;
    ev.c = @bitCast(scancode);
    ev.mods = mods;
    return ev;
}

pub fn translateSdlTextEvent(utf8: []const u8) abi.TermaEvent {
    var ev = std.mem.zeroes(abi.TermaEvent);
    if (utf8.len == 0) return ev;

    const copy_len = utf8SafePrefixLen(utf8, ev.text.len);
    if (copy_len == 0) return ev;

    ev.kind = abi.TERMA_EVENT_TEXT;
    @memcpy(ev.text[0..copy_len], utf8[0..copy_len]);
    ev.text_len = @intCast(copy_len);
    return ev;
}

pub fn translateSdlMouseButtonEvent(
    is_down: bool,
    x: f32,
    y: f32,
    button: u8,
    mods: u32,
    logical_w: i32,
    logical_h: i32,
    pixel_w: i32,
    pixel_h: i32,
) abi.TermaEvent {
    var ev = std.mem.zeroes(abi.TermaEvent);
    ev.kind = if (is_down) abi.TERMA_EVENT_MOUSE_DOWN else abi.TERMA_EVENT_MOUSE_UP;
    ev.a = scaleToPixels(x, logical_w, pixel_w);
    ev.b = scaleToPixels(y, logical_h, pixel_h);
    ev.c = @intCast(button);
    ev.mods = mods;
    return ev;
}

pub fn translateSdlMouseMotionEvent(
    x: f32,
    y: f32,
    button_mask: u32,
    mods: u32,
    logical_w: i32,
    logical_h: i32,
    pixel_w: i32,
    pixel_h: i32,
) abi.TermaEvent {
    var ev = std.mem.zeroes(abi.TermaEvent);
    ev.kind = abi.TERMA_EVENT_MOUSE_MOVE;
    ev.a = scaleToPixels(x, logical_w, pixel_w);
    ev.b = scaleToPixels(y, logical_h, pixel_h);
    ev.c = @bitCast(button_mask);
    ev.mods = mods;
    return ev;
}

pub fn translateSdlMouseWheelEvent(
    dx: f32,
    dy: f32,
    flipped: bool,
    mods: u32,
) abi.TermaEvent {
    var ev = std.mem.zeroes(abi.TermaEvent);
    const sign: f32 = if (flipped) -1.0 else 1.0;
    ev.kind = abi.TERMA_EVENT_MOUSE_WHEEL;
    ev.a = roundWheelDelta(dx * sign);
    ev.b = roundWheelDelta(dy * sign);
    ev.mods = mods;
    return ev;
}

pub fn translateSdlResizeEvent(pixel_w: i32, pixel_h: i32) abi.TermaEvent {
    var ev = std.mem.zeroes(abi.TermaEvent);
    ev.kind = abi.TERMA_EVENT_RESIZE;
    ev.a = pixel_w;
    ev.b = pixel_h;
    return ev;
}

pub fn translateSdlFocusEvent(gained: bool) abi.TermaEvent {
    var ev = std.mem.zeroes(abi.TermaEvent);
    ev.kind = abi.TERMA_EVENT_FOCUS;
    ev.a = if (gained) 1 else 0;
    return ev;
}

pub const Window = struct {
    sdl_win: ?*anyopaque = null,
    gl_ctx: ?*anyopaque = null,
    watcher: ?*anyopaque = null,
    user_event_type: u32 = 0,
    metrics: WindowMetrics = .{
        .logical_w = 0,
        .logical_h = 0,
        .pixel_w = 0,
        .pixel_h = 0,
        .dpi_scale = 1.0,
    },

    pub fn init(win_w: i32, win_h: i32) error{WindowInitFailed}!Window {
        var sdl_win: ?*anyopaque = null;
        var gl_ctx: ?*anyopaque = null;
        var user_ev: u32 = 0;

        if (shim.terma_sdl_create_window_and_gl(win_w, win_h, &sdl_win, &gl_ctx, &user_ev) != 0) {
            return error.WindowInitFailed;
        }
        errdefer shim.terma_sdl_destroy_window_and_gl(sdl_win, gl_ctx);

        var watcher: ?*anyopaque = null;
        if (shim.terma_pty_watcher_create(user_ev, &watcher) != 0) {
            return error.WindowInitFailed;
        }

        var w: Window = .{
            .sdl_win = sdl_win,
            .gl_ctx = gl_ctx,
            .watcher = watcher,
            .user_event_type = user_ev,
        };
        w.refreshMetrics();
        return w;
    }

    pub fn deinit(self: *Window) void {
        if (self.watcher != null) {
            shim.terma_pty_watcher_destroy(self.watcher);
            self.watcher = null;
        }
        if (self.sdl_win != null or self.gl_ctx != null) {
            shim.terma_sdl_destroy_window_and_gl(self.sdl_win, self.gl_ctx);
            self.sdl_win = null;
            self.gl_ctx = null;
        }
        self.user_event_type = 0;
    }

    pub fn refreshMetrics(self: *Window) void {
        shim.terma_sdl_get_window_metrics(
            self.sdl_win,
            &self.metrics.logical_w,
            &self.metrics.logical_h,
            &self.metrics.pixel_w,
            &self.metrics.pixel_h,
            &self.metrics.dpi_scale,
        );
    }

    pub fn swap(self: *Window) void {
        shim.terma_sdl_swap_window(self.sdl_win);
    }

    pub fn setTitle(self: *Window, title: [*:0]const u8) void {
        shim.terma_sdl_set_window_title(self.sdl_win, title);
    }

    pub fn clipboardGet(_: *Window, buf: [*]u8, cap: usize) i32 {
        return shim.terma_sdl_clipboard_get(buf, cap);
    }

    pub fn clipboardSet(_: *Window, text: [*:0]const u8) i32 {
        return shim.terma_sdl_clipboard_set(text);
    }

    pub fn setPtyFd(self: *Window, fd: ?std.posix.fd_t) void {
        const raw_fd: i32 = if (fd) |f| @intCast(f) else -1;
        shim.terma_pty_watcher_set_fd(self.watcher, raw_fd);
    }

    pub fn markPtyEof(self: *Window, fd: std.posix.fd_t) void {
        shim.terma_pty_watcher_mark_eof(self.watcher, @intCast(fd));
    }

    fn translateRawEvent(self: *Window, raw: RawSdlEvent) abi.TermaEvent {
        const kind: RawKind = std.enums.fromInt(RawKind, raw.kind) orelse .none;
        return switch (kind) {
            .none => std.mem.zeroes(abi.TermaEvent),
            .quit => blk: {
                var ev = std.mem.zeroes(abi.TermaEvent);
                ev.kind = abi.TERMA_EVENT_QUIT;
                break :blk ev;
            },
            .key_down => translateSdlKeyEvent(
                raw.keycode,
                raw.scancode,
                raw.mods,
                raw.is_repeat != 0,
            ),
            .text => if (raw.text) |ptr|
                translateSdlTextEvent(std.mem.span(ptr))
            else
                std.mem.zeroes(abi.TermaEvent),
            .mouse_down => translateSdlMouseButtonEvent(
                true,
                raw.x,
                raw.y,
                raw.button,
                raw.mods,
                self.metrics.logical_w,
                self.metrics.logical_h,
                self.metrics.pixel_w,
                self.metrics.pixel_h,
            ),
            .mouse_up => translateSdlMouseButtonEvent(
                false,
                raw.x,
                raw.y,
                raw.button,
                raw.mods,
                self.metrics.logical_w,
                self.metrics.logical_h,
                self.metrics.pixel_w,
                self.metrics.pixel_h,
            ),
            .mouse_motion => translateSdlMouseMotionEvent(
                raw.x,
                raw.y,
                raw.button_mask,
                raw.mods,
                self.metrics.logical_w,
                self.metrics.logical_h,
                self.metrics.pixel_w,
                self.metrics.pixel_h,
            ),
            .mouse_wheel => translateSdlMouseWheelEvent(
                raw.x,
                raw.y,
                raw.flipped != 0,
                raw.mods,
            ),
            .resize => blk: {
                self.refreshMetrics();
                break :blk translateSdlResizeEvent(self.metrics.pixel_w, self.metrics.pixel_h);
            },
            .focus_gained => translateSdlFocusEvent(true),
            .focus_lost => translateSdlFocusEvent(false),
            .pty_readable => blk: {
                var ev = std.mem.zeroes(abi.TermaEvent);
                ev.kind = abi.TERMA_EVENT_PTY_READABLE;
                break :blk ev;
            },
        };
    }

    pub fn waitEvents(
        self: *Window,
        timeout_ms: i32,
        out_events: [*]abi.TermaEvent,
        cap: i32,
    ) i32 {
        if (cap <= 0 or self.sdl_win == null) return 0;

        shim.terma_pty_watcher_rearm(self.watcher);

        var count: i32 = 0;
        var pty_emitted = false;
        var raw: RawSdlEvent = undefined;

        var has_ev = shim.terma_sdl_wait_event(timeout_ms, self.user_event_type, &raw) != 0;
        while (has_ev) {
            const ev = self.translateRawEvent(raw);
            if (ev.kind == abi.TERMA_EVENT_PTY_READABLE) {
                shim.terma_pty_watcher_on_event_consumed(self.watcher);
                if (!pty_emitted) {
                    out_events[@intCast(count)] = ev;
                    count += 1;
                    pty_emitted = true;
                }
            } else if (ev.kind != abi.TERMA_EVENT_NONE) {
                out_events[@intCast(count)] = ev;
                count += 1;
            }

            if (count >= cap) break;
            has_ev = shim.terma_sdl_poll_event(self.user_event_type, &raw) != 0;
        }

        return count;
    }
};

test "translateSdlKeyEvent maps keycode and modifier bitmask cleanly" {
    const mods: u32 = 0x0040 | 0x0001; // LCTRL | LSHIFT
    const ev = translateSdlKeyEvent(0x00000063, 6, mods, true);
    try std.testing.expectEqual(abi.TERMA_EVENT_KEY, ev.kind);
    try std.testing.expectEqual(@as(i32, 0x00000063), ev.a);
    try std.testing.expectEqual(@as(i32, 1), ev.b);
    try std.testing.expectEqual(@as(i32, 6), ev.c);
    try std.testing.expectEqual(mods, ev.mods);

    const arrow = translateSdlKeyEvent(0x40000052, 82, 0x0100, false); // Up + LALT
    try std.testing.expectEqual(abi.TERMA_EVENT_KEY, arrow.kind);
    try std.testing.expectEqual(@as(i32, 0x40000052), arrow.a);
    try std.testing.expectEqual(@as(i32, 0), arrow.b);
    try std.testing.expectEqual(@as(u32, 0x0100), arrow.mods);
}

test "translateSdlTextEvent copies UTF-8 without splitting multibyte codepoints" {
    const empty = translateSdlTextEvent("");
    try std.testing.expectEqual(abi.TERMA_EVENT_NONE, empty.kind);

    const ascii = translateSdlTextEvent("hello");
    try std.testing.expectEqual(abi.TERMA_EVENT_TEXT, ascii.kind);
    try std.testing.expectEqual(@as(u8, 5), ascii.text_len);
    try std.testing.expectEqualStrings("hello", ascii.text[0..ascii.text_len]);

    // 10 * 3-byte chars (30 bytes) + 1 * 3-byte char (would be 33 bytes) -> must stop at 30 bytes!
    const multi = "中中中中中中中中中中中";
    const trunc = translateSdlTextEvent(multi);
    try std.testing.expectEqual(abi.TERMA_EVENT_TEXT, trunc.kind);
    try std.testing.expectEqual(@as(u8, 30), trunc.text_len);
    try std.testing.expectEqualStrings("中中中中中中中中中中", trunc.text[0..trunc.text_len]);
}

test "translateSdlMouse events scale to drawable pixels and normalize wheel direction" {
    try std.testing.expectEqual(@as(i32, 200), scaleToPixels(100.0, 800, 1600));
    try std.testing.expectEqual(@as(i32, 100), scaleToPixels(100.0, 800, 800));

    const down = translateSdlMouseButtonEvent(true, 100.5, 50.25, 1, 0x0040, 800, 600, 1600, 1200);
    try std.testing.expectEqual(abi.TERMA_EVENT_MOUSE_DOWN, down.kind);
    try std.testing.expectEqual(@as(i32, 201), down.a);
    try std.testing.expectEqual(@as(i32, 101), down.b);
    try std.testing.expectEqual(@as(i32, 1), down.c);
    try std.testing.expectEqual(@as(u32, 0x0040), down.mods);

    const up = translateSdlMouseButtonEvent(false, 20.0, 30.0, 3, 0, 800, 600, 800, 600);
    try std.testing.expectEqual(abi.TERMA_EVENT_MOUSE_UP, up.kind);
    try std.testing.expectEqual(@as(i32, 3), up.c);

    const move = translateSdlMouseMotionEvent(12.0, 24.0, 0x01, 0x0001, 800, 600, 1600, 1200);
    try std.testing.expectEqual(abi.TERMA_EVENT_MOUSE_MOVE, move.kind);
    try std.testing.expectEqual(@as(i32, 24), move.a);
    try std.testing.expectEqual(@as(i32, 48), move.b);
    try std.testing.expectEqual(@as(i32, 0x01), move.c);
    try std.testing.expectEqual(@as(u32, 0x0001), move.mods);

    const wheel_up = translateSdlMouseWheelEvent(0.0, 3.0, false, 0);
    try std.testing.expectEqual(abi.TERMA_EVENT_MOUSE_WHEEL, wheel_up.kind);
    try std.testing.expectEqual(@as(i32, 3), wheel_up.b);

    const wheel_flip = translateSdlMouseWheelEvent(0.0, 2.0, true, 0);
    try std.testing.expectEqual(@as(i32, -2), wheel_flip.b);

    const wheel_tiny = translateSdlMouseWheelEvent(0.0, 0.2, false, 0);
    try std.testing.expectEqual(@as(i32, 1), wheel_tiny.b);
}

test "translateSdlResizeEvent and translateSdlFocusEvent" {
    const r = translateSdlResizeEvent(1920, 1080);
    try std.testing.expectEqual(abi.TERMA_EVENT_RESIZE, r.kind);
    try std.testing.expectEqual(@as(i32, 1920), r.a);
    try std.testing.expectEqual(@as(i32, 1080), r.b);

    const f_on = translateSdlFocusEvent(true);
    try std.testing.expectEqual(abi.TERMA_EVENT_FOCUS, f_on.kind);
    try std.testing.expectEqual(@as(i32, 1), f_on.a);

    const f_off = translateSdlFocusEvent(false);
    try std.testing.expectEqual(abi.TERMA_EVENT_FOCUS, f_off.kind);
    try std.testing.expectEqual(@as(i32, 0), f_off.a);
}
