# Terma — Design Document

**Date:** 2026-12-27  
**Status:** Approved  
**Target:** Standalone desktop terminal emulator (`terma`)

---

## 1. Intent & Why

**Terma** is a standalone desktop terminal emulator built primarily in **Scala 3 (Scala Native)** paired with a thin **Zig** native engine. It takes inspiration from the clean, fast, zero-bloat feel of **Kitty** and **Ghostty** without trying to clone every feature of either.

What makes Terma distinct is its **baked-in live fastfetch deck** (**Layout B**): a compact, always-visible system dashboard pinned to the top of the window—showing live-updating **CPU, RAM, temperature, and uptime** alongside static host metadata and a **customizable image or ASCII logo**—paired with a **full-width transparent scrolling shell** underneath. When a fullscreen TUI (`nvim`, `btop`, `lazygit`, etc.) enters the alternate screen, the deck automatically hides and gives the TUI 100% of the window, then reappears cleanly on exit.

---

## 2. Goals, Non-Goals & Anti-Goals

### Goals (v1)
* **Daily-driver Linux/Wayland terminal:** Comfortable for everyday shell work, coding, `git`, `nvim`, `btop`, and `lazygit` on Arch/Omarchy + Hyprland.
* **Signature Layout B UX:**
  * Compact top pinned fastfetch deck with 1 Hz live stats (CPU, RAM, temp, uptime) + static system info (OS, WM/compositor, shell, kernel/host) + theme palette swatches.
  * Customizable deck logo supporting both **raster images (PNG/JPEG/WebP)** and **custom ASCII/Nerd Font art** (with a built-in default Terma ASCII logo).
  * Full-width transparent scrolling shell pane underneath (letting Wayland/Hyprland compositor blur shine through).
  * **Automatic TUI hide/restore:** hides the deck when an app enters alternate screen and restores it on exit, recalculating PTY rows cleanly each time.
  * Manual toggle keybind (`Ctrl+Shift+D`) to hide/show the deck at any time.
* **Modern terminal baseline:** 24-bit truecolor, Nerd Fonts + font ligatures (HarfBuzz/FreeType/Fontconfig), scrollback history with horizontal **soft-wrap line reflow** (built for Hyprland tiling), mouse text selection, Wayland clipboard copy/paste, zero-config startup with optional `~/.config/terma/config.toml` and live config reload (`Ctrl+Shift+R`).
* **Single fast-starting native binary:** Compiled with **Scala Native** + static **Zig** library (`libterma_native.a`), no JVM runtime dependency.

### Non-Goals (Deferred to v2+)
* Built-in tabs and split panes (Hyprland already tiles windows).
* In-shell Kitty graphics protocol / Sixel image rendering inside scrolling shell output (custom image logos in the top deck *are* in v1).
* Multi-codepoint ZWJ grapheme clusters and color bitmap/COLR emoji (v1 uses single codepoint per cell + Nerd Font icons and cleanly consumes variation selectors/combining marks without breaking column alignment).
* macOS and Windows support (architecture keeps OS details isolated in Zig so portability is possible later, but v1 targets Linux/Wayland only).
* Multiplexer/daemon client-server mode, SSH remoting, or plugin scripting runtime.

### Anti-Goals (Failure Conditions)
* **Sluggish typing or frame tearing:** Visible input lag, GC pauses during `cat` of large files, or torn frames in `nvim`/`btop`.
* **CPU burn while idle:** Spinning at 60 FPS when nothing is changing on screen (idle CPU must be ~0% aside from the lightweight 1 Hz deck update).
* **Broken TUI transitions:** Flickering, clipped rows, or lost scrollback when entering/leaving `nvim` or `btop`.
* **Fighting C bindings in Scala:** Leaking raw OpenGL/HarfBuzz/ioctl complexity into Scala code instead of keeping it isolated in Zig.

---

## 3. Environment & Constraints

Verified on the target machine:
* **OS / Display:** Linux (Arch/Omarchy), Wayland (`wayland-1`), Hyprland compositor.
* **Scala toolchain:** `scala-cli 1.20.0`, `scalac 3.10.1`, `clang` / `llvm-config` (Scala Native builds directly via `scala-cli`; no `sbt`/`mill` required).
* **Native toolchain:** `zig 0.17.1`.
* **Pre-installed system libraries (via `pkg-config`):** `sdl3`, `gl`, `egl`, `wayland-client`, `freetype2`, `harfbuzz`, `fontconfig`, `xkbcommon`, `libpng`, `libjpeg`, `libwebp`.

---

## 4. Approaches Considered

| Approach | Split | Trade-offs | Verdict |
|---|---|---|---|
| **1. Scala Native Core + Zig Native Engine** | ~70% Scala 3 / ~30% Zig (`libterma_native.a`) | Scala 3 owns VT parser, grid, scrollback, deck & config (clean ADTs, pure headless tests); Zig isolates PTY, SDL3/OpenGL, HarfBuzz/FreeType, image decoding & `/proc` sensors behind a flat C ABI. Requires deliberate VT500/xterm parser care. | **Selected** |
| **2. Zig Hot Path (`libvterm`/`libghostty-vt` + GPU) + Scala Shell/Deck** | ~40% Scala 3 / ~60% Zig+C | Faster path to full TUI compatibility, zero grid crossing over C ABI, but outsources the core terminal emulator to an external C library rather than building it in Scala. | Rejected |
| **3. Maximum Scala Native + Tiny Zig/C Shims** | ~90% Scala 3 / ~10% Zig/C | Single-language feel, but manually binding OpenGL shaders, HarfBuzz structs, and Fontconfig via Scala Native `@extern` is tedious and brittle. | Rejected |

**Safeguards adopted for Approach 1:**
1. Exact Paul Williams VT500 state machine + explicit modern `xterm-256color` TUI contract + headless golden-trace tests from real `nvim`/`btop`/`lazygit` sessions.
2. Zero-allocation flat primitive cell grid + O(1) scrollback ring buffer + single raw-pointer frame handoff across the C ABI.
3. Event-driven main loop (near-0% idle CPU) + instanced OpenGL rendering from a cached glyph atlas.
4. One small shared C header (`native/include/terma_native.h`) and cached `zig build` so Scala-only edits relink quickly.

---

## 5. Architecture & Module Design

### 5.1 Repository Layout
```text
terma/
├── native/                     # Zig 0.17 static library (libterma_native.a)
│   ├── build.zig
│   ├── include/terma_native.h  # Single source of truth for the C ABI
│   └── src/
│       ├── pty.zig             # POSIX openpty/forkpty, termios, TIOCSWINSZ, poll/rw
│       ├── window.zig          # SDL3 Wayland transparent window, GL context, input, clipboard
│       ├── font.zig            # Fontconfig discovery, FreeType + HarfBuzz glyph atlas
│       ├── renderer.zig        # OpenGL 3.3 instanced quads (bg, glyphs, cursor, deck logo)
│       ├── image.zig           # PNG/JPEG/WebP decoder via libpng/libjpeg/libwebp
│       ├── telemetry.zig       # Linux /proc & /sys live stats + static host info
│       └── api.zig             # Exported C ABI entry points
├── scala/                      # Scala 3 (Scala Native via scala-cli)
│   ├── project.scala           # Scala Native directives, link flags, libterma_native.a
│   └── src/terma/
│       ├── Main.scala          # Event-driven main loop & lifecycle
│       ├── ffi/NativeApi.scala # @extern bindings matching terma_native.h
│       ├── vt/                 # Paul Williams VT500 parser, UTF-8 decoder, actions
│       ├── grid/               # Flat primitive CellBuffer, RingScrollback, Screen, Selection
│       ├── deck/               # DeckController, stats formatting, auto-hide state machine
│       ├── input/              # SDL key/mouse -> xterm escape encoder + shortcut router
│       └── config/             # TOML config loader, defaults, built-in color palettes
├── test/                       # Headless Scala Native / JVM-compatible unit & golden tests
└── Makefile (or build.sh)      # Orchestrates `zig build` + `scala-cli package`
```

### 5.2 The Scala ↔ Zig C ABI Boundary (`terma_native.h`)
Keep the FFI surface intentionally tiny (~12 functions, 4 flat structs) with **zero per-character FFI calls**:

* **Flat `TermaCell` struct (16 bytes, packed/aligned — single codepoint per cell in v1):**
  * `uint32_t codepoint` (single Unicode scalar; `0` for empty or wide-char continuation cell; variation selectors and combining marks are consumed by the parser without breaking cell alignment)
  * `uint32_t fg_rgba` (`0xRRGGBBAA`, resolved from semantic grid colors by Scala against the active theme)
  * `uint32_t bg_rgba` (`0xRRGGBBAA`, alpha = `0` means inherit pane background opacity)
  * `uint32_t flags` (bold, italic, underline, strikethrough, inverse, wide-lead, wide-tail, selected, dim)
* **Flat `TermaDeckFrame` struct:**
  * `uint8_t visible` (`0` when auto-hidden for TUIs or manually toggled off)
  * `int32_t height_px` (pixel height reserved at top of window when visible; `0` when hidden)
  * `uint32_t bg_rgba` (deck background color + alpha, slightly more opaque than shell)
  * `uint32_t border_rgba` (hairline divider color between deck and shell)
  * `const TermaCell* cells` + `int32_t rows`, `int32_t cols` (deck text rendered with the same fast instanced glyph pipeline!)
  * `uint32_t logo_texture_id` (`0` if ASCII mode; non-zero handle if custom image logo is loaded) + destination rect (`x, y, w, h`)
* **Flat `TermaTelemetry` struct (polled at 1 Hz):**
  * `float cpu_percent` (`0.0–100.0`)
  * `uint64_t mem_used_bytes`, `uint64_t mem_total_bytes`
  * `float temp_celsius` (`NaN` or negative sentinel if unavailable)
  * `uint64_t uptime_seconds`
* **Key C ABI functions:**
  * Lifecycle: `terma_init(config)`, `terma_shutdown()`
  * PTY: `terma_pty_spawn(shell, cols, rows)`, `terma_pty_read(buf, cap)`, `terma_pty_write(buf, len)`, `terma_pty_resize(cols, rows, px_w, px_h)`, `terma_pty_is_alive()`
  * Event wait (idle-friendly): `terma_wait_events(timeout_ms, out_events, cap)` — waits on both SDL events and PTY `fd` readability (using `poll`/`SDL_WaitEventTimeout` integration via a wakeup thread/pipe or `SDL_PushEvent`) so idle CPU is ~0%.
  * Rendering: `terma_render_frame(shell_cells, rows, cols, shell_bg_rgba, cursor_state, deck_frame)`
  * Assets/Clipboard/Telemetry: `terma_load_logo_image(path)` / `terma_unload_logo_image(tex_id)`, `terma_reload_font(family, size, ligatures)` (safe atlas teardown & rebuild), `terma_poll_telemetry(out_stats)`, `terma_get_static_sysinfo(out_info)`, `terma_clipboard_get/set`, `terma_set_window_title(title)`, `terma_get_cell_metrics(out_w, out_h, out_win_w, out_win_h)`.

---

## 6. Component Details

### 6.1 Terminal Core (Scala Native)
* **VT Engine Abstraction (`VtEngine` trait):** Receives `Array[Byte]` slices from the PTY and mutates `TerminalState`. Keeps the parser swappable and completely decoupled from SDL/Zig.
* **Paul Williams VT500 State Machine:** Deterministic table covering Ground, Escape, EscapeIntermediate, CSI Entry/Param/Intermediate/Ignore, OSC String, DCS Entry/Param/Intermediate/Passthrough/Ignore, and SOS/PM/APC Ignore. Handles arbitrary UTF-8 and escape splits across PTY `read()` boundaries cleanly.
* **v1 `TERM=xterm-256color` Feature Contract:**
  * Cursor movement (`CUU/CUD/CUF/CUB/CUP/HVP/CNL/CPL/CHA/VPA`), save/restore (`DECSC`/`DECRC`, `CSI s/u`), cursor shape & visibility (`DECSCUSR`, `?25h/l`).
  * Erase & edit (`ED`, `EL`, `ECH`, `IL`, `DL`, `ICH`, `DCH`, `SU`, `SD`), tab stops (`HT`, `HTS`, `TBC`), autowrap (`?7h/l`) with deferred wrap ("pending wrap" flag—critical for `nvim` and prompt rendering).
  * Scroll regions (`DECSTBM` `CSI top;bottom r`) and origin mode (`?6h/l`).
  * SGR attributes: reset, bold, dim, italic, underline, inverse, hidden, strikethrough, ANSI 16, 256-color (`38;5;n` / `48;5;n`), 24-bit truecolor (`38;2;r;g;b` / `48;2;r;g;b`), colon and semicolon forms.
  * Alternate screen buffer (`?1049h/l`, `?1047h/l`, `?47h/l`) with separate primary and alternate grids.
  * Mouse reporting (`?1000`, `?1002`, `?1003`, `?1006` SGR extended coordinates).
  * Bracketed paste (`?2004h/l`), focus reporting (`?1004h/l`), application cursor/keypad modes (`?1h/l`, `DECPAM`/`DECPNM`).
  * Synchronized output (`?2026h/l`) with a 100 ms safety timeout so a misbehaving app cannot freeze rendering.
  * OSC: `0`/`2` (window title), `52` (clipboard write; read disabled by default for security), `8` (hyperlink metadata—optional/safe-ignore cleanly if not interactive yet).
* **Memory, Semantic Colors, Scrollback & Reflow:**
  * **Semantic cell storage in Scala:** Internal grid cells store semantic fg/bg color tags (default / ANSI 0–15 / 256-color / 24-bit RGB) rather than pre-baked RGBA. When populating the contiguous `TermaCell` render buffer handed to Zig, Scala resolves semantic colors against the active theme—so live theme reloads (`Ctrl+Shift+R`) immediately recolor all existing primary screen and scrollback cells.
  * **Single-codepoint v1 text model:** Each cell holds one Unicode scalar (supporting ASCII, Latin/Unicode, wide CJK chars, box-drawing, and Nerd Font icons). Variation selectors (`U+FE0E`, `U+FE0F`) and zero-width combining marks are cleanly consumed without advancing the cursor or corrupting alignment; full multi-codepoint ZWJ grapheme clusters and color emoji are deferred to v2.
  * **Scrollback ring buffer with soft-wrap reflow:** Primary screen uses a pre-allocated row ring buffer (default `10,000` lines, configurable) with a per-row `wrapped` flag distinguishing soft-wrapped rows from hard newlines. Normal vertical scrolling advances the ring head in `O(1)` with zero allocation. On **horizontal resize** (frequent under Hyprland tiling), logical lines across the primary screen and scrollback reflow cleanly to the new column width, remapping the cursor position, scrollback viewport offset, and active selection coordinates accurately. (Alternate-screen buffers do not reflow—TUIs redraw on `SIGWINCH`.)
  * Dirty-row tracking avoids unnecessary work when nothing changed.
  * Scrollback viewport offset lets the user scroll back with mouse wheel or `Shift+PageUp/PageDown`; new output optionally snaps back to bottom on keypress.
  * Selection (click-drag word/line/char selection) highlights cells directly via the `selected` flag bit and copies cleanly via Wayland clipboard.

### 6.2 Live Fastfetch Deck & Layout B
* **Visual Structure:**
  ```text
  ┌─────────────────────────────────────────────────────────────────────┐
  │  [Custom PNG     │  OS     Arch Linux (Omarchy)   CPU   14% · 48°C  │
  │   or ASCII Logo] │  WM     Hyprland (Wayland)     MEM   6.4 / 32 GiB│
  │                  │  Shell  zsh 5.9                Up    3h 42m      │
  │                  │  ● ● ● ● ● ● ● ●               Host  omarchy     │
  ├──────────────────┴──────────────────────────────────────────────────┤ ← hairline divider
  │  ... [transparent scrolling shell, 100% window width] ...           │
  │  dcxr@omarchy ~/Projects/terma $ _                                  │
  └─────────────────────────────────────────────────────────────────────┘
  ```
* **Deck Sizing & Responsiveness:**
  * Fixed compact row height (default ~5–6 cell rows + padding, configurable) so the shell below gets the vast majority of the vertical space and 100% of the width.
  * If the window becomes very narrow (e.g., tightly tiled in Hyprland), the deck gracefully drops from 2 stat columns to 1 column (or hides the logo below a minimum width threshold) instead of overflowing or clipping.
* **Custom Logo Modes:**
  * `logo_mode = "ascii"` (default): renders either the built-in Terma ASCII logo or a user-provided `.txt`/inline ASCII art block in the deck's left slot with configurable accent color.
  * `logo_mode = "image"`: loads a user-configured PNG/JPEG/WebP path via Zig (`image.zig`) into an OpenGL texture at startup (and safely replaces/unloads the previous GL texture on `Ctrl+Shift+R` live config reload), rendering it aspect-ratio-preserved inside the left slot of the deck. If the image fails to load, falls back cleanly to the built-in ASCII logo and logs a warning to stderr.
* **Live 1 Hz Telemetry (`telemetry.zig`):**
  * **Static (read once at startup):** OS pretty name (`/etc/os-release`), hostname (`/etc/hostname` or `gethostname`), kernel (`uname`), WM/desktop (`$XDG_CURRENT_DESKTOP` / `$HYPRLAND_INSTANCE_SIGNATURE`), shell (`$SHELL`).
  * **Live (polled every 1000 ms):**
    * **CPU %:** delta of busy vs. total jiffies from `/proc/stat`.
    * **RAM:** `MemTotal` and `MemAvailable` from `/proc/meminfo`.
    * **Temp °C:** reads `/sys/class/hwmon/hwmon*/temp*_input` prioritizing CPU package sensors (`k10temp`, `coretemp`, `zenpower`, `x86_pkg_temp`), falling back to `/sys/class/thermal/thermal_zone*/temp`; displays `N/A` gracefully if no sensor is exposed.
    * **Uptime:** `/proc/uptime` formatted as `Xd Xh Xm` or `Xh Xm Xs`.
* **TUI Auto-Hide & Manual Toggle State Machine:**
  * Two independent boolean states in `DeckController`: `altScreenActive` (driven by VT parser) and `manualHidden` (toggled by `Ctrl+Shift+D`).
  * Effective visibility: `deckVisible = (!altScreenActive || !config.deck.autoHideTui) && !manualHidden`.
  * Whenever `deckVisible` flips (or window dimensions change):
    1. Recompute `shellRows = (windowHeightPx - (if deckVisible then deckHeightPx else 0) - padding) / cellHeightPx`.
    2. Resize the active grid cleanly and call `terma_pty_resize(cols, shellRows, pxW, shellPxH)` immediately so the child process receives `SIGWINCH` and redraws to the exact available area.
    3. Trigger an immediate redraw.
  * *Edge case handled:* Switching from primary screen (with deck) to alt-screen (deck hidden) only expands the alternate buffer; the primary buffer's scrollback and cursor history remain intact and are cleanly re-fitted when returning to primary screen.

### 6.3 Native Windowing, Fonts & GPU Renderer (Zig 0.17)
* **Window & Transparency:** SDL3 with Wayland backend preferred (`SDL_HINT_VIDEO_DRIVER=wayland`), requesting an alpha-capable OpenGL 3.3 Core framebuffer (`SDL_WINDOW_TRANSPARENT`). Background clears with `glClearColor(0, 0, 0, 0)` and each region draws its own alpha quad (shell default ~0.70 alpha, deck default ~0.85 alpha), allowing Hyprland blur rules to work seamlessly.
* **Fonts & Ligatures:**
  * Fontconfig resolves the configured monospace font + fallback chain (for Nerd Font icons, box-drawing chars, and wide glyphs).
  * Per-row (or per-run) shaping through **HarfBuzz** when ligatures are enabled, rasterized on demand via **FreeType** into a dynamically growing single-channel (grayscale) OpenGL texture atlas (no dual RGBA color-emoji atlas needed in v1).
  * Safe runtime font/atlas rebuild (`terma_reload_font`) for live config reload (`Ctrl+Shift+R`) and font zoom (`Ctrl++`/`Ctrl+-`), recomputing cell metrics and triggering PTY resize cleanly.
  * Box-drawing and block-element characters (`U+2500–U+259F`, heavily used by `btop`, `lazygit`, and ASCII logos) rasterized cleanly at exact cell metrics so borders join with zero gaps.
* **Instanced OpenGL Pipeline (2–3 draw calls per frame):**
  1. Background quads (deck backdrop, shell backdrop, cell backgrounds, selection highlights, hairline divider, cursor block/bar/underline).
  2. Foreground glyphs (instanced textured quads sampling the glyph atlas, tinted by `fg_rgba`).
  3. Optional single textured quad for the custom deck PNG/JPEG/WebP logo.
* **Event Loop & Responsiveness:**
  * Main loop uses a lightweight PTY watcher thread (or `poll` on PTY fd + SDL event wakeup via `SDL_PushEvent`) so `terma_wait_events` sleeps with ~0% CPU until input arrives, PTY bytes arrive, or the 1 Hz deck timer fires.
  * PTY reads are drained in bounded batches (up to 64 KB or 4 ms per frame) so `cat huge.log` stays smooth while keypresses are processed immediately on the next frame.

### 6.4 Configuration & Live Reload (`~/.config/terma/config.toml`)
Works with zero config file out of the box. Pressing **`Ctrl+Shift+R`** reloads `~/.config/terma/config.toml` live without restarting Terma—applying updated theme/palette (recoloring existing screen and scrollback via semantic color indices), shell & deck opacity, font family/size/ligatures (rebuilding the glyph atlas and resizing the PTY), deck enabled/auto-hide/refresh/logo/fields, and keybinds cleanly. *(Startup-only fields like `terminal.shell` and `terminal.scrollback` apply on next launch; invalid config files log an error to stderr and keep the current working config.)*

Optional TOML config covers:
```toml
[font]
family = "JetBrainsMono Nerd Font"
size = 12.0
ligatures = true

[window]
opacity = 0.72
padding_x = 12
padding_y = 8

[theme]
preset = "tokyo-night" # built-in presets + custom palette overrides

[terminal]
shell = ""             # empty = $SHELL (fallback /bin/sh)
scrollback = 10000

[deck]
enabled = true
auto_hide_tui = true
refresh_ms = 1000
opacity = 0.86
logo_mode = "ascii"    # "ascii" | "image" | "none"
logo_path = ""         # path to PNG/JPEG/WebP or ASCII text file
fields = ["os", "wm", "shell", "host", "cpu", "mem", "temp", "uptime"]

[keybinds]
reload_config = "Ctrl+Shift+R"
toggle_deck = "Ctrl+Shift+D"
copy = "Ctrl+Shift+C"
paste = "Ctrl+Shift+V"
font_increase = "Ctrl+Equal"
font_decrease = "Ctrl+Minus"
```

---

## 7. Verification & Testing Strategy

1. **Pure Scala Headless Unit Tests:**
   * VT500 state transitions, partial/chunked escape sequences, UTF-8 multi-byte boundaries, wide characters.
   * Grid operations: `DECSTBM` scroll regions, deferred wrap, semantic SGR color/style parsing & theme re-resolution, ring-buffer scrollback overflow, and **horizontal soft-wrap reflow** (preserving cursor, scroll viewport, and selection across shrink/grow).
   * Deck controller: TUI auto-hide transitions (`?1049h/l`), manual override precedence, row count math on hide/show/resize.
   * Config parser defaults, overrides, live reload validation, and graceful fallback on invalid paths/values.
2. **Golden TUI Trace Tests:**
   * Capture real PTY output logs from `nvim`, `btop`, `lazygit`, and `vttest`, replay them through the Scala VT engine headlessly, and assert expected screen contents and alt-screen transitions.
3. **Zig Native Unit Tests (`zig build test`):**
   * `/proc/stat`, `/proc/meminfo`, `/proc/uptime`, and `hwmon` temperature parsers using fixture files (no live hardware dependency).
   * Image loader decoding valid PNG/JPEG/WebP and handling corrupted/missing files safely.
   * PTY spawn + echo roundtrip + `TIOCSWINSZ` resize verification.
4. **End-to-End Desktop Verification (Wayland / Hyprland):**
   * Launch `terma`, confirm transparency over Hyprland wallpaper/blur, crisp Nerd Font glyphs & ligatures.
   * Verify 1 Hz live CPU/RAM/temp/uptime ticking in the top deck with both ASCII and custom PNG logos.
   * Open `nvim` and `btop` → confirm deck auto-hides cleanly, TUI uses 100% of window height without clipping, and deck restores cleanly on exit with primary scrollback intact.
   * Stress test scrolling (`seq 1 200000`) and confirm responsive typing and low idle CPU (`<1%` when idle).

---

## 8. High-Level Milestones

1. **M1 — Toolchain & Vertical Slice:** `zig build` → `libterma_native.a` linked cleanly into `scala-cli` Scala Native binary; transparent SDL3/OpenGL window opens, spawns `$SHELL` in a PTY, renders monospace text, and accepts basic keyboard input.
2. **M2 — Full VT500 Core & Daily-Driver Terminal:** Complete VT500 state machine, `xterm-256color` TUI contract, semantic cell grid + scrollback ring buffer with horizontal soft-wrap reflow, HarfBuzz/FreeType/Fontconfig glyph atlas + ligatures, mouse selection, clipboard, and headless golden tests passing on `nvim`/`btop`/`lazygit`.
3. **M3 — Live Fastfetch Deck & TUI Auto-Hide:** `/proc` & `/sys` telemetry reader, Layout B top deck rendering, custom PNG/JPEG/WebP + ASCII logo support, `?1049h/l` auto-hide + clean PTY resize, and `Ctrl+Shift+D` manual toggle.
4. **M4 — Config, Live Reload, Themes & Polish:** `~/.config/terma/config.toml`, `Ctrl+Shift+R` live config reload (theme recolor, opacity, font/atlas rebuild, logo swap), built-in color palettes, narrow-window deck responsiveness, font zoom (`Ctrl++`/`Ctrl+-`), idle-CPU and throughput tuning.

---

## 9. Decisions Left to the Builder

The builder has full freedom on internal implementation details that don't change the user-facing behavior or architecture above:
* Exact OpenGL shader source, vertex layout, and atlas packing algorithm (shelf packing vs. skyline packing).
* Exact Scala package/file decomposition inside `scala/src/terma/` and Zig module layout inside `native/src/`.
* Whether to write a minimal TOML subset parser in Scala 3 directly (zero external Scala Native dependency friction) or pull in a Scala Native-compatible library.
* Exact built-in color theme preset list (beyond including a clean dark default such as Tokyo Night) and default Terma ASCII logo art.
* Exact build wrapper (`Makefile`, `justfile`, or `build.sh`).

---

## 10. Calls Made by Agent (For User Review)

These sensible defaults were chosen during design—override any that don't match what you want:
* **Target platform (v1):** Linux / Wayland-first (Arch/Omarchy + Hyprland), deferring macOS/Windows.
* **Deferred to v2:** Built-in tabs/splits and in-shell Kitty graphics protocol.
* **Rendering backend:** SDL3 + OpenGL 3.3 Core (using pre-installed system `sdl3`, `gl`, `freetype2`, `harfbuzz`, `fontconfig`, `libpng`/`libjpeg`/`libwebp`).
* **Config format & path:** `~/.config/terma/config.toml`, optional (works with zero config).
* **Manual deck toggle & live config reload:** `Ctrl+Shift+D` toggles the deck; `Ctrl+Shift+R` reloads `~/.config/terma/config.toml` live (theme, opacity, font, logo, deck settings, keybinds; `shell` and `scrollback` stay startup-only).
* **Scrollback default:** `10,000` lines in a pre-allocated ring buffer with horizontal soft-wrap reflow.
* **Deck responsiveness:** Automatically collapses to 1 stat column / drops logo on very narrow tiled windows rather than clipping.
* **Clipboard security:** OSC 52 write supported; OSC 52 read disabled by default.
