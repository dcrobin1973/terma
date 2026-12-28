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

fn addImageShim(b: *std.Build, module: *std.Build.Module) void {
    module.addCSourceFile(.{
        .file = b.path("src/image_shim.c"),
        .flags = &.{ "-std=c11", "-O2", "-Wall", "-Wextra" },
    });
}

fn addFontShim(b: *std.Build, module: *std.Build.Module) void {
    module.addCSourceFile(.{
        .file = b.path("src/font_shim.c"),
        .flags = &.{ "-std=c11", "-O2", "-Wall", "-Wextra" },
    });
}

fn addSdlGlShim(b: *std.Build, module: *std.Build.Module) void {
    module.addCSourceFile(.{
        .file = b.path("src/sdl_gl_shim.c"),
        .flags = &.{ "-std=c11", "-O2", "-Wall", "-Wextra" },
    });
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
    addImageShim(b, lib_mod);
    addFontShim(b, lib_mod);
    addSdlGlShim(b, lib_mod);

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
    addImageShim(b, test_mod);
    addFontShim(b, test_mod);
    addSdlGlShim(b, test_mod);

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

    const telemetry_test_mod = b.createModule(.{
        .root_source_file = b.path("src/telemetry.zig"),
        .target = target,
        .optimize = optimize,
    });
    configureNativeModule(b, telemetry_test_mod);
    const telemetry_tests = b.addTest(.{
        .root_module = telemetry_test_mod,
    });
    const run_telemetry_tests = b.addRunArtifact(telemetry_tests);

    const image_test_mod = b.createModule(.{
        .root_source_file = b.path("src/image.zig"),
        .target = target,
        .optimize = optimize,
    });
    configureNativeModule(b, image_test_mod);
    addImageShim(b, image_test_mod);
    const image_tests = b.addTest(.{
        .root_module = image_test_mod,
    });
    const run_image_tests = b.addRunArtifact(image_tests);

    const font_test_mod = b.createModule(.{
        .root_source_file = b.path("src/font.zig"),
        .target = target,
        .optimize = optimize,
    });
    configureNativeModule(b, font_test_mod);
    addFontShim(b, font_test_mod);
    const font_tests = b.addTest(.{
        .root_module = font_test_mod,
    });
    const run_font_tests = b.addRunArtifact(font_tests);

    const renderer_test_mod = b.createModule(.{
        .root_source_file = b.path("src/renderer.zig"),
        .target = target,
        .optimize = optimize,
    });
    configureNativeModule(b, renderer_test_mod);
    addImageShim(b, renderer_test_mod);
    addFontShim(b, renderer_test_mod);
    addSdlGlShim(b, renderer_test_mod);
    const renderer_tests = b.addTest(.{
        .root_module = renderer_test_mod,
    });
    const run_renderer_tests = b.addRunArtifact(renderer_tests);

    const window_test_mod = b.createModule(.{
        .root_source_file = b.path("src/window.zig"),
        .target = target,
        .optimize = optimize,
    });
    configureNativeModule(b, window_test_mod);
    addSdlGlShim(b, window_test_mod);
    const window_tests = b.addTest(.{
        .root_module = window_test_mod,
    });
    const run_window_tests = b.addRunArtifact(window_tests);

    const test_step = b.step("test", "Run Zig native unit tests");
    test_step.dependOn(&run_lib_tests.step);
    test_step.dependOn(&run_abi_tests.step);
    test_step.dependOn(&run_pty_tests.step);
    test_step.dependOn(&run_telemetry_tests.step);
    test_step.dependOn(&run_image_tests.step);
    test_step.dependOn(&run_font_tests.step);
    test_step.dependOn(&run_renderer_tests.step);
    test_step.dependOn(&run_window_tests.step);
}
