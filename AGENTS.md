# Repository Guidelines

## Project Overview

Kons is a Linux/JVM Wayland compositor: Compose owns desktop UI and layout, Java FFM calls wlroots directly, and local Skiko renders through EGL/GLES. There is no AWT window backend or C shim for wlroots. Use the root `README.md` for current setup; inherited examples in `skiko/README.md` describe upstream workflows, not Kons.

## Architecture & Data Flow

Preserve the four Kons layers:

- **`kons-api`**: extension SDK—component DSLs, capability interfaces, preference handles, commands, IDs and geometry. No direct dependency on other Kons modules; no native implementation or product policy.
- **`kons-base`**: native/Compose bridge—runtime, scene, seat input, window registry/presentation and Skia icon loading. Depends on API, wlroots and Skiko; does not own workspace policy.
- **`kons-lib`**: reusable hosts/services—preferences, applets, applications, shortcuts, notifications/D-Bus, capture, display effects and layout hosting. Exposes API but keeps base as an implementation dependency.
- **`kons-shell`**: actual WM, desktop policy and UI. Depends directly on all three layers. Keep `KonsShell` thin; `ShellSession` owns service lifetimes.

`main()` starts `runCompose`, which supplies native services through composition locals; `App` composes `KonsShell`. Native events update stable window projections, launch reconciliation updates workspace slots, and layout confirms placement before delivering focus. Launch matching must precede `wm.sync`; replacement preserves `SlotId`. Native close requests must not prematurely remove slots.

The separate `wlroots` module owns protocols/lifecycles; `skiko` owns rendering. Preserve native-grab priority and consumed press/release pairing in input routing.

## Key Directories

- `kons-*/src/` and `kons-*/test/`: custom production/test roots, **not** conventional `src/main/kotlin`; package trees begin at `uk/yurin/kons/`. `src/test/` is also configured.
- `kons-shell/src/uk/yurin/kons/shell/`: domain packages; use `runtime/` for assembly, `workspace/` for WM policy, `presentation/` for content-independent rendering, and the relevant UI/service domain elsewhere.
- `wlroots/src/main/c/`: curated FFM inputs; `wlroots/src/main/kotlin/`: native wrappers. `skiko/src/jvmMain/` contains JVM/JNI code; `skiko/src/wlrootsMain/` contains the compositor renderer.
- `kons-shell/composeResources/drawable/`: Material Symbols vector inputs. Use generated `Res.drawable` accessors; remove Android resource references/tint attributes as documented in README. Do not edit generated accessors, bindings, downloaded SDKs or `build/` outputs.

## Development Commands

Run from the repository root with JDK 27 selected:

```sh
export JAVA_HOME=/usr/lib/jvm/java-27-openjdk

./gradlew build
# Routine tests: prevent inherited environment variables enabling native scenarios.
env -u WLR_BACKENDS -u KONS_SLOT_NATIVE_SMOKE -u KONS_SIZING_CLIENT ./gradlew test
./gradlew :kons-shell:test --tests 'uk.yurin.kons.shell.WindowManagerStateTest'
./gradlew :wlroots:generateWlrootsBindings
./gradlew :skiko:compileSkikoNative
WLR_BACKENDS=wayland WLR_RENDERER=gles2 ./gradlew :kons-shell:run
```

Unset native opt-ins for focused tests too. No CLI lint/formatter task is configured; `check` runs configured verification, not a formatter. Discover tasks with `./gradlew tasks --all` rather than inventing lint commands.

## Code Conventions & Common Patterns

- Follow Kotlin official style (`gradle.properties`): four-space indentation, neighboring multiline/trailing-comma conventions, PascalCase types/composables and camelCase ordinary functions. Keep implementation details `internal`/`private`.
- Create SDK specs through `applet`, `layout`, `launcher`, `wallpaper` and `keybinds` DSLs; constructors are internal. Inject grouped `ShellScope` capabilities. Missing `LocalShellScope` intentionally fails—do not add silent no-op production providers.
- Keep immutable state models and observable Compose state; use `derivedStateOf` for cached projections. Native `StateFlow` inventories represent current state, not event logs. Avoid rebuilding maps/lists on steady-state keypresses or frames.
- Separate preferences, placement and runtime state. Only explicit `ComponentPreferences.update` persists applet preferences; unconfigured applets use `Unit` without serialization. Share one `PreferenceStore` per file. Preserve component/action IDs and stored keys when moving packages; malformed stored data must not be silently overwritten.
- Brightness/night light and latest capture results are session state. Display effects remain mounted independently of applet enablement; do not reintroduce generic applet overlays.
- Inject services/callbacks and parent coroutine scopes. Cancel owned jobs on disposal; rethrow `CancellationException` and preserve existing `Result` failure semantics. Suspended layout commands must remain bound to their original workspace and layout kind.
- Keep native work on the compositor owner thread and preserve teardown/upcall lifetimes. Focus must wait for a valid placed frame. Screenshot capture must not synchronously re-enter Compose recording merely because graphics are dirty.

## Important Files

- `settings.gradle.kts`, `build.gradle.kts`, `gradle/libs.versions.toml`: authoritative modules, dependency substitutions and versions.
- `kons-shell/src/main.kt`, `kons-shell/src/App.kt`: process/composition entry points.
- Under `kons-shell/src/uk/yurin/kons/shell/`: `runtime/ShellSession.kt` and `ShellBindings.kt` handle ownership/effects; `workspace/WindowManagerState.kt` and `WindowHost.kt` handle slot policy and placement-confirmed focus.
- `kons-api/src/uk/yurin/kons/scope/ShellScope.kt`: extension capability boundary.
- `kons-lib/src/uk/yurin/kons/preferences/PreferenceStore.kt`: shared persistence contract.
- `kons-base/src/uk/yurin/kons/runtime/CompositorRuntime.kt` and `skiko/src/wlrootsMain/kotlin/uk/yurin/skiko/wlroots/WlrootsGraphics.kt`: native lifecycle, frame batching and capture invariants.

## Runtime/Tooling Preferences

- Target Linux x86_64, JDK 27 and a privately built pinned wlroots 0.21 (`wlroots/sources.lock.json`). Use the checked-in Gradle wrapper and version catalog. Gradle toolchain auto-download is disabled; select a local JDK 27 via `JAVA_HOME`. `kons-shell` runs with `-XX:+UseG1GC -Xmx512m` by default; OpenJDK AOTCache (`kons-shell.aot`) is trained with the same JVM flags via `:kons-shell:generateAotCache` and enabled automatically for `:kons-shell:run` and packaged distributions (opt out with `-PkonsAotCache=false` at build time or `KONS_DISABLE_AOT_CACHE=1` at runtime).
- Native builds require C/C++, CMake, Meson (`>= 1.3`), Ninja, pkg-config, curl and the development libraries listed in README, including Wayland/libdrm/libinput/seatd/libdisplay-info/hwdata, EGL/GLES/GBM, X11 and dbus-1. No system `wlroots` package is required; `:wlroots` compiles and embeds its own `libwlroots-0.21.so`. Headless rendering still needs real EGL/GLES; X11 is a link dependency, not an AWT backend.
- Preserve root Compose/Skiko substitutions and ABI alignment. Do not add upstream Skiko/AWT runtimes or use `publishToMavenLocal`. Compose still brings local Skiko/wlroots transitively into API dependency resolution; do not claim its resolved graph is native-free.
- jextract provisioning belongs to its Gradle plugin. Change `wlroots/src/main/c/wlroots.h` and `jextract.args`, not generated Java; `:wlroots:compileWlrootsNative` produces both the headers fed to `jextract` and the bundled `libwlroots-0.21.so` loaded by `WlrootsLibrary`.
- Explicitly select nested Wayland or headless backends for QA; do not seize DRM from an existing desktop. Nested runs retain the parent's `XDG_RUNTIME_DIR`/display socket. Clients use the **new** `WAYLAND_DISPLAY` printed by Kons.

## Testing & QA

Use JUnit Platform/Jupiter and `kotlin.test`, with `*Test` classes and descriptive behavioral methods. Test the owning layer; there is no configured coverage-percentage gate. Prioritize slot identity/focus, launch FIFO, shortcut activation/cancellation, persistence boundaries, input geometry and rendered output.

Offscreen UI tests use `ImageComposeScene`, explicit `TestShellScope` fixtures and the shared dispatcher in `kons-base/test/org/jetbrains/skiko/MainUIDispatcher.kt`. Advance `SceneDispatcher` in milliseconds and render in nanoseconds. Close scenes/images and cancel owned scopes; reset the shared clock after tests. Do not casually parallelize these fixtures. Use coroutine gates and real DataStore flow commit barriers, not arbitrary persistence sleeps.

For native rendering/input changes, exercise the real compositor and inspect images—not only offscreen tests. Example isolated screenshot scenario:

```sh
SMOKE_ROOT="$(mktemp -d)"
mkdir -p "$SMOKE_ROOT"/{config,data,pictures,runtime}
chmod 700 "$SMOKE_ROOT/runtime"
dbus-run-session -- env \
  WLR_BACKENDS=headless WLR_HEADLESS_OUTPUTS=1 WLR_RENDERER=gles2 \
  XDG_CONFIG_HOME="$SMOKE_ROOT/config" XDG_DATA_HOME="$SMOKE_ROOT/data" \
  XDG_PICTURES_DIR="$SMOKE_ROOT/pictures" XDG_RUNTIME_DIR="$SMOKE_ROOT/runtime" \
  ./gradlew :kons-shell:test --rerun \
  --tests 'uk.yurin.kons.shell.AppletModelTest.liveWlrootsGraphicsCaptureDesktopDoesNotCrash'
```

Inspect `build/native-smoke/applets/`; the scenario checks native pointer input, PNG dimensions, notifications, shared controls and continued frames. Use `--rerun` when changing environment-only test gates. A green routine suite does not establish native coverage. Sizing/lifecycle tests need `KONS_SIZING_CLIENT`; `KONS_SLOT_NATIVE_SMOKE=1` also needs isolated desktop fixtures and `/usr/bin/konsole` (see `SlotNativeSmokeTest.kt`). Report unavailable/skipped scenarios explicitly. Update README when changing architecture, setup or persisted contracts.
