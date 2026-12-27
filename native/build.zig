const std = @import("std");

const system_libs = [_][]const u8{
    "sdl3",
    "gl",
    "freetype2",
    "harfbuzz",
    "fontconfig",
    "libpng",
    "libjpeg",
    "libwebp",
};

fn configureNativeModule(b: *std.Build, module: *std.Build.Module) void {
    module.addIncludePath(b.path("include"));
    module.link_libc = true;
    module.linkSystemLibrary("util", .{ .use_pkg_config = .no });
    for (system_libs) |lib_name| {
        module.linkSystemLibrary(lib_name, .{ .use_pkg_config = .yes });
    }
}

pub fn build(b: *std.Build) void {
    const target = b.standardTargetOptions(.{});
    const optimize = b.standardOptimizeOption(.{});

    const lib_mod = b.createModule(.{
        .root_source_file = b.path("src/api.zig"),
        .target = target,
        .optimize = optimize,
    });
    configureNativeModule(b, lib_mod);

    const lib = b.addLibrary(.{
        .name = "terma_native",
        .linkage = .static,
        .root_module = lib_mod,
    });
    b.installArtifact(lib);

    const test_mod = b.createModule(.{
        .root_source_file = b.path("src/api.zig"),
        .target = target,
        .optimize = optimize,
    });
    configureNativeModule(b, test_mod);

    const lib_tests = b.addTest(.{
        .root_module = test_mod,
    });
    const run_lib_tests = b.addRunArtifact(lib_tests);

    const abi_test_mod = b.createModule(.{
        .root_source_file = b.path("src/abi.zig"),
        .target = target,
        .optimize = optimize,
    });
    const abi_tests = b.addTest(.{
        .root_module = abi_test_mod,
    });
    const run_abi_tests = b.addRunArtifact(abi_tests);

    const pty_test_mod = b.createModule(.{
        .root_source_file = b.path("src/pty.zig"),
        .target = target,
        .optimize = optimize,
    });
    configureNativeModule(b, pty_test_mod);
    const pty_tests = b.addTest(.{
        .root_module = pty_test_mod,
    });
    const run_pty_tests = b.addRunArtifact(pty_tests);

    const test_step = b.step("test", "Run Zig native unit tests");
    test_step.dependOn(&run_lib_tests.step);
    test_step.dependOn(&run_abi_tests.step);
    test_step.dependOn(&run_pty_tests.step);
}
