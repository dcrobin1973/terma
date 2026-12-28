const std = @import("std");
const abi = @import("abi.zig");

const max_path_bytes = 4096;
const max_temp_milli_c: i64 = 200_000;
const min_temp_milli_c: i64 = -100_000;

const preferred_hwmon_chips = [_][]const u8{
    "k10temp",
    "coretemp",
    "zenpower",
    "x86_pkg_temp",
};

pub const CpuTimes = struct {
    total: u64,
    idle: u64,
};

pub const MemInfo = struct {
    used: u64,
    total: u64,
};

pub fn parseProcStat(contents: []const u8) error{InvalidFormat}!CpuTimes {
    var lines = std.mem.splitScalar(u8, contents, '\n');
    while (lines.next()) |raw_line| {
        const line = std.mem.trim(u8, raw_line, " \t\r");
        if (!std.mem.startsWith(u8, line, "cpu")) continue;
        if (line.len < 4 or (line[3] != ' ' and line[3] != '\t')) continue;

        var fields = std.mem.tokenizeAny(u8, line[3..], " \t");
        var values: [8]u64 = .{ 0, 0, 0, 0, 0, 0, 0, 0 };
        var count: usize = 0;
        while (count < values.len) {
            const tok = fields.next() orelse break;
            values[count] = std.fmt.parseInt(u64, tok, 10) catch return error.InvalidFormat;
            count += 1;
        }
        if (count < 4) return error.InvalidFormat;

        // Linux /proc/stat already includes guest (col 9) and guest_nice (col 10)
        // in user (col 1) and nice (col 2), so sum only the first 8 columns.
        const idle = values[3] +| values[4];
        const non_idle = values[0] +| values[1] +| values[2] +| values[5] +| values[6] +| values[7];
        return .{
            .total = idle +| non_idle,
            .idle = idle,
        };
    }
    return error.InvalidFormat;
}

pub fn computeCpuPercent(prev: CpuTimes, curr: CpuTimes) f32 {
    if (curr.total <= prev.total) return 0.0;
    const d_total = curr.total - prev.total;
    const d_idle = if (curr.idle >= prev.idle) curr.idle - prev.idle else 0;
    if (d_idle >= d_total) return 0.0;
    const busy = d_total - d_idle;
    const pct = (@as(f64, @floatFromInt(busy)) / @as(f64, @floatFromInt(d_total))) * 100.0;
    return @floatCast(std.math.clamp(pct, 0.0, 100.0));
}

pub fn parseProcMeminfo(contents: []const u8) error{InvalidFormat}!MemInfo {
    var total_kb: ?u64 = null;
    var avail_kb: ?u64 = null;
    var free_kb: u64 = 0;
    var buffers_kb: u64 = 0;
    var cached_kb: u64 = 0;

    var lines = std.mem.splitScalar(u8, contents, '\n');
    while (lines.next()) |raw_line| {
        const line = std.mem.trim(u8, raw_line, " \t\r");
        if (parseMeminfoValue(line, "MemTotal:")) |v| {
            total_kb = v;
        } else if (parseMeminfoValue(line, "MemAvailable:")) |v| {
            avail_kb = v;
        } else if (parseMeminfoValue(line, "MemFree:")) |v| {
            free_kb = v;
        } else if (parseMeminfoValue(line, "Buffers:")) |v| {
            buffers_kb = v;
        } else if (parseMeminfoValue(line, "Cached:")) |v| {
            cached_kb = v;
        }
    }

    const total_val = total_kb orelse return error.InvalidFormat;
    if (total_val == 0) return error.InvalidFormat;

    const avail_val = avail_kb orelse (free_kb +| buffers_kb +| cached_kb);
    const used_kb = if (avail_val >= total_val) 0 else total_val - avail_val;
    return .{
        .used = used_kb *| 1024,
        .total = total_val *| 1024,
    };
}

fn parseMeminfoValue(line: []const u8, key: []const u8) ?u64 {
    if (!std.mem.startsWith(u8, line, key)) return null;
    var tokens = std.mem.tokenizeAny(u8, line[key.len..], " \t");
    const num = tokens.next() orelse return null;
    return std.fmt.parseInt(u64, num, 10) catch null;
}

pub fn parseProcUptime(contents: []const u8) error{InvalidFormat}!u64 {
    var tokens = std.mem.tokenizeAny(u8, contents, " \t\r\n");
    const first = tokens.next() orelse return error.InvalidFormat;
    const dot = std.mem.indexOfScalar(u8, first, '.');
    const whole = if (dot) |idx| first[0..idx] else first;
    if (whole.len == 0) return error.InvalidFormat;
    return std.fmt.parseInt(u64, whole, 10) catch error.InvalidFormat;
}

pub fn parseOsRelease(contents: []const u8, out_buf: []u8) []const u8 {
    var fallback: ?[]const u8 = null;
    var lines = std.mem.splitScalar(u8, contents, '\n');
    while (lines.next()) |raw_line| {
        const line = std.mem.trim(u8, raw_line, " \t\r");
        if (line.len == 0 or line[0] == '#') continue;
        if (std.mem.startsWith(u8, line, "PRETTY_NAME=")) {
            return copyUnquoted(line["PRETTY_NAME=".len..], out_buf);
        } else if (fallback == null and std.mem.startsWith(u8, line, "NAME=")) {
            fallback = line["NAME=".len..];
        }
    }
    if (fallback) |raw_name| {
        return copyUnquoted(raw_name, out_buf);
    }
    return "";
}

fn copyUnquoted(raw_value: []const u8, out_buf: []u8) []const u8 {
    var value = std.mem.trim(u8, raw_value, " \t\r");
    var quote: ?u8 = null;
    if (value.len >= 2 and (value[0] == '"' or value[0] == '\'') and value[value.len - 1] == value[0]) {
        quote = value[0];
        value = value[1 .. value.len - 1];
    }

    var written: usize = 0;
    var i: usize = 0;
    while (i < value.len and written < out_buf.len) : (i += 1) {
        if (quote == '"' and value[i] == '\\' and i + 1 < value.len) {
            i += 1;
        }
        out_buf[written] = value[i];
        written += 1;
    }
    return out_buf[0..written];
}

pub fn readBestTempMilliC(hwmon_dir: []const u8, thermal_dir: []const u8) ?i64 {
    if (hwmon_dir.len > 0) {
        if (scanHwmonDir(hwmon_dir)) |milli_c| return milli_c;
    }
    if (thermal_dir.len > 0) {
        if (scanThermalDir(thermal_dir)) |milli_c| return milli_c;
    }
    return null;
}

pub fn tempFromDir(hwmon_dir: []const u8) f32 {
    const milli_c = readBestTempMilliC(hwmon_dir, "") orelse return std.math.nan(f32);
    return @as(f32, @floatFromInt(milli_c)) / 1000.0;
}

fn hwmonPriority(name: []const u8) usize {
    for (preferred_hwmon_chips, 0..) |chip, prio| {
        if (std.mem.eql(u8, name, chip)) return prio;
    }
    return preferred_hwmon_chips.len;
}

fn scanHwmonDir(hwmon_dir: []const u8) ?i64 {
    var dir_z_buf: [max_path_bytes]u8 = undefined;
    const dir_z = toCStr(hwmon_dir, &dir_z_buf) orelse return null;
    const dp = std.c.opendir(dir_z) orelse return null;
    defer _ = std.c.closedir(dp);

    var best_prio: usize = preferred_hwmon_chips.len + 1;
    var best_milli_c: ?i64 = null;

    var path_buf: [max_path_bytes]u8 = undefined;
    var content_buf: [128]u8 = undefined;

    while (std.c.readdir(dp)) |entry| {
        const entry_name = direntName(entry);
        if (entry_name.len == 0 or std.mem.eql(u8, entry_name, ".") or std.mem.eql(u8, entry_name, "..")) {
            continue;
        }

        const name_path = bufPrintZ(&path_buf, "{s}/{s}/name", .{ hwmon_dir, entry_name }) catch continue;
        const raw_name = readFilePrefixZ(name_path, &content_buf) orelse continue;
        const chip_name = std.mem.trim(u8, raw_name, " \t\r\n");
        const prio = hwmonPriority(chip_name);
        if (prio >= best_prio) continue;

        if (readFirstHwmonTemp(hwmon_dir, entry_name)) |milli_c| {
            best_prio = prio;
            best_milli_c = milli_c;
            if (best_prio == 0) break;
        }
    }

    return best_milli_c;
}

fn readFirstHwmonTemp(hwmon_dir: []const u8, entry_name: []const u8) ?i64 {
    var path_buf: [max_path_bytes]u8 = undefined;
    var i: usize = 1;
    while (i <= 16) : (i += 1) {
        const temp_path = bufPrintZ(&path_buf, "{s}/{s}/temp{d}_input", .{ hwmon_dir, entry_name, i }) catch return null;
        if (readMilliCFileZ(temp_path)) |milli_c| return milli_c;
    }
    return null;
}

fn scanThermalDir(thermal_dir: []const u8) ?i64 {
    var dir_z_buf: [max_path_bytes]u8 = undefined;
    const dir_z = toCStr(thermal_dir, &dir_z_buf) orelse return null;
    const dp = std.c.opendir(dir_z) orelse return null;
    defer _ = std.c.closedir(dp);

    var best_prio: usize = 2;
    var best_milli_c: ?i64 = null;

    var path_buf: [max_path_bytes]u8 = undefined;
    var content_buf: [128]u8 = undefined;

    while (std.c.readdir(dp)) |entry| {
        const entry_name = direntName(entry);
        if (!std.mem.startsWith(u8, entry_name, "thermal_zone")) continue;

        var prio: usize = 1;
        if (bufPrintZ(&path_buf, "{s}/{s}/type", .{ thermal_dir, entry_name })) |type_path| {
            if (readFilePrefixZ(type_path, &content_buf)) |raw_type| {
                const zone_type = std.mem.trim(u8, raw_type, " \t\r\n");
                if (std.mem.eql(u8, zone_type, "x86_pkg_temp")) {
                    prio = 0;
                }
            }
        } else |_| {}

        if (prio >= best_prio) continue;

        const temp_path = bufPrintZ(&path_buf, "{s}/{s}/temp", .{ thermal_dir, entry_name }) catch continue;
        if (readMilliCFileZ(temp_path)) |milli_c| {
            best_prio = prio;
            best_milli_c = milli_c;
            if (best_prio == 0) break;
        }
    }

    return best_milli_c;
}

fn readMilliCFileZ(path_z: [*:0]const u8) ?i64 {
    var buf: [64]u8 = undefined;
    const contents = readFilePrefixZ(path_z, &buf) orelse return null;
    const trimmed = std.mem.trim(u8, contents, " \t\r\n");
    if (trimmed.len == 0) return null;
    const value = std.fmt.parseInt(i64, trimmed, 10) catch return null;
    if (value < min_temp_milli_c or value > max_temp_milli_c) return null;
    return value;
}

fn bufPrintZ(buf: []u8, comptime fmt: []const u8, args: anytype) error{NoSpaceLeft}![:0]u8 {
    if (buf.len == 0) return error.NoSpaceLeft;
    const s = try std.fmt.bufPrint(buf[0 .. buf.len - 1], fmt, args);
    buf[s.len] = 0;
    return buf[0..s.len :0];
}

fn direntName(entry: *std.c.dirent) []const u8 {
    return std.mem.sliceTo(&entry.name, 0);
}

fn toCStr(path: []const u8, buf: *[max_path_bytes]u8) ?[*:0]const u8 {
    if (path.len >= buf.len) return null;
    @memcpy(buf[0..path.len], path);
    buf[path.len] = 0;
    return buf[0..path.len :0];
}

fn readFilePrefixZ(path_z: [*:0]const u8, buf: []u8) ?[]const u8 {
    const fd = std.c.open(path_z, .{ .ACCMODE = .RDONLY, .CLOEXEC = true });
    if (fd < 0) return null;
    defer _ = std.c.close(fd);

    var total: usize = 0;
    while (total < buf.len) {
        const n = std.c.read(fd, buf[total..].ptr, buf.len - total);
        if (n > 0) {
            total += @intCast(n);
            continue;
        }
        if (n == 0) break;
        if (std.c.errno(n) == .INTR) continue;
        return if (total > 0) buf[0..total] else null;
    }
    return buf[0..total];
}

fn copyToFixedZ(dst: *[128]u8, src: []const u8) void {
    @memset(dst, 0);
    const len = @min(src.len, dst.len - 1);
    @memcpy(dst[0..len], src[0..len]);
}

pub const TelemetryCollector = struct {
    prev_cpu: ?CpuTimes = null,

    pub fn poll(self: *TelemetryCollector, out: *abi.TermaTelemetry) i32 {
        out.* = .{
            .cpu_percent = 0.0,
            .mem_used_bytes = 0,
            .mem_total_bytes = 0,
            .temp_celsius = std.math.nan(f32),
            .uptime_seconds = 0,
        };

        var any_ok = false;

        var stat_buf: [4096]u8 = undefined;
        if (readFilePrefixZ("/proc/stat", &stat_buf)) |contents| {
            if (parseProcStat(contents)) |curr| {
                any_ok = true;
                if (self.prev_cpu) |prev| {
                    out.cpu_percent = computeCpuPercent(prev, curr);
                }
                self.prev_cpu = curr;
            } else |_| {}
        }

        var mem_buf: [8192]u8 = undefined;
        if (readFilePrefixZ("/proc/meminfo", &mem_buf)) |contents| {
            if (parseProcMeminfo(contents)) |mem| {
                any_ok = true;
                out.mem_used_bytes = mem.used;
                out.mem_total_bytes = mem.total;
            } else |_| {}
        }

        var uptime_buf: [256]u8 = undefined;
        if (readFilePrefixZ("/proc/uptime", &uptime_buf)) |contents| {
            if (parseProcUptime(contents)) |seconds| {
                any_ok = true;
                out.uptime_seconds = seconds;
            } else |_| {}
        }

        if (readBestTempMilliC("/sys/class/hwmon", "/sys/class/thermal")) |milli_c| {
            out.temp_celsius = @as(f32, @floatFromInt(milli_c)) / 1000.0;
        }

        return if (any_ok) 0 else -1;
    }
};

pub fn readStaticSysInfo(out: *abi.TermaStaticSysInfo) i32 {
    out.* = std.mem.zeroes(abi.TermaStaticSysInfo);

    var os_buf: [4096]u8 = undefined;
    var parsed_os: [127]u8 = undefined;
    const os_name = if (readFilePrefixZ("/etc/os-release", &os_buf)) |contents|
        parseOsRelease(contents, &parsed_os)
    else
        "";
    copyToFixedZ(&out.os_name, if (os_name.len > 0) os_name else "Linux");

    var uts: std.c.utsname = undefined;
    if (std.c.uname(&uts) == 0) {
        copyToFixedZ(&out.host_name, std.mem.sliceTo(&uts.nodename, 0));
        copyToFixedZ(&out.kernel, std.mem.sliceTo(&uts.release, 0));
    }

    const wm_name = detectWmName();
    copyToFixedZ(&out.wm_name, wm_name);

    const shell_name = detectShellName();
    copyToFixedZ(&out.shell_name, shell_name);

    return 0;
}

fn nonEmptyEnv(name: [*:0]const u8) ?[]const u8 {
    const ptr = std.c.getenv(name) orelse return null;
    const slice = std.mem.span(ptr);
    return if (slice.len > 0) slice else null;
}

fn detectWmName() []const u8 {
    if (nonEmptyEnv("XDG_CURRENT_DESKTOP")) |desktop| return desktop;
    if (nonEmptyEnv("HYPRLAND_INSTANCE_SIGNATURE") != null) return "Hyprland";
    return "unknown";
}

const c_tty = struct {
    extern "c" fn tcgetpgrp(fd: c_int) std.posix.pid_t;
};

fn detectShellName() []const u8 {
    if (nonEmptyEnv("SHELL")) |shell_path| {
        const base = std.fs.path.basename(shell_path);
        if (base.len > 0) return base;
    }
    return "sh";
}

pub fn normalizeShellName(raw: []const u8) []const u8 {
    var trimmed = std.mem.trim(u8, raw, " \t\r\n");
    if (trimmed.len > 1 and trimmed[0] == '-') {
        trimmed = trimmed[1..];
    }
    return trimmed;
}

pub fn isKnownShell(raw: []const u8) bool {
    const name = normalizeShellName(raw);
    if (name.len == 0) return false;
    const known = [_][]const u8{
        "sh",      "bash",  "rbash",  "zsh",   "fish",  "dash",
        "ash",     "ksh",   "mksh",   "tcsh",  "csh",   "nu",
        "nushell", "elvish", "xonsh", "ion",   "pwsh",  "osh",
        "ysh",     "oil",   "murex",  "hilbish", "busybox",
    };
    for (known) |candidate| {
        if (std.mem.eql(u8, name, candidate)) return true;
    }
    return false;
}

pub fn parseProcStatPpid(stat_contents: []const u8) ?std.posix.pid_t {
    // Format: "<pid> (<comm>) <state> <ppid> ..." — comm may contain spaces and ')'.
    const close_paren = std.mem.lastIndexOfScalar(u8, stat_contents, ')') orelse return null;
    if (close_paren + 1 >= stat_contents.len) return null;
    const after = std.mem.trimStart(u8, stat_contents[close_paren + 1 ..], " ");
    var it = std.mem.tokenizeScalar(u8, after, ' ');
    _ = it.next() orelse return null; // state char
    const ppid_tok = it.next() orelse return null;
    return std.fmt.parseInt(std.posix.pid_t, ppid_tok, 10) catch null;
}

fn readProcComm(pid: std.posix.pid_t, out_buf: []u8) ?[]const u8 {
    if (pid <= 0) return null;
    var path_buf: [64]u8 = undefined;
    const path = bufPrintZ(&path_buf, "/proc/{d}/comm", .{pid}) catch return null;
    const raw = readFilePrefixZ(path, out_buf) orelse return null;
    const name = normalizeShellName(raw);
    return if (name.len > 0) name else null;
}

fn readProcPpid(pid: std.posix.pid_t) ?std.posix.pid_t {
    if (pid <= 0) return null;
    var path_buf: [64]u8 = undefined;
    const path = bufPrintZ(&path_buf, "/proc/{d}/stat", .{pid}) catch return null;
    var stat_buf: [512]u8 = undefined;
    const contents = readFilePrefixZ(path, &stat_buf) orelse return null;
    return parseProcStatPpid(contents);
}

/// Detects the active interactive shell attached to the PTY by walking the parent
/// process chain from `tcgetpgrp(master_fd)` up to `child_pid`. Keeps reporting the
/// active shell even while a transient foreground command (e.g. `sleep`, `git`) runs.
pub fn detectLiveShell(
    master_fd: ?std.posix.fd_t,
    child_pid: ?std.posix.pid_t,
    out_buf: []u8,
) []const u8 {
    var start_pid: std.posix.pid_t = 0;
    if (master_fd) |fd| {
        if (fd >= 0) {
            const pgrp = c_tty.tcgetpgrp(fd);
            if (pgrp > 0) start_pid = pgrp;
        }
    }
    if (start_pid <= 0) {
        if (child_pid) |cpid| {
            if (cpid > 0) start_pid = cpid;
        }
    }

    var comm_buf: [128]u8 = undefined;
    if (start_pid > 0) {
        var pid: std.posix.pid_t = start_pid;
        var depth: usize = 0;
        while (pid > 1 and depth < 32) : (depth += 1) {
            if (readProcComm(pid, &comm_buf)) |comm| {
                if (isKnownShell(comm)) {
                    const n = @min(comm.len, out_buf.len);
                    @memcpy(out_buf[0..n], comm[0..n]);
                    return out_buf[0..n];
                }
            }
            if (child_pid) |cpid| {
                if (pid == cpid) break;
            }
            const next_ppid = readProcPpid(pid) orelse break;
            if (next_ppid == pid or next_ppid <= 1) break;
            pid = next_ppid;
        }
    }

    // Fallback: child process comm (e.g. custom shell or `-e` command), else `$SHELL`.
    if (child_pid) |cpid| {
        if (readProcComm(cpid, &comm_buf)) |comm| {
            const n = @min(comm.len, out_buf.len);
            @memcpy(out_buf[0..n], comm[0..n]);
            return out_buf[0..n];
        }
    }

    const fallback = detectShellName();
    const n = @min(fallback.len, out_buf.len);
    @memcpy(out_buf[0..n], fallback[0..n]);
    return out_buf[0..n];
}

test "parseProcStatPpid handles spaces and parentheses in comm" {
    const line = "4242 (my (weird) proc) S 1337 4242 1337 0 -1 4194304\n";
    try std.testing.expectEqual(@as(?std.posix.pid_t, 1337), parseProcStatPpid(line));
    try std.testing.expectEqual(@as(?std.posix.pid_t, null), parseProcStatPpid("bad line"));
}

test "isKnownShell recognizes common shells including login prefix and rejects non-shells" {
    try std.testing.expect(isKnownShell("fish"));
    try std.testing.expect(isKnownShell("bash"));
    try std.testing.expect(isKnownShell("-zsh"));
    try std.testing.expect(isKnownShell("nu"));
    try std.testing.expect(isKnownShell("sh"));
    try std.testing.expect(!isKnownShell("sleep"));
    try std.testing.expect(!isKnownShell("nvim"));
    try std.testing.expect(!isKnownShell("git"));
}

test "parseProcStat computes CPU delta percentage" {
    const t0 = try parseProcStat("cpu  100 0 100 800 0 0 0 0 0 0\n");
    const t1 = try parseProcStat("cpu  150 0 150 900 0 0 0 0 0 0\n");
    try std.testing.expectApproxEqAbs(@as(f32, 50.0), computeCpuPercent(t0, t1), 0.1);
}

test "parseProcStat handles iowait, ignores per-cpu lines, and clamps zero/regressed deltas" {
    const sample =
        \\cpu  100 10 90 700 100 0 0 0 50 5
        \\cpu0 50 5 45 350 50 0 0 0 25 2
        \\
    ;
    const t0 = try parseProcStat(sample);
    try std.testing.expectEqual(@as(u64, 1000), t0.total);
    try std.testing.expectEqual(@as(u64, 800), t0.idle);
    try std.testing.expectApproxEqAbs(@as(f32, 0.0), computeCpuPercent(t0, t0), 0.01);
    const regressed = CpuTimes{ .total = 900, .idle = 700 };
    try std.testing.expectApproxEqAbs(@as(f32, 0.0), computeCpuPercent(t0, regressed), 0.01);
    try std.testing.expectError(error.InvalidFormat, parseProcStat("cpu0 1 2 3 4\n"));
}

test "parseProcMeminfo computes used and total bytes from MemAvailable" {
    const sample = "MemTotal:       16384000 kB\nMemFree:         1000000 kB\nMemAvailable:   12288000 kB\n";
    const mem = try parseProcMeminfo(sample);
    try std.testing.expectEqual(@as(u64, 16384000 * 1024), mem.total);
    try std.testing.expectEqual(@as(u64, 4096000 * 1024), mem.used);
}

test "parseProcMeminfo falls back to MemFree + Buffers + Cached when MemAvailable missing" {
    const sample =
        \\MemTotal:       1000 kB
        \\MemFree:         200 kB
        \\Buffers:         100 kB
        \\Cached:          300 kB
        \\
    ;
    const mem = try parseProcMeminfo(sample);
    try std.testing.expectEqual(@as(u64, 1000 * 1024), mem.total);
    try std.testing.expectEqual(@as(u64, 400 * 1024), mem.used);
    try std.testing.expectError(error.InvalidFormat, parseProcMeminfo("MemFree: 100 kB\n"));
}

test "parseProcUptime extracts integer seconds" {
    try std.testing.expectEqual(@as(u64, 12345), try parseProcUptime("12345.67 89012.34\n"));
    try std.testing.expectEqual(@as(u64, 42), try parseProcUptime("42\n"));
    try std.testing.expectError(error.InvalidFormat, parseProcUptime(""));
}

test "parseOsRelease extracts PRETTY_NAME and handles missing temp cleanly" {
    var buf: [128]u8 = undefined;
    const name = parseOsRelease("NAME=Arch\nPRETTY_NAME=\"Arch Linux\"\n", &buf);
    try std.testing.expectEqualStrings("Arch Linux", name);
    try std.testing.expect(std.math.isNan(tempFromDir("/nonexistent/hwmon")));

    const fallback = parseOsRelease("NAME='Omarchy'\n", &buf);
    try std.testing.expectEqualStrings("Omarchy", fallback);
}

test "readBestTempMilliC prioritizes k10temp over other hwmon chips and falls back to thermal" {
    var tmp_dir_buf: [256]u8 = undefined;
    const base = try std.fmt.bufPrint(&tmp_dir_buf, "/tmp/terma-temp-test-{d}", .{std.c.getpid()});
    defer cleanupTestDir(base);

    try makeTestDir(base);
    const hwmon = try std.fmt.allocPrint(std.testing.allocator, "{s}/hwmon", .{base});
    defer std.testing.allocator.free(hwmon);
    const hwmon0 = try std.fmt.allocPrint(std.testing.allocator, "{s}/hwmon0", .{hwmon});
    defer std.testing.allocator.free(hwmon0);
    const hwmon1 = try std.fmt.allocPrint(std.testing.allocator, "{s}/hwmon1", .{hwmon});
    defer std.testing.allocator.free(hwmon1);
    const thermal = try std.fmt.allocPrint(std.testing.allocator, "{s}/thermal", .{base});
    defer std.testing.allocator.free(thermal);
    const tz0 = try std.fmt.allocPrint(std.testing.allocator, "{s}/thermal_zone0", .{thermal});
    defer std.testing.allocator.free(tz0);
    const tz1 = try std.fmt.allocPrint(std.testing.allocator, "{s}/thermal_zone1", .{thermal});
    defer std.testing.allocator.free(tz1);

    try makeTestDir(hwmon);
    try makeTestDir(hwmon0);
    try makeTestDir(hwmon1);
    try makeTestDir(thermal);
    try makeTestDir(tz0);
    try makeTestDir(tz1);

    try writeTestFile(hwmon0, "name", "amdgpu\n");
    try writeTestFile(hwmon0, "temp1_input", "65000\n");
    try writeTestFile(hwmon1, "name", "k10temp\n");
    try writeTestFile(hwmon1, "temp1_input", "51500\n");
    try writeTestFile(tz0, "type", "iwlwifi_1\n");
    try writeTestFile(tz0, "temp", "41000\n");
    try writeTestFile(tz1, "type", "x86_pkg_temp\n");
    try writeTestFile(tz1, "temp", "49000\n");

    try std.testing.expectEqual(@as(?i64, 51500), readBestTempMilliC(hwmon, thermal));
    try std.testing.expectApproxEqAbs(@as(f32, 51.5), tempFromDir(hwmon), 0.01);
    try std.testing.expectEqual(@as(?i64, 49000), readBestTempMilliC("/nonexistent/hwmon", thermal));
}

test "TelemetryCollector.poll and readStaticSysInfo populate live Linux structs" {
    var collector = TelemetryCollector{};
    var stats: abi.TermaTelemetry = undefined;
    try std.testing.expectEqual(@as(i32, 0), collector.poll(&stats));
    try std.testing.expect(stats.mem_total_bytes > 0);
    try std.testing.expect(stats.mem_used_bytes <= stats.mem_total_bytes);
    try std.testing.expect(stats.cpu_percent >= 0.0 and stats.cpu_percent <= 100.0);

    var info: abi.TermaStaticSysInfo = undefined;
    try std.testing.expectEqual(@as(i32, 0), readStaticSysInfo(&info));
    try std.testing.expect(std.mem.sliceTo(&info.os_name, 0).len > 0);
    try std.testing.expect(std.mem.sliceTo(&info.kernel, 0).len > 0);
    try std.testing.expect(std.mem.sliceTo(&info.shell_name, 0).len > 0);
}

const test_c = struct {
    extern "c" fn mkdir(path: [*:0]const u8, mode: c_uint) c_int;
    extern "c" fn rmdir(path: [*:0]const u8) c_int;
    extern "c" fn unlink(path: [*:0]const u8) c_int;
};

fn makeTestDir(path: []const u8) !void {
    const z = try std.testing.allocator.dupeSentinel(u8, path, 0);
    defer std.testing.allocator.free(z);
    const rc = test_c.mkdir(z, 0o755);
    if (rc < 0 and std.c.errno(rc) != .EXIST) return error.MkdirFailed;
}

fn writeTestFile(dir: []const u8, name: []const u8, contents: []const u8) !void {
    const full = try std.fmt.allocPrintSentinel(std.testing.allocator, "{s}/{s}", .{ dir, name }, 0);
    defer std.testing.allocator.free(full);
    const fd = std.c.open(full, .{ .ACCMODE = .WRONLY, .CREAT = true, .TRUNC = true }, @as(c_uint, 0o644));
    if (fd < 0) return error.OpenFailed;
    defer _ = std.c.close(fd);
    var written: usize = 0;
    while (written < contents.len) {
        const n = std.c.write(fd, contents[written..].ptr, contents.len - written);
        if (n <= 0) return error.WriteFailed;
        written += @intCast(n);
    }
}

fn cleanupTestDir(base: []const u8) void {
    const files = [_][]const u8{
        "hwmon/hwmon0/name",
        "hwmon/hwmon0/temp1_input",
        "hwmon/hwmon1/name",
        "hwmon/hwmon1/temp1_input",
        "thermal/thermal_zone0/type",
        "thermal/thermal_zone0/temp",
        "thermal/thermal_zone1/type",
        "thermal/thermal_zone1/temp",
    };
    const dirs = [_][]const u8{
        "hwmon/hwmon0",
        "hwmon/hwmon1",
        "hwmon",
        "thermal/thermal_zone0",
        "thermal/thermal_zone1",
        "thermal",
    };
    for (files) |rel| {
        const full = std.fmt.allocPrintSentinel(std.testing.allocator, "{s}/{s}", .{ base, rel }, 0) catch continue;
        defer std.testing.allocator.free(full);
        _ = test_c.unlink(full);
    }
    for (dirs) |rel| {
        const full = std.fmt.allocPrintSentinel(std.testing.allocator, "{s}/{s}", .{ base, rel }, 0) catch continue;
        defer std.testing.allocator.free(full);
        _ = test_c.rmdir(full);
    }
    const base_z = std.fmt.allocPrintSentinel(std.testing.allocator, "{s}", .{base}, 0) catch return;
    defer std.testing.allocator.free(base_z);
    _ = test_c.rmdir(base_z);
}
