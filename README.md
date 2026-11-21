# Kons

Linux / JVM Wayland 合成器与桌面外壳：由 Jetpack Compose 负责桌面 UI 与窗口布局，Java FFM 直接调用 `wlroots`，本地 `:skiko` 通过 EGL/GLES 完成渲染。不使用 AWT 窗口后端，也没有用于包装 `wlroots` 的 C shim。

## 许可

除另有许可声明的第三方组件外，Kons 原创代码以 GNU GPL 第 3 版或任何更新版本（`GPL-3.0-or-later`）发布，详见根目录 [LICENSE](LICENSE)；第三方来源、固定版本及移植说明见 [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES)；[skiko/LICENSE](skiko/LICENSE) 与 [skiko/NOTICE](skiko/NOTICE) 保留其 Apache-2.0 许可及归属。

---

## 构建与运行

### 环境要求

- **目标平台**：Linux x86_64、**JDK 25**（通过 `JAVA_HOME` 指定，例如 `/usr/lib/jvm/java-25-openjdk`；`org.gradle.java.installations.auto-download=false` 已禁用自动下载）、**wlroots 0.21** 开发包。
- **核心原生依赖**：C/C++ 编译器、CMake、Ninja、pkg-config、curl，以及 `wlroots`、`wayland`、`wayland-protocols`、`EGL`/`GLESv2`、`xkbcommon`、`pixman`、`fontconfig`、`X11`（仅作 `:skiko` JNI 链接依赖）、`dbus-1`、`PipeWire`（`libpipewire-0.3` / `libspa-0.2`）开发包。
- **私有输入法构建依赖（`:fcitx5`）**：`extra-cmake-modules`（ECM）、`gettext`、`libuv`、`libuuid`、`Boost.Iostreams`、`zstd`、`OpenCC`、`nlohmann_json`。依赖缺失会直接失败，不自动提权也不回退系统 Fcitx daemon。

```sh
export JAVA_HOME=/usr/lib/jvm/java-25-openjdk
./gradlew build
```

Gradle 会从源码编译 `:skiko`（含 JNI 与 EGL/GLES renderer）并打包进 JAR；首次构建会下载校验 SHA-256 的固定 Skia SDK（不使用 `publishToMavenLocal` 或上游 AWT runtime）。

### FFM 绑定生成

- `:wlroots` 通过 Gradle 插件 [`de.infolektuell.jextract`](https://plugins.gradle.org/plugin/de.infolektuell.jextract) 直接由本机头文件生成 FFM API（输入位于 `wlroots/src/main/c/wlroots.h` 与 `jextract.args`）。
- `:kons-base` 单独从 `kons-base/src/main/c/pipewire.h` 与 `pipewire.args` 生成有限的 PipeWire FFM 绑定，并配套 SPA POD 编码器，不向 `:wlroots` 引入媒体依赖。
- 运行时系统库与生成时头文件的 ABI 一致性由构建环境保证。

```sh
./gradlew :wlroots:generateWlrootsBindings
./gradlew :kons-base:generatePipewireBindings
```

### 运行合成器

在现有 Wayland 桌面中嵌套运行（不会强占宿主的 DRM 设备）：

```sh
export JAVA_HOME=/usr/lib/jvm/java-25-openjdk
WLR_BACKENDS=wayland WLR_RENDERER=gles2 ./gradlew :kons-shell:run
```

启动日志会打印新创建的 `WAYLAND_DISPLAY`。在另一个终端保留同一 `XDG_RUNTIME_DIR`（不要误用宿主 compositor 的显示名，且不要传入 `DISPLAY`）即可将 Wayland 客户端接入 Kons：

```sh
WAYLAND_DISPLAY=<日志中的名称> your-wayland-client
MOZ_ENABLE_WAYLAND=1 WAYLAND_DISPLAY=<日志中的名称> firefox --no-remote --new-instance
```

无头运行可使用 `WLR_BACKENDS=headless WLR_HEADLESS_OUTPUTS=2 WLR_RENDERER=gles2`。裸机 DRM 会话需要可用的 DRM 设备与 seat/logind 权限。

### 会话编排与命令行参数

- `kons-shell`（无参数）：直接启动合成器主循环。
- `kons-shell --session`：供 Display Manager（`share/wayland-sessions/kons.desktop`）调用的独立会话启动器。要求当前存在专属 session D-Bus 且尚无其他 `org.freedesktop.Notifications`、portal frontend 或 Kons owner；等待合成器私有 `0600` ready 文件后写入 `WAYLAND_DISPLAY`、`XDG_CURRENT_DESKTOP=Kons`、`XDG_DATA_DIRS` 与空 `DISPLAY` 到 D-Bus activation environment，并拉起官方 `xdg-desktop-portal` 等前端进程。任一自有子进程退出时同步清理并删除 ready 文件。
- `kons-shell --activate-portal`：向已运行的 `uk.yurin.kons.Shell` 唯一 owner 调用 `EnsurePortal`，不创建第二个 compositor。
- `--help` / `-h`：输出用法（与其它模式互斥，参数错误返回退出码 `2`）。

---

## 模块架构

```
:wlroots           ──► wlroots 0.21 FFM 绑定、输出/窗口/seat/dispatcher 原生封装（不依赖 Skia / Compose）
:skiko             ──► 精简 JVM Skia JNI 绑定与 wlroots EGL/GLES 渲染后端
:ime               ──► 独立输入法契约、键盘布局/符号/Emoji 模型、OSK 与候选窗 UI（无产品与 Fcitx 依赖）
:fcitx5            ──► 基于 :ime 的私有 Fcitx5 / libime native helper 与配置协议（源码固定见 fcitx5/sources.lock.json）
:kons-api          ──► 扩展 SDK：component DSL、ShellScope 能力分组、偏好句柄、快捷键与几何契约
:kons-base         ──► api(kons-api)；ComposeSceneHost、seat 输入路由、WindowSlot/Preview、SVG/图标栅格化、capture/PipeWire
:kons-lib          ──► api(kons-api)；可复用主机与服务（Applet/Layout/Keybind/Launcher/Notifications/DBus/Portal/Lyrics/System）
:kons-shell        ──► 直接依赖 api/base/lib；WM 策略、外壳 Chrome、设置、内置 Applets 与会话装配（ShellSession）
```

**边界约定**：
- `ShellSession` 管理服务生命周期与后台任务，`ShellBindings` 管理输入与副作用，`KonsShell` 保持为轻量装配层。
- 所有工作区 Slot 绑定会话内不可复用的 `SlotId`；内容替换不改变身份、顺序、焦点或展示模式。焦点在工作区非空时保持不变量；关闭、最小化或移走焦点 slot 时按索引顺延并仅在有效 placed frame 确认后移交原生焦点。
- `SlotSurface`（进场 220ms、退场/替换 180ms、不可变 Skia Picture 缓存）不保留旧组件交互树或重复挂载原生窗口；客户端始终在首帧接收最终 configure。

---

## 桌面外壳与交互

### Material 3 Expressive 视觉层级

- 采用纯无描边色调层级（遵循用户动态 Monet 种子与 `paletteStyle`）：
  - 外层抽屉与阴影底板：`surfaceContainerLow`（仅外层面板保留透明度配置）
  - 常规卡片组、通知卡、`AppletControlCard` 与 `QuickControlTile`：`surfaceContainer`
  - 嵌套交互项、`QuickSliderTile` 内嵌开关胶囊、浮层、首页 `KonsHeroCard`：`surfaceContainerHigh`
  - 开启/主动作：`primary` / `onPrimary`；展开/选中态：`secondaryContainer` / `onSecondaryContainer`（不使用内部半透明混色或大量轮廓描边）。
  - 仅在 Critical 通知、选中窗口列表行、Portal/按键弹窗与原生 slot 边框等语义场景保留边框。

### 外壳区域与键盘流

- **顶栏（`TopBar`，44dp）**：左侧为启动器按钮、紧邻工作区条的展开按钮与实时工作区指示器；右侧为启用的 Applet 紧凑徽章与最右 `64×44dp` 通知下拉区（快捷键提示已收纳到控制中心与设置页）。
  - 工作区卡片展开宽度 `min(860dp, W-48dp)`（窄屏留 `8dp` 边距），展开后在任意焦点位置支持 `1…6` 切工作区、`N` 新建并激活、`←/→` 选择、`Enter`/`Space` 激活并收起。
  - 点击紧凑徽章开启 `CompactAppletPopover`（宽 `min(280dp, W-16dp)`，支持 `wrapHeight` 按内容收缩，并带焦点围栏）。
- **左侧抽屉（`LeftDrawer`）**：由边缘 `5×64dp` 把手连续展开至 `336dp` 宽，分为 Applets 画廊与 Windows 窗口列表（空状态提供显式提示卡）；支持统一键盘上下移动、`Delete`/`Backspace` 请求关闭聚焦窗口、`1…6` 发送到指定工作区。
- **右上角通知与控制中心（`NotificationShade` → `Closed → Notifications → Controls`）**：
  - Header 共用唯一的勿扰开关 `dnd-toggle`。首段底部紧凑控件行在展开 Controls 时平滑折叠为 `0dp`。
  - `ControlGrid` 以 2 列（宽 `< 300dp` 时为 1 列）组织卡片与单行滑块复合条（`QuickSliderTile`）；展开任一组件详情时，所在行以 Material Expressive spatial spring **就地 transition** 为 `AppletControlCard` 并同步转移焦点，`Esc` 或折叠按钮还原回原行并恢复锚点卡片焦点。
  - `Esc` 按层级依次退出：`控制详情 / 嵌套子视图 → 设置子页面返回（亦支持 Alt+←）→ Controls → Notifications → Closed`。
- **App Drawer 启动器（`AppBrowser`）**：由 `Mod+Space` / `Mod+Shift+N` 在当前布局中打开；支持 M3 胶囊搜索栏、`.desktop` 分类 `FilterChip`（`Ctrl+Tab` 循环切换）、Pinned 常用区与 All Apps 网格/列表（2D 方向键导航、`Shift+F10`/`Menu` 打开右键菜单）。选定应用后由原 `SlotId` 原地替换为窗口；图标按 freedesktop Icon Theme 规范查找并通过 `SvgCompat` 处理 CSS 类与省略分隔符的变换矩阵。
- **Settings 与品牌页面**：包含自适应亮/暗矢量品牌横幅（`KonsHeroCard`）、`About & Credits` 页面（`kons_logo_*` / `kons_symbol_*` 与第三方致谢）、可折叠手风琴 Applet 设置及集中快捷键编辑器（含筛选框与全量分组速查浮窗 `ShortcutCheatSheetModal`）。Compositor 退出入口收纳在 `Power` 面板内并提供二次确认。

### 默认快捷键

`Mod` 等价于 `Super` 或 `Alt`（Portal 占用编辑焦点时仅放行输入法切换等约定动作；被消费的物理按压按键会保留 release 归属）。

| 组合键 | 动作 |
|---|---|
| `Mod+←↑→↓` / `Mod+H J K L` | 按几何方位在当前工作区移动 Slot 焦点 |
| `Mod+Shift+←↑→↓` / `Mod+Shift+H J K L` | 平铺布局中与相邻 Slot 交换位置 |
| `Mod+1…6` / `Mod+Shift+1…6` | 切换第 N 个工作区（含方向性切换动画与 OSD） / 将焦点 Slot 移动到第 N 个工作区 |
| `Mod+Space` / `Mod+Shift+N` | 抬起 / 收起 Launcher |
| `Ctrl+Space` / `Ctrl+Shift+Space` | 中英文/最近非英语输入法切换 / 顺序切换已启用引擎 |
| `Mod+W` / `Mod+Tab` | 开关左侧窗口与 Applet 抽屉 / 开关工作区展开视图 |
| `Mod+C` / `Mod+Shift+C` | 开关通知面板 / 直接开关控制中心（Controls） |
| `Mod+I` / `Mod+Esc` | 打开 Settings 首页 / 关闭所有浮层面板 |
| `Mod+/` | 打开 / 关闭全局快捷键速查窗（`ShortcutCheatSheetModal`） |
| `Mod+,` / `Mod+.` | 上一个 / 下一个工作区布局（Main/Sub、BSP、Niri、Grid） |
| `Mod+-` / `Mod+=` / `Mod+\` / `Mod+[` / `Mod+]` | 调整当前布局参数（主区比例、分割方向、Niri 列宽与横向滚动） |
| `Mod+F` / `Mod+M` / `Mod+N` / `Mod+Q` | 全屏 / 最大化 / 最小化 / 关闭当前焦点 Slot |
| `BrightnessUp` / `BrightnessDown` / `Mod+B` | 调节软件亮度（`0.35..1.0`）/ 开关夜览（Brightness applet 启用时生效） |
| `PrintScreen` | 截取合成器桌面保存为 PNG 并发送通知（Screenshot applet 启用时生效） |
| `XF86AudioPlay` / `Pause` / `Next` / `Prev` / `Stop` | 控制活跃 MPRIS2 播放器（Media applet 启用时生效） |
| `XF86AudioRaiseVolume` / `LowerVolume` / `Mute` | 调节 PipeWire 默认输出音量或静音（Audio applet 启用时生效） |

---

## 系统集成与内置 Applets

- **XDG Desktop Portal（`kons-lib/portal`）**：Compositor 内置 `org.freedesktop.impl.portal.desktop.kons` 后端，实现 Access、AppChooser、FileChooser、GlobalShortcuts、Notification、ScreenCast、Screenshot、Settings、Wallpaper 协议；官方 `xdg-desktop-portal` 继续承担 frontend、Documents 与 PermissionStore 职责。安装路由配置与会话桌面文件：
  ```sh
  ./gradlew :kons-shell:installPortal -PportalPrefix="$PWD/build/portal-install"
  # 打包可使用 DESTDIR（不写死构造机路径到 service 文件）
  DESTDIR="$PWD/build/package" ./gradlew :kons-shell:installPortal -PportalPrefix=/usr
  ```
  > 保留官方 `xdg-desktop-portal 1.22.1` 时，其上游 [`action_invoked_cb`](https://github.com/flatpak/xdg-desktop-portal/blob/1.22.1/src/notification.c#L1198-L1222) 会广播公共 `Notification.ActionInvoked` 信号而不筛选接收应用；后端仍保持 `(app_id, id)`/revision 隔离并在原生验证中明确标注此上游限制。
- **D-Bus 通知**：基于发布版 `dbus-java-core` 与 `junixsocket` transport 实现 `org.freedesktop.Notifications`（支持 FD 图标、操作回调、DND 过滤与弹窗暂停/恢复队列）。
- **私有输入法（`:ime` + `:fcitx5`）**：绑定原生 `text-input-v3` 会话并严格隔离敏感密码目标；从 [fcitx5/sources.lock.json](fcitx5/sources.lock.json) 编译私有 Fcitx5、libime 与中文引擎到 `fcitx5/build/runtime/{bin,lib,share}`（安装时打包至 `libexec/kons-fcitx5`）。
- **内置 Applets**：
  - **Brightness**（`uk.yurin.kons.shell.BrightnessState`）：会话级软件调光（`0.35..1.0`）与夜览开关，不依赖硬件背光或写入偏好文件。
  - **Screenshot**（`uk.yurin.kons.shell.ScreenshotState`）：直接采集真实帧保存 PNG，`ScreenshotPreferences` 仅持久化 `notifyOnCapture`。
  - **Power**（`power`）：通过 UPower / PowerProfiles / login1 显示电池与功耗模式，并在弹窗卡片中提供 Suspend / Reboot / Power Off 及 `Exit Kons` 二次确认。
  - **Network**（`wifi`）：通过 NetworkManager D-Bus 控制 Wi-Fi 开关、扫描、已保存网络与内联 WPA-PSK 连接，并显示有线状态。
  - **Bluetooth**（`bluetooth`）：通过 BlueZ D-Bus 管理适配器开关、自动扫描与设备配对/连接/电量。
  - **Audio**（`audio`）：通过 `pw-dump -m -N` 与 `wpctl` 管理 PipeWire 输出/输入音量（输出最高 150%）、静音及默认设备切换。
  - **Input method**（`uk.yurin.kons.shell.InputMethod`）：控制中心并排提供引擎切换卡片与 OSK 开关，详细配置位于 Settings → Input methods。
  - **Media**（`media`）：控制 `org.mpris.MediaPlayer2.*` 播放器，内置基于 Ktor 的免登录歌词引擎（BetterLyrics、Unison、LrcLib、KuGou、lrc.red、Paxsenix）与逐字歌词视图；**所有缓存读取与在线查询均严格受 `MediaPreferences.playerWhitelist` 门控**，未授权播放器必须由用户点击一键加入白名单后才会触发网络请求。
  - **Clock**（`clock`）：顶栏可配 12/24 小时制时间与日期显示，展开嵌入 Material 3 `DatePicker`。

---

## 扩展 SDK 与持久化契约

扩展应仅依赖 `:kons-api`，通过 `applet`、`layout`、`launcher`、`wallpaper`、`keybinds` DSL 声明 `AppletSpec` / `LayoutSpec` / `LauncherSpec` / `WallpaperSpec`（构造器与底层实现保持包内可见）。

- `ShellScope` 提供分组能力：`wm`、`applications`、`notifications`、`screenCapture`、`displayEffects`、`inputMethod`、`media`、`system`、`chrome`、`shortcuts` 与 `coroutineScope`。缺少 `LocalShellScope` 宿主时故意快速失败。
- 控制中心网格支持 `grid { preferences -> item(key, span = AppletTileSpan.Half, expandable = true, detail = ...) { ... } }`（或单瓦片简写 `tile(span) { ... }`）；`item` 内接收带 `expanded`、`canExpand`、`toggleExpanded()` 的 `AppletTileScope`。
- `defaultPlacement(...)`、`popoverSize(width, height, wrapHeight)`、`compactLabel { ... }` 与 `preservesEditorFocus()` 用于控制默认启用、浮层尺寸与焦点策略。
- 统一由单一 DataStore（`<XDG_CONFIG_HOME>/kons/state.preferences_pb`）维护，损坏值不隐式覆盖：
  - `settings`（`SettingsState`）、`input-method`（仅存 `oskMode`）、`wallpaper.mesh`、`launcher.<id>`、`applet.config.<appletId>`、`applet.state.<appletId>`（仅含偏好 Applet，无配置 `Unit` Applet 不落盘）、`keybindings`、`portal.global-shortcuts`。
- 矢量图标放在 `kons-shell/composeResources/drawable/`（Material Symbols Rounded 24px），去除 `android:tint` 并替换 `@android:color/white` 等 Android 资源引用。

---

## 测试与隔离验证

例行测试务必取消原生 opt-in 环境变量，避免意外启动真实合成器或外部客户端：

```sh
export JAVA_HOME=/usr/lib/jvm/java-25-openjdk
env -u WLR_BACKENDS -u KONS_SLOT_NATIVE_SMOKE -u KONS_SIZING_CLIENT \
    -u KONS_PORTAL_NATIVE_SMOKE -u KONS_PIPEWIRE_NATIVE_TEST -u KONS_SPA_POD_FIXTURE \
    ./gradlew test
```

专项原生验证（输出分别保留在 `build/native-smoke/applets/`、`build/native-smoke/portals/`、`build/native-smoke/input-method/`）：

- **无头桌面渲染与控制中心烟雾**：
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
  rm -rf "$SMOKE_ROOT"
  ```
- **Portal 端到端与沙箱隔离验收**：
  ```sh
  ./gradlew :kons-shell:installPortal -PportalPrefix="$PWD/build/portal-install"
  ./tools/portal-smoke.sh --backend=headless --outputs=2 --prefix="$PWD/build/portal-install"
  # Flatpak 沙箱隔离验证：
  ./tools/portal-smoke.sh --backend=headless --outputs=2 --prefix="$PWD/build/portal-install" --sandbox
  ```
- **私有输入法端到端验收**：
  ```sh
  JAVA_HOME=/usr/lib/jvm/java-25-openjdk python3 tools/ime-smoke.py --backend=headless --outputs=2
  ```
