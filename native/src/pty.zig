const std = @import("std");

const c = struct {
    extern "c" fn forkpty(
        amaster: *c_int,
        name: ?[*:0]u8,
        termp: ?*const anyopaque,
        winp: ?*const std.posix.winsize,
    ) c_int;
    extern "c" fn setenv(name: [*:0]const u8, value: [*:0]const u8, overwrite: c_int) c_int;
    extern "c" fn execvp(file: [*:0]const u8, argv: [*:null]const ?[*:0]const u8) c_int;
    extern "c" fn close(fd: std.posix.fd_t) c_int;
    extern "c" fn ioctl(fd: std.posix.fd_t, request: c_ulong, ...) c_int;
    extern "c" fn nanosleep(rqtp: *const std.c.timespec, rmtp: ?*std.c.timespec) c_int;
};

const max_args = 64;
const close_wait_steps = 10;
const close_wait_step_ns = 5 * std.time.ns_per_ms;

pub const SpawnError = error{
    TooManyArgs,
    SpawnFailed,
};

pub const SpawnResult = union(enum) {
    ok: Pty,
    err: c_int,
};

pub const Pty = struct {
    master_fd: std.posix.fd_t = -1,
    child_pid: std.posix.pid_t = -1,
    exited: bool = false,
    exit_status: c_int = 0,

    pub fn spawn(
        shell: [*:0]const u8,
        args: []const [*:0]const u8,
        cols: u16,
        rows: u16,
    ) SpawnError!Pty {
        return switch (spawnRaw(shell, args, cols, rows)) {
            .ok => |p| p,
            .err => |e| if (e == @intFromEnum(std.c.E.@"2BIG"))
                error.TooManyArgs
            else
                error.SpawnFailed,
        };
    }

    pub fn spawnRaw(
        shell: [*:0]const u8,
        args: []const [*:0]const u8,
        cols: u16,
        rows: u16,
    ) SpawnResult {
        if (args.len > max_args) {
            return .{ .err = @intFromEnum(std.c.E.@"2BIG") };
        }

        var shell_buf: [4096:0]u8 = undefined;
        const resolved_shell = copyResolvedShell(shell, &shell_buf) orelse {
            return .{ .err = @intFromEnum(std.c.E.NAMETOOLONG) };
        };
        var argv: [max_args + 2]?[*:0]const u8 = undefined;
        argv[0] = resolved_shell;
        for (args, 0..) |arg, i| {
            argv[i + 1] = arg;
        }
        argv[args.len + 1] = null;

        const ws = std.posix.winsize{
            .row = if (rows == 0) 1 else rows,
            .col = if (cols == 0) 1 else cols,
            .xpixel = 0,
            .ypixel = 0,
        };

        var master: c_int = -1;
        const pid = c.forkpty(&master, null, null, &ws);
        if (pid < 0) {
            return .{ .err = @intFromEnum(std.c.errno(pid)) };
        }

        if (pid == 0) {
            _ = c.setenv("TERM", "xterm-256color", 1);
            _ = c.setenv("COLORTERM", "truecolor", 1);
            _ = c.setenv("TERMA", "1", 1);
            _ = c.execvp(resolved_shell, @ptrCast(&argv));
            std.c._exit(127);
        }

        const flag_err = setNonBlockAndCloexec(master);
        if (flag_err != 0) {
            _ = c.close(master);
            _ = std.c.kill(pid, std.c.SIG.KILL);
            _ = reapBlocking(pid);
            return .{ .err = flag_err };
        }

        return .{ .ok = .{
            .master_fd = master,
            .child_pid = pid,
            .exited = false,
            .exit_status = 0,
        } };
    }

    pub fn masterFd(self: *const Pty) ?std.posix.fd_t {
        return if (self.master_fd >= 0) self.master_fd else null;
    }

    pub fn childPid(self: *const Pty) ?std.posix.pid_t {
        return if (!self.exited and self.child_pid > 0) self.child_pid else null;
    }

    pub fn read(self: *Pty, buf: []u8) isize {
        if (self.master_fd < 0) return -1;
        if (buf.len == 0) return 0;

        while (true) {
            const n = std.c.read(self.master_fd, buf.ptr, buf.len);
            if (n > 0) return n;
            if (n == 0) return -1;

            switch (std.c.errno(n)) {
                .INTR => continue,
                .AGAIN => return 0,
                .IO => return -1,
                else => return -1,
            }
        }
    }

    pub fn write(self: *Pty, buf: []const u8) isize {
        if (self.master_fd < 0) return -1;
        if (buf.len == 0) return 0;

        while (true) {
            const n = std.c.write(self.master_fd, buf.ptr, buf.len);
            if (n >= 0) return n;

            switch (std.c.errno(n)) {
                .INTR => continue,
                .AGAIN => return 0,
                else => return -1,
            }
        }
    }

    pub fn resize(self: *Pty, cols: u16, rows: u16, px_w: u16, px_h: u16) i32 {
        if (self.master_fd < 0) {
            return -@as(i32, @intFromEnum(std.c.E.BADF));
        }

        const ws = std.posix.winsize{
            .row = if (rows == 0) 1 else rows,
            .col = if (cols == 0) 1 else cols,
            .xpixel = px_w,
            .ypixel = px_h,
        };

        const rc = c.ioctl(self.master_fd, std.c.T.IOCSWINSZ, &ws);
        if (rc < 0) {
            return -@as(i32, @intFromEnum(std.c.errno(rc)));
        }
        return 0;
    }

    pub fn isAlive(self: *Pty) bool {
        if (self.exited or self.child_pid <= 0) return false;

        while (true) {
            var status: c_int = 0;
            const rc = std.c.waitpid(self.child_pid, &status, std.c.W.NOHANG);
            if (rc == 0) return true;
            if (rc == self.child_pid) {
                self.exited = true;
                self.exit_status = status;
                self.child_pid = -1;
                return false;
            }
            switch (std.c.errno(rc)) {
                .INTR => continue,
                .CHILD => {
                    self.exited = true;
                    self.child_pid = -1;
                    return false;
                },
                else => return false,
            }
        }
    }

    pub fn close(self: *Pty) void {
        if (self.master_fd >= 0) {
            _ = c.close(self.master_fd);
            self.master_fd = -1;
        }

        if (self.exited or self.child_pid <= 0) return;
        if (!self.isAlive()) return;

        const pid = self.child_pid;
        _ = std.c.kill(pid, std.c.SIG.HUP);

        var step: usize = 0;
        while (step < close_wait_steps) : (step += 1) {
            if (!self.isAlive()) return;
            sleepNs(close_wait_step_ns);
        }

        if (self.isAlive()) {
            _ = std.c.kill(pid, std.c.SIG.KILL);
            self.exit_status = reapBlocking(pid);
            self.exited = true;
            self.child_pid = -1;
        }
    }
};

var active: ?Pty = null;

pub fn masterFd() ?std.posix.fd_t {
    if (active) |*p| {
        return p.masterFd();
    }
    return null;
}

pub fn childPid() ?std.posix.pid_t {
    if (active) |*p| {
        return p.childPid();
    }
    return null;
}

pub fn spawnActive(shell: ?[*:0]const u8, cols: u16, rows: u16) i32 {
    closeActive();
    const shell_ptr: [*:0]const u8 = shell orelse "";
    return switch (Pty.spawnRaw(shell_ptr, &.{}, cols, rows)) {
        .ok => |p| {
            active = p;
            return 0;
        },
        .err => |e| -@as(i32, e),
    };
}

pub fn spawnActiveArgv(argv: ?[*]const ?[*:0]const u8, argc: i32, cols: u16, rows: u16) i32 {
    closeActive();
    const raw = argv orelse return -@as(i32, @intFromEnum(std.c.E.INVAL));
    if (argc <= 0) return -@as(i32, @intFromEnum(std.c.E.INVAL));
    const count: usize = @intCast(argc);
    if (count - 1 > max_args) return -@as(i32, @intFromEnum(std.c.E.@"2BIG"));
    const prog = raw[0] orelse return -@as(i32, @intFromEnum(std.c.E.INVAL));
    if (prog[0] == 0) return -@as(i32, @intFromEnum(std.c.E.INVAL));

    var args_buf: [max_args][*:0]const u8 = undefined;
    var i: usize = 1;
    while (i < count) : (i += 1) {
        args_buf[i - 1] = raw[i] orelse "";
    }
    return switch (Pty.spawnRaw(prog, args_buf[0 .. count - 1], cols, rows)) {
        .ok => |p| {
            active = p;
            return 0;
        },
        .err => |e| -@as(i32, e),
    };
}

pub fn readActive(buf: ?[*]u8, cap: usize) isize {
    if (active) |*p| {
        const ptr = buf orelse return -1;
        if (cap == 0) return 0;
        return p.read(ptr[0..cap]);
    }
    return -1;
}

pub fn writeActive(buf: ?[*]const u8, len: usize) isize {
    if (active) |*p| {
        const ptr = buf orelse return -1;
        if (len == 0) return 0;
        return p.write(ptr[0..len]);
    }
    return -1;
}

pub fn resizeActive(cols: u16, rows: u16, px_w: u16, px_h: u16) i32 {
    if (active) |*p| {
        return p.resize(cols, rows, px_w, px_h);
    }
    return -@as(i32, @intFromEnum(std.c.E.BADF));
}

pub fn isAliveActive() u8 {
    if (active) |*p| {
        return if (p.isAlive()) 1 else 0;
    }
    return 0;
}

pub fn closeActive() void {
    if (active) |*p| {
        p.close();
        active = null;
    }
}

fn resolveShell(shell: [*:0]const u8) [*:0]const u8 {
    if (shell[0] != 0) return shell;
    if (std.c.getenv("SHELL")) |env_shell| {
        if (env_shell[0] != 0) return env_shell;
    }
    return "/bin/sh";
}

fn copyResolvedShell(shell: [*:0]const u8, buf: *[4096:0]u8) ?[*:0]const u8 {
    const src = std.mem.span(resolveShell(shell));
    if (src.len >= buf.len) return null;
    @memcpy(buf[0..src.len], src);
    buf[src.len] = 0;
    return @ptrCast(buf.ptr);
}

fn setNonBlockAndCloexec(fd: std.posix.fd_t) c_int {
    const fd_flags = std.c.fcntl(fd, std.c.F.GETFD, @as(c_int, 0));
    if (fd_flags < 0) return @intFromEnum(std.c.errno(fd_flags));
    const set_fd_rc = std.c.fcntl(fd, std.c.F.SETFD, fd_flags | std.c.FD_CLOEXEC);
    if (set_fd_rc < 0) return @intFromEnum(std.c.errno(set_fd_rc));

    const fl_raw = std.c.fcntl(fd, std.c.F.GETFL, @as(c_int, 0));
    if (fl_raw < 0) return @intFromEnum(std.c.errno(fl_raw));
    var fl: std.c.O = @bitCast(@as(u32, @bitCast(fl_raw)));
    fl.NONBLOCK = true;
    const set_fl_rc = std.c.fcntl(
        fd,
        std.c.F.SETFL,
        @as(c_int, @bitCast(@as(u32, @bitCast(fl)))),
    );
    if (set_fl_rc < 0) return @intFromEnum(std.c.errno(set_fl_rc));
    return 0;
}

fn reapBlocking(pid: std.posix.pid_t) c_int {
    var status: c_int = 0;
    while (true) {
        const rc = std.c.waitpid(pid, &status, 0);
        if (rc == pid) return status;
        if (rc < 0 and std.c.errno(rc) == .INTR) continue;
        return status;
    }
}

fn sleepNs(ns: i64) void {
    const ts = std.c.timespec{
        .sec = @divFloor(ns, std.time.ns_per_s),
        .nsec = @mod(ns, std.time.ns_per_s),
    };
    _ = c.nanosleep(&ts, null);
}

fn collectOutput(p: *Pty, out: []u8) ![]const u8 {
    var total: usize = 0;
    const fd = p.masterFd() orelse return error.MissingMasterFd;
    var fds = [_]std.posix.pollfd{.{
        .fd = fd,
        .events = std.posix.POLL.IN | std.posix.POLL.HUP | std.posix.POLL.ERR,
        .revents = 0,
    }};

    var eof_seen = false;
    var attempts: usize = 0;
    while (attempts < 200) : (attempts += 1) {
        if (!eof_seen) {
            fds[0].revents = 0;
            _ = std.posix.poll(&fds, 20) catch 0;
            while (total < out.len) {
                const n = p.read(out[total..]);
                if (n > 0) {
                    total += @intCast(n);
                } else if (n == 0) {
                    break;
                } else {
                    eof_seen = true;
                    break;
                }
            }
        }
        if (eof_seen and !p.isAlive()) break;
        if (eof_seen) sleepNs(5 * std.time.ns_per_ms);
    }
    return out[0..total];
}

test "pty spawns child, reads output, and detects exit" {
    var p = try Pty.spawn("/bin/sh", &.{ "-c", "printf TERMA_PTY_OK" }, 80, 24);
    defer p.close();

    var buf: [4096]u8 = undefined;
    const output = try collectOutput(&p, &buf);
    try std.testing.expect(std.mem.indexOf(u8, output, "TERMA_PTY_OK") != null);
    try std.testing.expect(!p.isAlive());
    try std.testing.expect(!p.isAlive());
}

test "pty resize updates TIOCSWINSZ visible to child" {
    var p = try Pty.spawn("/bin/sh", &.{ "-c", "stty size" }, 91, 33);
    defer p.close();

    var buf: [4096]u8 = undefined;
    const output = try collectOutput(&p, &buf);
    try std.testing.expect(std.mem.indexOf(u8, output, "33 91") != null);
}

test "pty live resize, non-blocking read, write, and env vars" {
    var p = try Pty.spawn(
        "/bin/sh",
        &.{ "-c", "printf '%s|%s|%s|' \"$TERM\" \"$COLORTERM\" \"$TERMA\"; stty size; read line; printf 'ECHO:%s|' \"$line\"; stty size" },
        80,
        24,
    );
    defer p.close();

    var buf: [4096]u8 = undefined;
    var total: usize = 0;
    const fd = p.masterFd().?;
    var fds = [_]std.posix.pollfd{.{
        .fd = fd,
        .events = std.posix.POLL.IN | std.posix.POLL.HUP | std.posix.POLL.ERR,
        .revents = 0,
    }};

    var attempts: usize = 0;
    while (attempts < 100 and std.mem.indexOf(u8, buf[0..total], "24 80") == null) : (attempts += 1) {
        fds[0].revents = 0;
        _ = std.posix.poll(&fds, 20) catch 0;
        const n = p.read(buf[total..]);
        if (n > 0) total += @intCast(n);
    }
    try std.testing.expect(std.mem.indexOf(u8, buf[0..total], "xterm-256color|truecolor|1|") != null);
    try std.testing.expect(std.mem.indexOf(u8, buf[0..total], "24 80") != null);
    try std.testing.expectEqual(@as(isize, 0), p.read(buf[total..]));

    try std.testing.expectEqual(@as(i32, 0), p.resize(100, 42, 800, 672));
    const input = "hello_pty\n";
    try std.testing.expectEqual(@as(isize, input.len), p.write(input));

    var eof_seen = false;
    attempts = 0;
    while (attempts < 100 and !(eof_seen and !p.isAlive())) : (attempts += 1) {
        if (!eof_seen) {
            fds[0].revents = 0;
            _ = std.posix.poll(&fds, 20) catch 0;
            const n = p.read(buf[total..]);
            if (n > 0) {
                total += @intCast(n);
            } else if (n < 0) {
                eof_seen = true;
            }
        } else {
            sleepNs(5 * std.time.ns_per_ms);
        }
    }
    try std.testing.expect(std.mem.indexOf(u8, buf[0..total], "ECHO:hello_pty|") != null);
    try std.testing.expect(std.mem.indexOf(u8, buf[0..total], "42 100") != null);
    try std.testing.expect(!p.isAlive());
}

test "pty empty shell falls back to SHELL or /bin/sh" {
    var p = try Pty.spawn("", &.{ "-c", "printf FALLBACK_OK" }, 80, 24);
    defer p.close();

    var buf: [4096]u8 = undefined;
    const output = try collectOutput(&p, &buf);
    try std.testing.expect(std.mem.indexOf(u8, output, "FALLBACK_OK") != null);
}

test "copyResolvedShell copies shell into caller-owned buffer and rejects overlong paths" {
    var buf: [4096:0]u8 = undefined;
    const explicit = copyResolvedShell("/bin/zsh", &buf) orelse return error.ExpectedShell;
    try std.testing.expectEqualStrings("/bin/zsh", std.mem.span(explicit));
    try std.testing.expect(@intFromPtr(explicit) == @intFromPtr(&buf));

    const fallback = copyResolvedShell("", &buf) orelse return error.ExpectedShell;
    try std.testing.expect(std.mem.span(fallback).len > 0);
    try std.testing.expect(@intFromPtr(fallback) == @intFromPtr(&buf));

    var too_long: [4096:0]u8 = undefined;
    @memset(too_long[0..too_long.len], 'a');
    too_long[too_long.len] = 0;
    try std.testing.expect(copyResolvedShell(&too_long, &buf) == null);
}
