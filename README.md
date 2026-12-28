<div align="center">

<img src="assets/terma-icon.png" alt="Terma papercraft icon" width="128" height="128" />

# Terma

**A native Wayland terminal emulator with a baked-in live fastfetch deck — built in Scala 3 (Scala Native) + Zig.**

[![Scala 3](https://img.shields.io/badge/Scala_3-Scala_Native_0.5-DC322F?style=flat-square&logo=scala&logoColor=white)](https://scala-native.org/)
[![Zig](https://img.shields.io/badge/Zig-0.17-F7A41D?style=flat-square&logo=zig&logoColor=white)](https://ziglang.org/)
[![OpenGL](https://img.shields.io/badge/OpenGL-3.3_Core-5586A4?style=flat-square&logo=opengl&logoColor=white)](https://www.opengl.org/)
[![Linux Wayland](https://img.shields.io/badge/Linux-Wayland_/_Hyprland-7aa2f7?style=flat-square&logo=linux&logoColor=white)](#)
[![License: MIT](https://img.shields.io/badge/License-MIT-9ece6a?style=flat-square)](LICENSE)

</div>

---

```text
┌───────────────────────────────────────────────────────────────────────────┐
│  ╔╦╗┌─┐┬─┐┌┬┐┌─┐   OS      Arch Linux (Omarchy)    CPU     14.2%          │
│   ║ ├┤ ├┬┘│││├─┤   WM      Hyprland                RAM     6.4/32.0 GiB   │
│   ╩ └─┘┴└─┴ ┴┴ ┴   Shell   fish                    Temp    48.0°C         │
│                    Host    omarchy                 Uptime  3h 42m         │
│  ████████████████                                                         │
├───────────────────────────────────────────────────────────────────────────┤
│  ... [full-width transparent scrolling shell over Wayland blur] ...       │
│  dcxr@omarchy ~/Projects/terma $ _                                        │
└───────────────────────────────────────────────────────────────────────────┘
```

**Terma** compiles to a single fast-starting native binary (~5 MB in `release-fast`, zero JVM). It pairs a **pinned top live fastfetch deck** with a **full-width transparent scrolling shell** underneath—and automatically hides the deck the moment you open `nvim`, `btop`, `lazygit`, or any fullscreen TUI, giving the TUI 100% of the window and restoring the deck cleanly on exit.

---

## Highlights

* **Always-on live fastfetch deck (Layout B):** Compact top panel ticking every second with live **CPU %, RAM, package temperature, and uptime** alongside **OS, WM, Host, Kernel, palette swatches, and live PTY Shell tracking** (switches automatically when you run `bash`, `zsh`, `fish`, `nu`, etc. inside the terminal without flickering on transient commands like `git` or `sleep`).
* **Custom PNG / JPEG / WebP or ASCII logo:** Drop your own raster image (`libpng`, `libjpeg`, `libwebp`) or custom ASCII art into the deck's left slot, or use the built-in Terma banner.
* **Automatic TUI hide & restore:** Entering the alternate screen (`?1049h`/`?1047h`/`?47h`) automatically hides the deck and resizes the PTY (`TIOCSWINSZ`) to 100% window height; exiting restores the deck with primary scrollback and cursor remapped intact. Toggle manually anytime with `Ctrl+Shift+D`.
* **Wayland transparency & Hyprland-ready tiling:** True alpha-transparent SDL3 + OpenGL 3.3 framebuffer (`glClearColor(0, 0, 0, 0)`) designed for Hyprland blur, horizontal **soft-wrap line reflow** across 10,000 lines of `O(1)` ring-buffer scrollback, and graceful narrow-window deck collapse.
* **Modern `xterm-256color` engine:** Exact 14-state Paul Williams VT500 state machine, `DECSTBM` scroll regions, 24-bit truecolor (semicolon & colon SGR), `?2026` synchronized output (with 100 ms safety expiry), SGR 1006 mouse, bracketed paste (`?2004`), OSC `0`/`2`/`52` (write-only clipboard), HarfBuzz font ligatures, Fontconfig Nerd Font fallback, and pixel-exact procedural box-drawing (`U+2500–U+259F`).
* **Zero-config startup & live reload:** Works out of the box with no config file. Edit `~/.config/terma/config.toml` and press `Ctrl+Shift+R` to reload themes (recoloring existing screen & scrollback live), opacity, font/atlas, padding, logo, and keybinds without restarting.
* **Near-0% idle CPU:** Event-driven `poll()` PTY watcher + `SDL_WaitEventTimeout` sleeps completely when idle (and stops 1 Hz telemetry wakeups whenever the deck is hidden).

---

## Architecture

Terma splits cleanly across **one flat 16-byte C ABI** ([`native/include/terma_native.h`](native/include/terma_native.h)) with zero per-character FFI calls and zero boxed object allocation per terminal cell:

```text
┌────────────────────────────────────────────────────────────────────┐
│  Scala 3 / Scala Native 0.5  (~70%)                                │
│  • Paul Williams VT500 state machine & streaming UTF-8 decoder     │
│  • Unboxed semantic cell grid, O(1) scrollback ring & line reflow  │
│  • Layout B live fastfetch deck controller & TUI auto-hide         │
│  • xterm key/SGR mouse encoder, soft-wrap selection & TOML config  │
└──────────────────────┬───────────────────────▲─────────────────────┘
                       │ 16-byte TermaCell     │ events, PTY bytes,
                       │ flat C ABI (1 call)   │ 1Hz stats & live shell
┌──────────────────────▼───────────────────────┴─────────────────────┐
│  Zig 0.17 static library: libterma_native.a  (~30%)                │
│  • POSIX PTY (forkpty, O_NONBLOCK, TIOCSWINSZ, tcgetpgrp)          │
│  • SDL3 Wayland transparent window + idle PTY watcher thread       │
│  • Fontconfig + FreeType + HarfBuzz shaping + GL_R8 glyph atlas    │
│  • Instanced OpenGL 3.3 renderer + PNG/JPEG/WebP logo decoder      │
│  • Linux /proc & /sys telemetry reader (CPU, RAM, hwmon, uptime)   │
└────────────────────────────────────────────────────────────────────┘
```

---

## Building & Installing

### Download Prebuilt Release (`v0.1.0`)

Prebuilt Linux `x86_64` packages are published on [GitHub Releases](https://github.com/dcrobin1973/terma/releases):

**Flatpak bundle:**
```bash
curl -LO https://github.com/dcrobin1973/terma/releases/download/v0.1.0/terma-0.1.0-x86_64.flatpak
flatpak install --user terma-0.1.0-x86_64.flatpak
flatpak run io.github.dcrobin1973.Terma
```

**Native binary tarball (Linux `x86_64`):**
```bash
curl -LO https://github.com/dcrobin1973/terma/releases/download/v0.1.0/terma-0.1.0-linux-x86_64.tar.gz
tar -xzf terma-0.1.0-linux-x86_64.tar.gz
./terma-0.1.0-linux-x86_64/install.sh
```

### Prerequisites (Build from Source — Linux / Wayland)

* **Zig** `0.17+`
* **Scala CLI** `1.20+` (Scala `3.10`, Scala Native `0.5.13`) + `clang` / `llvm`
* System development libraries (`pkg-config`): `sdl3`, `gl`, `freetype2`, `harfbuzz`, `fontconfig`, `libpng`, `libjpeg`, `libwebp`

### Build & Test

```bash
# Run all Zig native tests + Scala Native unit & golden TUI specs
make test

# Build debug binary -> build/terma
make build

# Build optimized release binary (~5 MB)
(cd native && zig build -Doptimize=ReleaseFast)
mkdir -p build
scala-cli --power package --native --native-mode release-fast scala -o build/terma --force
```

### Install Locally

```bash
install -Dm755 build/terma ~/.local/bin/terma
install -Dm644 assets/terma-32.png ~/.local/share/icons/hicolor/32x32/apps/terma.png
install -Dm644 assets/terma-icon.png ~/.local/share/icons/hicolor/256x256/apps/terma.png
```

### Build & Install Flatpak

Terma ships a standalone Flatpak bundle builder (`org.freedesktop.Platform//26.08`, App ID `io.github.dcrobin1973.Terma`) under [`packaging/flatpak/`](packaging/flatpak/) — no `flatpak-builder` required:

```bash
# Ensure the Freedesktop 26.08 runtime is available
flatpak install --user flathub org.freedesktop.Platform//26.08

# Build dist/terma.flatpak
make flatpak

# Install and launch Terma via Flatpak
flatpak install --user dist/terma.flatpak
flatpak run io.github.dcrobin1973.Terma
```

> Inside Flatpak, `terma-flatpak` bridges your interactive shell and `-e` commands to the host via `flatpak-spawn --host` so your normal shell (`fish`/`zsh`/`bash`) and host CLI tools work seamlessly. A `flatpak-builder` manifest is also included at [`packaging/flatpak/io.github.dcrobin1973.Terma.yml`](packaging/flatpak/io.github.dcrobin1973.Terma.yml).

---

## CLI Usage (`xdg-terminal-exec` Compatible)

Terma supports standard terminal launcher flags so it drops right into `xdg-terminal-exec`, Hyprland, and Omarchy TUI launchers:

```bash
terma                                         # launch default shell
terma --dir=/path/to/project                  # start in a specific directory
terma --app-id=org.omarchy.btop -e btop       # set Wayland app_id and run a command
terma --title="Logs" -- tail -f /var/log/syslog
```

---

## Configuration

Terma runs with sensible defaults out of the box. To customize, create `~/.config/terma/config.toml` and press **`Ctrl+Shift+R`** to apply changes live:

```toml
[font]
family = "JetBrainsMono Nerd Font"
size = 9.0                  # 9.0 pt = 12 px at 96 DPI (default: 12.0 pt)
ligatures = true

[window]
opacity = 0.72              # shell pane alpha (0.05..1.0)
padding_x = 12
padding_y = 8

[theme]
preset = "tokyo-night"      # "tokyo-night" | "catppuccin-mocha" | "gruvbox-dark"
# Optional hex overrides: bg, fg, cursor, accent, border, ansi = ["#...", ...]

[terminal]
shell = ""                  # empty = $SHELL (fallback /bin/sh); startup-only
scrollback = 10000          # startup-only

[deck]
enabled = true
auto_hide_tui = true        # auto-hide on ?1049h (nvim, btop, lazygit, ...)
refresh_ms = 1000
opacity = 0.86              # slightly richer frost for top deck legibility
logo_mode = "ascii"         # "ascii" | "image" | "none"
logo_path = ""              # PNG/JPEG/WebP or ASCII text file (supports ~/)
fields = ["os", "wm", "shell", "host", "cpu", "mem", "temp", "uptime"]

[keybinds]
toggle_deck = "Ctrl+Shift+D"
reload_config = "Ctrl+Shift+R"
copy = "Ctrl+Shift+C"
paste = "Ctrl+Shift+V"
font_increase = "Ctrl+Equal"
font_decrease = "Ctrl+Minus"
```

> **Tip:** To display Terma's own papercraft icon inside the top fastfetch deck, set `logo_mode = "image"` and `logo_path = "~/.local/share/icons/hicolor/256x256/apps/terma.png"`.

---

## Default Keybindings

| Shortcut | Action |
|---|---|
| `Ctrl+Shift+D` | Toggle the top fastfetch deck |
| `Ctrl+Shift+R` | Live-reload `~/.config/terma/config.toml` |
| `Ctrl+Shift+C` / `Ctrl+Shift+V` | Copy selection / paste from Wayland clipboard |
| `Ctrl++` / `Ctrl+=` / `Ctrl+-` | Increase / decrease font size |
| `Shift+PageUp` / `Shift+PageDown` | Scroll scrollback history |

---

## Design & Documentation

* **Design Spec:** [`docs/superpowers/specs/2026-12-27-terma-design.md`](docs/superpowers/specs/2026-12-27-terma-design.md)
* **Implementation Plan:** [`docs/superpowers/plans/2026-12-27-terma-v1.md`](docs/superpowers/plans/2026-12-27-terma-v1.md)

## License

[MIT](LICENSE) © 2026 DC Robinson
