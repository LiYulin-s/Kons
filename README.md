# Kons

Linux/JVM Wayland compositor，使用 Compose 管理布局，Java FFM 直接调用 wlroots，Skia 在 wlroots 的 EGL/GLES 上绘制。没有 AWT 窗口，也没有用于调用 wlroots 的 C shim。

## 构建

目标环境：Linux x86_64、JDK 25、wlroots 0.21 系列开发包。FFM 根据本机头文件生成；没有额外的版本预检或 ABI 校验任务。运行时库与生成时头文件的兼容性由使用者负责。

需要 C/C++ 编译器、CMake、Ninja、pkg-config、curl，以及 wlroots、Wayland、wayland-protocols、EGL/GLES、xkbcommon、pixman、fontconfig、X11、dbus-1 的开发包。X11 是当前 Skia/JNI 的链接依赖，不是 compositor 窗口后端。

```sh
export JAVA_HOME="$(./tools/bootstrap-jdk.sh)"
./gradlew build
```

Gradle 从源码构建 `:skiko`，包括 JNI 共享库，并将其打入 JAR。首次构建下载固定且校验 SHA-256 的 Skia SDK；不经过 `publishToMavenLocal`，也不使用上游 AWT runtime。

FFM 由 `wlroots` 的 jextract Gradle 插件生成到构建目录：

使用 [`de.infolektuell.jextract`](https://plugins.gradle.org/plugin/de.infolektuell.jextract) 管理工具链、下载和缓存。项目只声明 Gradle 插件版本及 Java toolchain，不另行固定 jextract 二进制版本/hash，也不自行下载、解压或安装它。

```sh
./gradlew :wlroots:generateWlrootsBindings
```

生成输入属于 `wlroots`：`src/main/c/wlroots.h` 声明头文件集合，`src/main/c/jextract.args` 声明生成符号和系统库。没有根目录 `tools/ffm` 或独立 ABI 校验工具。

`wlroots` 可独立消费，不依赖 Skia 或 Compose；应用可直接使用其中的 wlroots/Wayland API。`skiko` 从源码构建渲染实现，不是下载后打补丁的工具目录。

## 运行

在已有 Wayland 会话中嵌套运行，不接管当前桌面的 DRM 设备：

```sh
WLR_BACKENDS=wayland WLR_RENDERER=gles2 ./gradlew :kons-shell:run
```

启动日志打印新建的 `WAYLAND_DISPLAY`。在另一个终端保留同一个 `XDG_RUNTIME_DIR`，用这个显示名启动客户端；不要把父 compositor 的显示名当作 Kons 的显示名。

```sh
WAYLAND_DISPLAY=<启动日志中的名称> your-wayland-client
```

无窗口的原生运行使用 `WLR_BACKENDS=headless WLR_HEADLESS_OUTPUTS=2 WLR_RENDERER=gles2`。真正的 DRM 会话需要可用的 DRM 设备、seat/logind 权限和相应 VT；不要在现有桌面中强占 DRM master。

### 快捷键

`Mod` 为 Super **或** Alt（两者等价）；按住 Ctrl 时所有绑定失效。绑定在 Compose 和客户端之前处理，被匹配的按键（包括松开）不会发给客户端；原生键盘 grab 优先于绑定。

| 按键 | 动作 |
|---|---|
| `Mod+←↑→↓` / `Mod+H J K L` | 按当前布局的几何把焦点移到该方向的相邻 slot（窗口、applet 或 launcher） |
| `Mod+Shift+←↑→↓` / `Mod+Shift+H J K L` | 平铺布局中与该方向的相邻 slot 交换位置 |
| `Mod+1…6` / `Mod+Shift+1…6` | 切换到第 N 个工作区（带方向过渡动画与工作区 OSD 提示） / 把焦点 slot 送到第 N 个工作区 |
| `Mod+Space` / `Mod+Shift+N` | 在当前工作区的 layout 中抬起 / 收起 launcher |
| `Mod+W` / `Mod+Tab` / `Mod+C` / `Mod+Esc` | 开关左侧窗口列表 / 开关顶部工作区 sheet / 打开通知首段或直接关闭通知面板 / 关闭所有面板 |
| `Mod+/` | 打开 / 关闭全量快捷键速查面板（Shortcut Cheat Sheet） |
| `Mod+,` / `Mod+.` | 上一个 / 下一个布局（Main/Sub、BSP、Niri、Grid 循环） |
| `Mod+-` / `Mod+=` / `Mod+\` / `Mod+[` / `Mod+]` | 当前工作区活跃布局参数调整（Main/Sub 主区域比例与分割方向、BSP 初始分割轴、Niri 列宽与横向滚动） |
| `BrightnessUp` / `BrightnessDown` / `Mod+B` | 调整软件亮度 / 开关夜览（快捷键仅在 Brightness applet 启用时触发；禁用控件不清除显示效果） |
| `PrintScreen` | 截取当前合成器桌面保存为 PNG 并发送完成通知（当 Screenshot applet 启用时生效） |
| `Mod+F` / `Mod+M` / `Mod+N` / `Mod+Q` | 全屏 / 最大化焦点 slot；最小化焦点窗口；关闭焦点 slot |

Alt 组合会覆盖客户端自己的 Alt 快捷键（例如菜单助记键、浏览器的 Alt+←）。在 KWin 等宿主中嵌套运行时，宿主可能先截获 `Alt+Tab`，请改用 `Super+Tab` 或在宿主中解除该绑定。

Settings 面板的 **Keyboard shortcuts** 分区按 Focus movement / Slot actions / Workspaces / Launcher & drawers / Layouts 分组，每个动作显示为可展开的 tonal 行：未展开时用 chord token 预览（无绑定显示 Disabled），展开后每个 chord 是独立卡片，Ctrl/Alt/Super/Shift 为可选中的 chip，键位用 AssistChip 选择；Apply 后立即生效并保存到同一个 DataStore 的 `keybindings` 项，重启后保留。无需按键录制。默认的 `Mod` 仍展开为 Super、Alt 与 Super+Alt 三种精确组合；自定义绑定可以不带修饰键，但这会覆盖客户端与 shell 文本输入。跨动作冲突、非法键或损坏的存储值会被拒绝或回退到默认，并在该分区以 error container 显示原因。原有动作 ID 保持不变，已有自定义绑定继续生效。

所有工作区内容都绑定到会话内不复用的 `SlotId`；内容替换不改变 slot 的身份、顺序、焦点或展示模式。焦点是当前工作区上的不变量：只要还有可用 slot（窗口已映射且未最小化，或 applet/launcher），焦点就落在其中一个；关闭、最小化、移走或取消映射焦点 slot 后，焦点按原索引顺延到相邻可用 slot（没有后继取最后一个），空工作区才没有焦点，且这种迁移同样把键盘焦点交给新的焦点 slot。`SlotSurface` 只接受身份、几何/可见性和不透明内容版本：进场统一为 220ms 的透明度、0.90→1 缩放和 8dp 上移（工作区切换时叠加方向性水平滑入），退场与内容替换统一为 180ms（工作区切换时旧工作区保留不可变 Skia Picture 快照并沿切换方向滑出淡出，同时屏幕顶部显示目标工作区编号、名称、布局与槽位数的 OSD 胶囊提示）；平铺位置以同一弹簧滑动，尺寸变化从当前可见矩形连续形变。旧画面保留为不可变 Skia Picture 显示列表，不保留交互树，也不为动画重复挂载原生窗口。客户端仍在第一帧收到最终 configure；绘制变换与输入坐标一致。焦点迁移及 Niri 滚动按混合 slot 的几何和顺序计算。

### 外壳

- 顶部栏（常驻 44dp）：左侧启动器按钮，右侧为 applet 紧凑徽章、快捷键按钮和最右侧通知入口。最右 64×44dp 区域专用于通知下拉；其余区域向下拖动或点展开箭头打开工作区 sheet，手势归属由按下位置固定。同一个工作区 surface 以 Material Expressive spatial spring 连续改变位置、尺寸和圆角；颜色与透明度使用独立 effects spring。展开宽 `min(860dp, W-48dp)`（W<600dp 时留 8dp 边距），高受输出限制。工作区编号与展开卡片保持同一份内容，显示实时缩略图及 applet/launcher 图标；还提供新建工作区、布局选择及参数。窗口拖到顶边仍优先展开工作区拖放目标，拖动结束自动收起。
- 打开抽屉（不是拖窗口触发的）会把焦点放到当前工作区卡片：`←/→` 只在编号间移动，`Enter` 激活并收起，指针点击只激活不收起；`Tab` 依次访问卡片、删除、新建、布局与参数，`Esc` 关闭。窄输出下 applet 徽章只显示图标（保留可访问名称），工作区条占满剩余宽度并可横向滚动。
- 点击 applet 紧凑徽章就地在其下缘打开浮层（宽 `min(280dp, W-16dp)`，高 `min(280dp, 下方可用高度-8dp)`，右对齐 chip 并留边距），不会打开通知面板；浮层里的控件直接改共享 applet 状态。再点同一徽章、点浮层外、按 `Esc`、禁用该徽章、打开任一面板或 launcher、开始拖动窗口、进入全屏都会清空选择。浮层只在收起态存在，且不是常驻的全屏透明拦截层。
- 左侧抽屉从屏幕边缘的 5×64dp 把手连续长成同一个 surface，展开宽 336dp、四周留 12dp，受输出尺寸限制，不挤占 workspace。12dp 边缘区域支持点击或向内拖动 32dp 开启；面板内侧 grip 支持点击或向外拖动关闭。关闭意图立即禁用内部操作，边缘入口在收起完成后恢复；进行中的窗口拖动仍能交接至顶部工作区。
- 左侧抽屉显示全局窗口列表与已启用 applet 画廊。画廊点击在当前工作区新增实例，也可拖到顶部工作区卡片放置。
- 右上角通知面板为 `Closed → Notifications → Controls` 两段下拉：右侧留 12dp，顶部位于顶栏下方 8dp，宽 `min(376dp, W-24dp)`；可用高度 `A=max(0dp,H-64dp)`，首段高 `min(420dp,0.65A)`，完整态高 A。顶栏触发区、标题空白区和底部 grip 共用一个 anchored state；下拉只改变高度，不横移或缩放文字。关闭完成后无面板或右边缘透明入口，scrim 不覆盖顶栏；拖动和退场时内部控件不接受操作或焦点。
- 首段以通知历史为主，48dp 紧凑行包含唯一勿扰开关、按 drawer 顺序排列的前两个 applet 入口和展开按钮。Applet 入口只展开完整控件，不代替插件执行截图或夜灯动作；完整 QS 保留 tile span、亮度 slider 与无 tile 插件的 full 卡片，最多展开一个详情。两段共用同一通知列表与滚动区域，各自保存滚动位置，滚轮不会改变面板阶段。小输出通过内容滚动访问控件；没有通知 host 时仍保留顶栏入口和 applet 控件。
- 通知图标、关闭态 `Mod+C` 和普通 Right 导航始终清空旧设置路径并打开 Notifications；齿轮与 Configure/快捷键设置直达打开 Controls 中的对应设置页，设置页不吸附到半高。普通 `Esc` 按「详情 → 设置返回 → Controls → Notifications → Closed」处理；Close、scrim、已打开时 `Mod+C`、`Mod+Esc` 一次关闭。打开其他面板、popover、launcher 或进入全屏会取消通知手势/动画目标；仅在稳定可交互的通知根页标记已读，短暂下拉取消和设置直达不标记。
- 外壳使用动态 Material 3 Expressive 主题，保留用户 paletteStyle。展开抽屉和工作区 applet 底板用 surfaceContainerLow，普通卡组用 surfaceContainer，popover/截图结果用 surfaceContainerHigh；primary/onPrimary 表示主要操作与开启状态，secondaryContainer/onSecondaryContainer 表示选择。只有外层抽屉保留透明度设置，内部容器与 accent 不通过透明混色制造层级。
- D-Bus 桌面通知服务：基于 [`sdbus-kotlin`](https://github.com/Monkopedia/sdbus-kotlin) 实现 `org.freedesktop.Notifications`（`/org/freedesktop/Notifications`），支持 `GetCapabilities`、`Notify`、`CloseNotification`、`GetServerInformation` 方法及 `NotificationClosed`、`ActionInvoked` 信号。新通知在右上角弹出浮动 Toast 卡片（自动超时收起，支持勿扰模式过滤非紧急通知与点击 Action），并在顶栏显示未读角标、在通知面板保留历史。面板可见期间暂停绘制 toast，不清空或 dismiss `activePopups`；关闭后未过期的 popup 恢复展示。
- launcher 是 Android Material 3 App Drawer 风格的应用浏览内容，不是窗口装饰或 applet：`Mod+Shift+N`（或 `Mod+Space`）在当前工作区 layout 末尾抬起 launcher slot。顶部采用 M3 SearchBar 胶囊搜索栏（带一键清除查询按钮、拖动把手、关闭与更多操作），支持按 `.desktop` 分类（Internet、Development、Media、Graphics、Office、System、Utilities、Games）横向 FilterChip 筛选；下方分区展示 Pinned 常用应用卡片座与 All Apps 网格/列表，并为所有应用图标提供统一的圆角自适应底座。选中应用后只切换该 slot 的内容；客户端 map 时继续以同一 SlotId 原地替换。
- 快捷键速查与菜单内联提示：可通过 `Mod+/`、顶栏键盘图标或右侧控制中心键盘图标呼出全量分组速查模态框（`ShortcutCheatSheetModal`，实时反映用户自定义绑定）；窗口菜单与 Slot 操作菜单内联显示对应动作的当前快捷键角标。
- 布局中的 applet：与窗口、launcher 共用 slot 列表、外框与呈现效果，但保留自己的图标/标题栏、Configure、Remove 和更多操作，不套窗口浮动装饰。同一 kind 可跨工作区并在同一工作区放置多个实例；标题或 Configure 打开 Settings 的 Applets & Placement 页，拖动标题调用公共 slot 拖动流程，内部控件继续操作共享 applet 状态。
- 拖动：窗口把手、applet 标题、launcher 搜索行应用图标及启动状态页应用身份区共用一套 root 坐标手势。平铺时沿主导轴累计 48dp 与相邻 slot 交换；向上进入输出最顶部 10dp 后交接到工作区拖放。窗口列表行与 applet 画廊也可拖到工作区卡片；画廊表示新建内容，已有实例始终携带 SlotId。
- 全屏和最大化是所有 slot 的公共行为：最大化占满普通工作区 viewport，保留 TopBar 和间隙；全屏占满输出，隐藏 TopBar、左侧抽屉、通知面板及外框阴影/边框。普通面板入口先退出当前全屏，拖动打开的工作区 sheet 则临时叠加且不改变全屏几何。窗口菜单仍使用 M3 Button group；launcher/applet 的更多菜单调用同一套最大化、全屏和工作区移动命令。最小化与 Wayland configure 由窗口适配层负责。
- Niri：列宽按「N 列加 N−1 个间隙正好填满视口」计算；聚焦已完整可见的列时不滚动，否则只滚动到刚好露出该列；不会滚过末尾留下空白；新窗口作为新列插在焦点列右侧。

`KONS_SHELL_PREVIEW=notifications` 预览通知首段；`applets` / `brightness` 保留完整 Controls，`settings` 保留完整 Settings。`NotificationShadeTest` 覆盖真实共享手势、焦点、滚动与导航，并将 360×360 / 900×760 离屏图像写入 `build/offscreen-smoke/notifications/`。已有原生 `AppletModelTest.liveWlrootsGraphicsCaptureDesktopDoesNotCrash` 在显式 headless/Wayland 后端下检查按住指针时的中间高度、两段吸附、原生滚轮、截图及 light/dark × 透明/不透明矩阵；图像位于 `build/native-smoke/applets/`，常规测试不启用原生场景。

### SDK、运行态与偏好

扩展必须依赖 `kons-api`，通过 `applet`、`layout`、`launcher`、`wallpaper` DSL 创建 final `AppletSpec` / `LayoutSpec` / `LauncherSpec` / `WallpaperSpec`；Spec 与 Builder 构造器不对外开放。

- 单个 `ShellScope` 按能力分为 `wm`、`applications`、`notifications`、`screenCapture`、`displayEffects`、`chrome`、`shortcuts`，另有会话 `coroutineScope`。`LocalShellScope` 缺宿主时报错，没有静默空实现。窗口只以 `WindowSummary` / `WindowId` 暴露；`focusWindow` 请求 WM 激活，真正 native focus 仍等到已放置帧确认，`closeWindow` 仅请求客户端关闭。
- 无偏好 Applet 使用 `applet(label, id?) { compact { preferences, modifier -> ... }; full { preferences, modifier -> ... } }`，类型是 `AppletSpec<Unit>`，不申请 serializer 或存储项；临时 UI 状态直接 `remember`。有偏好入口额外提供 `serializer` 与 `defaultPreferences`（或使用 reified 重载）。视图和可选配置器共享 `ComponentPreferences<C>`；只有显式 `preferences.update { ... }` 才规范化并保存。未声明配置器时只显示宿主的启用、放置、排序设置，不用 full 面板替代配置器。
- Applet 可选声明 `tile(span = AppletTileSpan.Half) { preferences, modifier, onExpand -> ... }`；`Full` 用于亮度等宽控件。Tile 与 compact/full/configurator 共用偏好和 ShellScope，`onExpand` 由控制中心打开 full 详情，不能触发 tile 主动作。未声明 tile 的 applet 在控制中心仍显示 full 卡片。`AppletSpec.hasTile`/`tileSpan` 描述支持情况，`AppletHost.RenderTile` 负责绑定；对无 renderer 的 `TileView` 调用显式失败，宿主须先检查 hasTile。SDK 不依赖 Material3，具体视觉留给实现方。
- Applet 省略 `id` 时严格使用 DSL block 定义类的包名；空包必须显式指定 ID。同一包内有多个定义时使用不同的 package-qualified ID。宿主拒绝重复 ID，不按 label 猜测数据归属。内置 ID 固定为 `uk.yurin.kons.shell.BrightnessState` 与 `uk.yurin.kons.shell.ScreenshotState`，这些是存储协议标识，不是仍然存在的状态类。
- 没有通用 Applet overlay 注册接口。`DisplayEffectsHost` 每会话启动为亮度 `1`、夜览关闭，亮度限制为 `0.35..1`；场景只挂一份软件 dim/warm 层。禁用、移除 Brightness applet 或关闭抽屉/popover 都不改变效果。它不是硬件背光或 gamma 控制，也不读写偏好文件。
- Screenshot 的偏好只有 `ScreenshotPreferences.notifyOnCapture`。最新 PNG、预览和捕获状态属于 `ScreenCaptureHost` 的会话运行态；截图及 PrintScreen 不保存 Applet 偏好，捕获完成不会覆盖过程中修改的通知开关。历史 payload 的路径/时间字段被忽略，通知偏好保留。
- 布局 DSL 继续声明几何测量、焦点过渡、滚动与配置器；执行测量的 `LayoutSpec.Content` 是 `kons-lib` 的宿主扩展。Launcher 显式接收每个实例的 `LauncherContext`，选择应用仍交给该 slot 的启动协调器，不把实例回调塞入全局 scope。
- 快捷键动作统一为 `suspend ShellScope.() -> Unit`，由宿主会话执行。需要配置时在外层 `keybinds { preferences -> ... }` 捕获 live handle；布局捕获 `LayoutStateController`。目录包含核心、所有注册 Applet/布局及选中的 Launcher/Wallpaper，匹配使用显式 activation context；禁用 Applet 立即停止新触发。布局命令固定绑定 workspace identity 与 layout kind，挂起期间切换目标会取消后续访问，不写入另一个工作区。

`kons-lib` 的 `PreferenceStore` / `PreferenceKey<T>` 共用一份 Preferences DataStore（`<XDG_CONFIG_HOME>/kons/state.preferences_pb`）；Shell 只组合产品设置：

- `settings` → `SettingsState`；
- `wallpaper.<id>`、`launcher.<id>` → 壁纸与启动器偏好，保留既有键和值格式；
- `applet.state.<appletId>` → 仅有配置 Applet 的偏好 payload；无配置 Applet 不加载或创建此项，历史亮度项不读取也不主动删除；
- `applet.config.<appletId>` → `AppletPlacementConfig`（enabled、inTopbar、inDrawer、order）；
- `keybindings` → 完整动作 ID 到 chord 列表的 JSON；缺失动作用默认值，空列表禁用。

读取不隐式重写文件；格式错误回退到默认值但保留坏数据。放置与偏好是两个独立契约，同一 Applet 的多个面板读取同一个已加载偏好 handle。

图标来自 [Material Symbols](https://m3.material.io/styles/icons)（Rounded，24px），以 Android vector drawable 形式放在 `kons-shell/composeResources/drawable`，通过 [Compose Multiplatform resources](https://kotlinlang.org/docs/multiplatform/compose-multiplatform-resources.html) 生成 `uk.yurin.kons.resources.Res.drawable.*` 访问器。新增图标时从 `google/material-design-icons` 的 `symbols/android/<name>/materialsymbolsrounded/<name>_24px.xml` 取文件，去掉 `android:tint` 并把 `@android:color/white` 改为具体颜色（该库不支持 Android 资源引用；`Icon` 会按内容色重新着色）。

### 应用启动器与图标

启动器按 freedesktop 规范读取 `.desktop` 文件（`kons-lib/src/uk/yurin/kons/apps`）；这些解析、目录、图标与启动能力不依赖 shell，其他消费方可直接使用：

Shell 用单个 `ApplicationRepository` 持有应用快照、固定项和图标缓存：首次启动扫描一次，之后监听应用/图标目录变化并在后台刷新，打开或关闭 Launcher、Settings 不再触发全量重扫。固定项仍存于 `$XDG_CONFIG_HOME/kons/pinned-apps`；刷新失败保留上一份可用快照并在 Launcher 中显示原因。

- 扫描 `$XDG_DATA_HOME/applications` 与每个 `$XDG_DATA_DIRS/applications`（递归）；ID 为相对路径把 `/` 换成 `-`，高优先级目录的同名条目胜出，`Hidden=true` 会屏蔽低优先级的同名条目。只读 `[Desktop Entry]` 组（`[Desktop Action …]` 忽略）。
- 过滤 `Type=Application`、`NoDisplay`、`Hidden`、`OnlyShowIn`/`NotShowIn`（当前桌面为 `Kons`）与 `TryExec`；`Name`/`GenericName`/`Comment`/`Keywords` 按 `LC_ALL`/`LC_MESSAGES`/`LANG` 本地化。
- `Exec` 按规范的分词与字段码展开（`%f %F %u %U` 等移除、`%i` → `--icon`、`%c`、`%k`、`%%`）；`Terminal=true` 用 `$TERMINAL -e` 或已知终端包装；`Path` 作为工作目录。
- 启动器接受调用方的环境回调：shell 在其中覆盖 `WAYLAND_DISPLAY` 并**移除 `DISPLAY`**（Kons 不提供 X server，否则 X11 客户端会开到宿主桌面上）；其他消费方默认继承自己的环境。启动后 1.5 秒内非零退出视为失败，失败原因取该进程的输出并显示在 layout 中的 launcher applet；仍在运行的进程由后台线程排空输出，不会因管道写满而阻塞。
- 固定项保存在 `$XDG_CONFIG_HOME/kons/pinned-apps`（每行一个 desktop ID，保持顺序）；文件不存在时按角色（浏览器、终端、文件、编辑器、播放器）各取一个已安装项作为默认。应用被卸载后其 ID 仍保留，重装后自动恢复。
- 图标按 Icon Theme 规范查找：`KONS_ICON_THEME` → KDE `kdeglobals [Icons] Theme` → GTK `gtk-icon-theme-name` → KDE 默认 `breeze` → `hicolor`，再走 `Inherits` 链与未主题化目录；按 `Size`/`Scale`/`Type`(Fixed/Scalable/Threshold) 匹配，找不到精确尺寸时取最近尺寸。PNG 直接解码，SVG 用 Skia 的 SVG 模块按目标尺寸栅格化。目录列表按主题缓存，所以 85 个应用的图标解析与渲染各约 0.1–0.4 秒。
- Skia 的 SVG 模块不实现 CSS 选择器，并且拒绝省略分隔符的变换数字，Breeze 与部分厂商图标因此会变黑或不显示。`SvgCompat` 在渲染前内联 `.class{…}` 规则到 `style`（内联样式仍优先）并重新分隔变换数字；测试覆盖这两类真实图标写法。

## 布局与窗口

入口为 WM 的 `runCompose { ... }`，不向内容传另一套窗口状态。布局观察 `LocalWindows.current` 的 `StateFlow<List<WindowSlot>>`（按创建顺序，只在 map/unmap/destroy 时重发）；slot 直接暴露 `title`、`decoration`、`isFocused`、`requestClose()`、`requestFocus()` 和客户区可观察渲染数据，`slot(modifier, state, onRequest)` 只负责呈现。原生客户端状态仍由 `wlroots` 提供，二者不是同一个状态对象。

- 平铺、浮动、位置、层叠、旋转、缩放、裁剪和 fullscreen 的布局都由调用方的 `Layout` / `Modifier` 决定。
- `WindowConfiguration` 的 maximized/fullscreen/resizing 只声明发给客户端的 xdg 状态，不改变布局。
- `WindowRequest` 把客户端及装饰发出的移动、缩放、最大化、全屏和最小化请求交给调用方；库不存储浮动位置，也不自动置顶。
- `windowSlot(WindowHandle)` 由 `kons-base` 提供；返回的 `WindowSlot` 委托窗口元数据并接受布局 `Modifier`。窗口只绘制客户区、处理约束和输入区域命中几何，不处理 xdg、seat、焦点或 configure。
- `WindowState` 只包含 `sampling` 与 `configuration`，不包含装饰 slot 或回调。`onRequest: WindowRequestHandler?` 是独立事件汇，接收移动、缩放、最大化、全屏和最小化意图；WM 通过传入的 `Modifier` 接收 pointer/key、焦点和坐标变化，再决定 seat 转发与协议请求。
- `DecoratedWindowScaffold` 是普通 UI 布局工具：接收自己的 `Modifier`、`topBar` 等内容，向 body 提供 `PaddingValues`；不接收窗口 ID、原生对象或 WindowState。装饰始终在窗口闭包外组合。
- WM 决定是否应用装饰、如何处理 fullscreen/maximized，以及何时发送 configure。客户区、popup 和 subsurface 始终按原生 logical size 和偏移绘制；新 buffer 提交前不会自动缩放或居中，可能暂时伸出布局 frame。调用方显式的 Compose 变换和裁剪仍有效。
- `WindowPreview(window, modifier)` 是只读的缩放镜像：按 committed geometry 等比适配并裁剪，不挂接 presentation，因此不能获得焦点、不接收输入、不发送 configure，同一窗口可有任意多个预览。`sampling` 必须与该窗口的实际呈现一致（默认 `Copy`）：纹理缓存每个 surface 只保留一项，混用 Copy/Borrow 会在每次绘制时重建纹理。不要为了缩略图第二次调用 `slot(...)`：一个窗口同时只能有一个 presentation。
 
Window 的有界测量填满父约束与客户端 min/max 提示的交集；无界轴使用有限的 committed geometry 自然尺寸。`min=0` / `max=0` 分别表示没有下限/上限，单位不再乘 density。空交集、非法 hints 和 Compose 无法表示的尺寸明确抛出测量契约异常，不把 minimum 压回父上限。零面积不测量 surface 子节点。四个 intrinsic 查询返回客户端 minimum 或受 hints 限制的自然尺寸，不读取 surface input regions；`maxIntrinsic` 不是协议硬上限。普通 Row/Column、weight 和 size modifier 仍必须给出兼容约束。

默认路径把客户端纹理复制到 compositor 拥有的 GPU 缓冲区，不读回 CPU。`WindowState.sampling = TextureSampling.Borrow` 允许借用支持的 DMA-BUF / `GL_TEXTURE_2D`；不支持的格式、SHM 和 external texture 仍走 GPU 复制。这里的 Borrow **不是 KMS direct scanout**，也不绕过 Compose 的变换或合成。窗口绘制只有 `WlrootsGraphics.drawSurface` 一个入口。

渲染租约保留 `wlr_client_buffer.base`，其纹理负责底层 DMA-BUF 引用；不会重新锁定已经上传并释放的 SHM 源，避免重复发送 `wl_buffer.release`。

`kons-base` 拥有 xdg 角色、seat、设备、输入 capture、native registry 与 Compose scene/graphics 的直接桥接，保留输入捕获、configure 和释放顺序。`kons-shell` 决定实际窗口布局、交互和焦点策略；`kons-lib` 组合可复用服务与 UI 宿主。

## wlroots 状态接口

- `backend.state`：生命周期、socket、桌面逻辑范围及失败信息。
- `backend.outputs`、`backend.toplevels`、`backend.inputs`：只读 `StateFlow` 对象库存；成员变化才重建列表，不在每一帧复制整个 WM 状态。
- 每个 output、toplevel、input device，以及 `backend.seat` 各自暴露只读 `state`。窗口标题、geometry、map/unmap、configure/ack/commit、装饰协商，以及 seat 的 capabilities、焦点、grab、selection、drag 都由原生封装维护。标识是 `ToplevelId`、`SurfaceId`、`OutputId`、`InputDeviceId` 值类；尺寸/矩形是 `NativeSize`/`NativeRect`（右/下边界为开区间）。`ToplevelState` 的 `sentConfigureSerial`、`ackedConfigureSerial`、`committedConfigureSerial` 分别表示已发送、已 ack、客户端已提交的 configure。
- `observeState` 是 owner 线程的同步适配接口，注册时立即给出当前值并返回可关闭的订阅。WM 从它派生已映射窗口的 `WindowSlot` 列表；只在 map/unmap/destroy 时更新成员，同一角色的 slot 身份在元数据变化和 remap 后保持不变。
- `StateFlow` 是可合并的当前状态，不是协议事件日志。帧、按键、按钮及携带 serial 的请求仍同步处理；不能等待异步 collector 再应答协议。
- 原生命令在 compositor dispatcher 上执行；跨线程只观察复制后的快照。对象销毁发布终态，但不会因为取消 collector 就销毁原生对象。窗口 `close()` 只请求客户端关闭，客户端真正销毁前仍保留在库存中。

```kotlin
val windows by LocalWindows.current.collectAsState()
Column(Modifier.fillMaxSize()) {
    windows.forEach { window ->
        key(window.id) {
            DecoratedWindowScaffold(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                topBar = {
                    WindowTitleBar(title = window.title, onClose = { window.requestClose() })
                },
            ) { padding ->
                window(Modifier.fillMaxSize().padding(padding))
            }
        }
    }
}
```

上例只展示布局组合。WM 的交互回调直接组合标准 Compose Modifier；没有窗口专用的 Modifier API。需要接收出界 popup/subsurface 子节点事件时，在 `pointerInput` 中设置其已有的 `interceptOutOfBoundsChildEvents = true`。Scaffold 的 slots/内边距遵循 [Compose Scaffold](https://developer.android.com/develop/ui/compose/components/scaffold) 的布局方式。

需要底层协议或输出控制时，仍可通过 `LocalWlroots.current` 使用原生 state/flow API。

## 源码边界

- `wlroots`：`uk.yurin.wlroots` 原生生命周期、输出和 dispatcher，以及 `uk.yurin.wlroots.ffm` / `generated` 的直接 FFM API。不依赖 Skia/Compose。
- `skiko/src/jvmMain`：精简的 JVM Skia 绑定及 JNI。保留 Compose 二进制所需的 `org.jetbrains.skia` / `org.jetbrains.skiko` ABI。
- `skiko/src/wlrootsMain`：`uk.yurin.skiko.wlroots` 的 EGL/Skia 渲染、输出绘制和纹理所有权。
- `kons-api`：扩展 SDK，包括四类组件 DSL、分组能力、偏好 handle、命令/chord、几何契约和不含 native handle 的身份/摘要。直接依赖 Compose runtime/UI、coroutines、serialization core，不依赖 base/lib/shell、DataStore 或 sdbus。根构建仍把 Compose 的 Skiko 坐标替换为本地 renderer，因此解析后的传递依赖仍包含本地 Skiko/wlroots；SDK 源码/API 不拥有 native 实现，不代表整个依赖图无 native。
- `kons-base`：`api(kons-api)`；底层非 Compose 对象与 Compose 的直接桥接。拥有 `runtime`、`input`、native window registry、`WindowSlot`/`WindowHandle`、客户区绘制/输入/坐标，以及 `SkiaAppIconLoader` 与 SVG 栅格化。保留 wlroots/skiko 现有构建。
- `kons-lib`：`api(kons-api)`、`implementation(kons-base)`，不重导出 base。提供 `AppletHost`、`PreferenceStore`、`KeybindHost`/dispatcher、`LayoutHost`、pure-UI `DecoratedWindowScaffold`、应用目录/启动/图标解析组合、通知 D-Bus、截图与软件显示效果。`createAppIconLoader` 组合唯一的 theme resolver 与 base 栅格器。XDG Portal 等桌面协议服务也归此层；目前没有 Portal 实现。
- `kons-shell`：直接依赖 api/base/lib，实现实际 WM。按 `runtime`、`workspace`、`layout`、`presentation`、`window`、`interaction`、`chrome`、`settings`、`applets`、`launcher`、`applications`、`keybind`、`notification`、`appearance`、`ui`、`preview` 分包。`ShellSession` 装配和关闭服务，`ShellBindings` 绑定生命周期效果与输入；`KonsShell` 只组合导航、动作、能力和分层场景。固定项与图标主题选择仍是 shell 策略。
- 入口保持 `runCompose → App → KonsShell`。`workspace/WindowHost.kt` 保留放置帧校验和最终焦点送达；`presentation/SlotSurface.kt` / `SlotAppearance.kt` 不解释窗口/Applet/Launcher 类型。

## 使用真实应用

嵌套启动 Kons 后，可让独立 Firefox 实例连接日志中的新显示名：

```sh
MOZ_ENABLE_WAYLAND=1 WAYLAND_DISPLAY=<Kons 的显示名> firefox --no-remote --new-instance
```

使用独立 Firefox 配置，避免复用已运行的浏览器实例或锁定中的配置目录。项目不附带专用外部集成验证环境；默认 `test` 不启动 compositor 或外部客户端。
