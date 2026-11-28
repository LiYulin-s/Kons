# Kons

English | [简体中文](README.zh-CN.md)

Kons is a Linux Wayland compositor and desktop shell written in Kotlin on the JVM. Jetpack Compose drives the desktop UI and window layouts, Java FFM calls wlroots 0.21 directly, and a local Skiko build renders through EGL/GLES without an AWT window backend or a wlroots C shim.

## Features

- Multi-workspace window management with full-featured Main/Sub (multi-master, 4-way orientation, promote), BSP (Balanced/Dwindle/Spiral, per-node ratios & axis toggle), Niri (per-column widths, vertical column stacking, consume/expel, focus centering), and configurable Grid layouts
- Material 3 desktop shell with a top bar, workspace switcher, window and applet drawer, notification shade, control center, app launcher, and settings
- Built-in applets for audio, Bluetooth, brightness and night light, clipboard history (text & image previews, pinning, search, password hint filtering, client-exit persistence), clock and calendar, input methods, media playback with synced lyrics, power, screenshots, and Wi-Fi
- Native `text-input-v3` input method support backed by a private Fcitx5/libime runtime and an on-screen keyboard, plus Wayland `ext-data-control-v1`, `wlr-data-control-v1`, and `primary-selection-v1` clipboard protocols
- Desktop integration including D-Bus notifications, a built-in `xdg-desktop-portal` backend, and PipeWire screen capture
- An extension SDK (`:kons-api`) and JAR plugin host with X.509 signature verification, trust settings, and runtime hot-load/unload for custom applets, layouts, launchers, wallpapers, and keybindings

## Building

Kons targets Linux x86_64 with JDK 27. A pinned `wlroots` 0.21 commit (`wlroots/sources.lock.json`) is built privately from source via Meson/Ninja and embedded into `:wlroots`, so no system `wlroots` package is required at build time or runtime.

Install the required native toolchains and development packages before building:

- Core build and Wayland/graphics dependencies: a C/C++ compiler, CMake, Meson (`>= 1.3`), Ninja, `pkg-config`, `curl`, `wayland` (`>= 1.24`), `wayland-protocols` (`>= 1.48`), `libdrm` (`>= 2.4.134`), `libinput`, `seatd` (`libseat`), `libdisplay-info`, `hwdata`, `EGL`, `GLESv2`, `gbm`, `xkbcommon` (`>= 1.8`), `pixman` (`>= 0.46`), `fontconfig`, `X11` (linked by Skiko JNI), `dbus-1`, and `PipeWire` (`libpipewire-0.3`, `libspa-0.2`), plus optional `libliftoff`
- Private Fcitx5 runtime (`:fcitx5`): `extra-cmake-modules`, `gettext`, `libuv`, `libuuid`, `Boost.Iostreams`, `zstd`, `OpenCC`, and `nlohmann_json`

Gradle toolchain auto-download is disabled, so point `JAVA_HOME` at a local JDK 27 installation:

```sh
export JAVA_HOME=/usr/lib/jvm/java-27-openjdk
./gradlew build
```

Gradle builds `:wlroots` from its pinned SHA-256 verified upstream archive, compiles `:skiko` from source (fetching a SHA-256 verified Skia SDK on the first run), generates FFM bindings via `jextract`, compiles the private Fcitx5 runtime, and trains an OpenJDK AOTCache (`kons-shell.aot`) for faster startup.

On Arch Linux, a ready-to-use `PKGBUILD` (including signed `:extra` plugins) is provided in [packaging/arch/PKGBUILD](packaging/arch/PKGBUILD).

## Running

To try Kons inside an existing Wayland desktop without taking over your DRM device, run it nested:

```sh
export JAVA_HOME=/usr/lib/jvm/java-27-openjdk
WLR_BACKENDS=wayland WLR_RENDERER=gles2 ./gradlew :kons-shell:run
```

By default `kons-shell` launches with `-XX:+UseG1GC -Xmx512m` (override via `KONS_SHELL_OPTS` if needed). Both `:kons-shell:run` and the installed `bin/kons-shell` launcher automatically enable OpenJDK AOTCache (`-XX:AOTCache=.../kons-shell.aot`), trained with the same GC and heap settings. If a packaged AOTCache is absent or invalidated (for example after a JDK update or custom JVM flags), `bin/kons-shell` automatically retrains a machine-local cache in the background and saves it under `${XDG_CACHE_HOME:-$HOME/.cache}/Kons/<hash>/kons-shell.aot` (control with `KONS_AOT_RETRAIN=async|sync|off`). To disable AOTCache at build time (for example, in environments without headless EGL/GLES) pass `-PkonsAotCache=false`; to disable it at runtime, set `KONS_DISABLE_AOT_CACHE=1`.

Kons prints the new `WAYLAND_DISPLAY` socket name on startup. Launch Wayland clients against it from another terminal in the same `XDG_RUNTIME_DIR` (without passing `DISPLAY`):

```sh
WAYLAND_DISPLAY=<socket-from-log> your-wayland-client
```

For headless runs, pass `WLR_BACKENDS=headless WLR_HEADLESS_OUTPUTS=2 WLR_RENDERER=gles2`. Bare-metal DRM sessions require an available DRM device and seat/logind permissions.

To install the desktop session (`kons-shell --session`) and `xdg-desktop-portal` configuration into a prefix:

```sh
./gradlew :kons-shell:installPortal -PportalPrefix=/usr/local
```

You can also pass `DESTDIR` when staging packages.

## Plugins & `:extra`

Kons discovers plugin JARs from `$XDG_DATA_HOME/kons/plugins`, `$XDG_DATA_DIRS/kons/plugins`, and any colon-separated paths in `KONS_PLUGIN_DIRS`. Strict signature verification is enabled by default: only JARs with a valid X.509 signature from a trusted signer (user trust store in Settings → Plugins, or PEM/DER certificates in `$XDG_CONFIG_HOME/kons/trusted-certs` and `/etc/kons/trusted-certs`) can load. Unsigned JARs remain blocked unless you opt in to SHA-256 hash pinning in Settings → Plugins.

Build and sign the bundled `:extra` plugins (AppIndicator/StatusNotifierItem tray, full-featured Monocle & Centered Master layouts, Gradient Studio & Slideshow wallpapers, compact launcher & shortcuts):

```sh
./gradlew :extra:stagePlugins
# Optional: copy signed JARs into $XDG_DATA_HOME/kons/plugins
./gradlew :extra:installUserPlugins
# Or run Kons directly against staged plugins during development:
KONS_PLUGIN_DIRS="$PWD/extra/build/staged-plugins" WLR_BACKENDS=wayland WLR_RENDERER=gles2 ./gradlew :kons-shell:run
```

## Default keybindings

`Mod` matches either `Super` or `Alt`. Press `Mod+/` inside Kons to open the searchable shortcut sheet, or customize bindings in Settings.

| Shortcut | Action |
| --- | --- |
| `Mod+Arrows` / `Mod+H J K L` | Move focus |
| `Mod+Shift+Arrows` / `Mod+Shift+H J K L` | Move or swap focused slot |
| `Mod+1..6` / `Mod+Shift+1..6` | Switch workspace / send focused slot to workspace |
| `Mod+Space` / `Mod+Shift+N` | Toggle app launcher |
| `Mod+W` / `Mod+Tab` | Toggle left drawer / workspace switcher |
| `Mod+C` / `Mod+Shift+C` | Toggle notifications / control center |
| `Mod+I` / `Mod+/` / `Mod+Esc` | Open settings / shortcut help / close drawers |
| `Mod+,` / `Mod+.` | Previous / next layout |
| `Mod+-` / `Mod+=` / `Mod+\` / `Mod+[` / `Mod+]` / `Mod+R` / `Mod+Enter` / `Mod+0` | Adjust layout ratio, split axis/mode, promote to main, Niri presets/consume/expel, or reset |
| `Mod+V` | Open clipboard history |
| `Mod+Shift+W` / `Mod+Shift+B` / `Mod+Shift+P` | Slideshow wallpaper next / previous / pause (when active) |
| `Mod+F` / `Mod+M` / `Mod+N` / `Mod+Q` | Fullscreen / maximize / minimize / close slot |
| `Ctrl+Space` / `Ctrl+Shift+Space` | Toggle / cycle input method |
| `BrightnessUp` / `BrightnessDown` / `Mod+B` | Adjust brightness / toggle night light |
| `PrintScreen` | Take screenshot |
| `XF86Audio*` | Media playback and volume controls |

## Repository layout

| Module | Role |
| --- | --- |
| `:wlroots` | wlroots 0.21 FFM bindings and native wrappers (no Skia or Compose dependency) |
| `:skiko` | Trimmed JVM Skia JNI bindings and EGL/GLES compositor renderer |
| `:ime` | Input method abstractions, keyboard models, on-screen keyboard, and candidate UI |
| `:fcitx5` | Private Fcitx5/libime native helper and configuration bridge |
| `:kons-api` | Public extension SDK for applets, layouts, launchers, wallpapers, and keybindings |
| `:kons-base` | Compose scene host, seat input routing, window slots, icon loading, and PipeWire capture |
| `:kons-lib` | Reusable hosts and services (applets, apps, notifications, D-Bus, portals, lyrics, system controls) |
| `:kons-shell` | Window manager, desktop chrome, settings, built-in applets, and session entry point |
| `:extra` | Sample signed plugin JARs (`:extra:appindicator`, `:extra:layouts`, `:extra:wallpapers`, `:extra:launcher`) and signing/staging tasks |

## License

Original Kons code is licensed under GNU GPL v3 or later (`GPL-3.0-or-later`); see [LICENSE](LICENSE). Third-party components retain their original licenses and attributions, documented in [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES), [skiko/LICENSE](skiko/LICENSE), and [skiko/NOTICE](skiko/NOTICE).
