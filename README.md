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
WLR_BACKENDS=wayland WLR_RENDERER=gles2 ./gradlew :kons:run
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
| `Mod+←↑→↓` / `Mod+H J K L` | 按当前布局的几何把焦点移到该方向的相邻窗口 |
| `Mod+Shift+←↑→↓` / `Mod+Shift+H J K L` | 平铺布局中与该方向的相邻窗口交换位置；Float 中移动 64dp |
| `Mod+1…6` / `Mod+Shift+1…6` | 切换到第 N 个工作区 / 把焦点窗口送到第 N 个工作区 |
| `Mod+Space` / `Mod+Shift+N` | 在当前工作区的 layout 中抬起 / 收起 launcher |
| `Mod+W` / `Mod+Tab` / `Mod+Esc` | 开关左侧窗口列表 / 开关顶部栏展开的 sheet / 关闭所有抽屉 |
| `Mod+,` / `Mod+.` | 上一个 / 下一个布局 |
| `Mod+F` / `Mod+M` / `Mod+N` / `Mod+Q` | 全屏 / 最大化 / 最小化 / 关闭焦点窗口 |

Alt 组合会覆盖客户端自己的 Alt 快捷键（例如菜单助记键、浏览器的 Alt+←）。在 KWin 等宿主中嵌套运行时，宿主可能先截获 `Alt+Tab`，请改用 `Super+Tab` 或在宿主中解除该绑定。

平铺布局重新放置窗口时，窗口位置以弹簧动画（约 220ms）滑到新槽位；尺寸立即生效，因此客户端只收到一次 configure。Float 布局不做动画，拖动始终跟随指针。焦点迁移由当前布局描述（Main/Sub 的主/栈分界、BSP 的分割轴、Grid 的行列），并在屏幕边缘短暂显示方向提示。

### 外壳

- 顶部栏（常驻 44dp）：左侧一个启动器按钮，右侧是「Settings 允许显示在 topbar」的 applet 紧凑徽章。在栏上向下拖动会 crossfade 到工作区 sheet：工作区 Carousel（每张卡片是该工作区布局的示意图，槽位里是实时缩略图、applet 与 launcher 图标）、布局 Segmented buttons、布局参数与窗口间隙；sheet 顶部有下滑把手与「退出合成器」。把窗口拖到顶边会自动展开 sheet 作为拖放目标，拖动结束后自动收起。
- 左侧抽屉：全局窗口列表（实时缩略图，角标为所在工作区编号）。
- 右侧抽屉：两栏。**Settings** 管主题、调色板、壁纸、窗口间隙、退出，以及**每个 applet 的启用与是否进 topbar**；**Applets** 列出启用的 applet 本体（full 视图）与其在当前工作区 layout 中的放置开关。
- launcher 是特殊表面而不是 applet：`Mod+Shift+N`（或 `Mod+Space`）在当前工作区 layout 末尾抬起一个 launcher slot，里面是应用浏览器；选中应用后该 slot 变成启动占位，客户端 map 时原地被窗口取代并聚焦；启动失败或 15 秒内没有窗口则保留原因，可关闭。再按一次快捷键收起。
- 布局中的 applet：与窗口共用同一条 slot 列表，一起参与平铺；单元带与窗口相同的边框，标题栏可上下拖动与相邻 slot 换位，点标题栏打开右侧 Applets 栏。
- 拖动：把窗口行向上拖到屏幕顶边会自动展开顶部 sheet，放到工作区卡片上即移动；在窗口把手上拖动时，指针到达屏幕最顶部 10dp 也会切换为同样的移动到工作区手势。
- 窗口菜单：最小化 / 最大化 / 全屏为 M3 Button group（后两者是切换按钮，显示当前状态）。
- Niri：列宽按「N 列加 N−1 个间隙正好填满视口」计算；聚焦已完整可见的列时不滚动，否则只滚动到刚好露出该列；不会滚过末尾留下空白；新窗口作为新列插在焦点列右侧。

### Settings、Applet 与持久化

Applet 的形态与 `Layout` 平行（`kons/src/uk/yurin/kons/shell/Applet.kt`）：一个 `@Serializable sealed interface Applet`，嵌套 `data class` 变体各自持有参数；`AppletKind` 提供 `label`/`create()`/`icon`；`Applet.FullView`/`CompactView`（`AppletViews.kt`）是唯一的 `when (this)` 渲染入口。当前 applet 只有 Brightness（level + night light）；主题/壁纸/调色板属于 `SettingsState`，不是 applet。每个 applet 的 `AppletConfig(enabled, inTopbar)` 由 Settings 拥有：禁用会同时移除 layout slot 与 topbar 徽章。

状态存放在一个 Preferences DataStore（`<XDG_CONFIG_HOME>/kons/state.preferences_pb`）：

- `settings` → `SettingsState`；
- `applet.<全限定类名>` → 多态 JSON（判别键 `class`，值为类的全限定名，没有任何 `@SerialName` 覆盖）；
- `applet.config.<AppletKind.name>` → `AppletConfig`。

读取以 payload 为准（类改名仍按旧键加载），未知类与坏数据被跳过；未知枚举名回退到默认值（`PaletteStyle` → TonalSpot，`WallpaperKind` → Aurora），兼容不同版本写下的文件。日后插件化只需注册 `SerializersModule`，不需要迁移数据。

图标来自 [Material Symbols](https://m3.material.io/styles/icons)（Rounded，24px），以 Android vector drawable 形式放在 `kons/composeResources/drawable`，通过 [Compose Multiplatform resources](https://kotlinlang.org/docs/multiplatform/compose-multiplatform-resources.html) 生成 `uk.yurin.kons.resources.Res.drawable.*` 访问器。新增图标时从 `google/material-design-icons` 的 `symbols/android/<name>/materialsymbolsrounded/<name>_24px.xml` 取文件，去掉 `android:tint` 并把 `@android:color/white` 改为具体颜色（该库不支持 Android 资源引用；`Icon` 会按内容色重新着色）。

### 应用启动器与图标

启动器按 freedesktop 规范读取 `.desktop` 文件（`kons/src/uk/yurin/kons/apps`）：

- 扫描 `$XDG_DATA_HOME/applications` 与每个 `$XDG_DATA_DIRS/applications`（递归）；ID 为相对路径把 `/` 换成 `-`，高优先级目录的同名条目胜出，`Hidden=true` 会屏蔽低优先级的同名条目。只读 `[Desktop Entry]` 组（`[Desktop Action …]` 忽略）。
- 过滤 `Type=Application`、`NoDisplay`、`Hidden`、`OnlyShowIn`/`NotShowIn`（当前桌面为 `Kons`）与 `TryExec`；`Name`/`GenericName`/`Comment`/`Keywords` 按 `LC_ALL`/`LC_MESSAGES`/`LANG` 本地化。
- `Exec` 按规范的分词与字段码展开（`%f %F %u %U` 等移除、`%i` → `--icon`、`%c`、`%k`、`%%`）；`Terminal=true` 用 `$TERMINAL -e` 或已知终端包装；`Path` 作为工作目录。
- 启动时覆盖 `WAYLAND_DISPLAY` 并**移除 `DISPLAY`**：Kons 不提供 X server，否则 X11 客户端会开到宿主桌面上。启动后 1.5 秒内非零退出视为失败，失败原因取该进程的输出并显示在 layout 中的 launcher applet；仍在运行的进程由后台线程排空输出，不会因管道写满而阻塞。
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

`kons` 拥有 xdg 角色、seat、设备、焦点、capture 和请求策略，直接使用 Compose 已有的 `pointerInput`、`onKeyEvent`、`onFocusChanged` 和 `onGloballyPositioned` 等 Modifier API。`kons-base` 不向客户端发送输入，也不根据窗口大小自行发 xdg configure。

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
- `kons-base/src/uk/yurin/kons/runtime`：通用 Compose scene 宿主及渲染服务；通过 `ComposeHostCallbacks` 接入应用的事件循环。
- `kons-base/src/uk/yurin/kons/window`：`WindowSlot`/`WindowHandle`、客户区渲染、命中几何、WM 呈现参数及纯 UI Scaffold。
- `kons/src/uk/yurin/kons`：xdg 角色管理、seat/键鼠/触摸路由、交互 Modifier、拖放图标和 native 生命周期。
- `kons/src/uk/yurin/kons/shell/Applet.kt`、`ShellStateStore.kt`、`AppletHost.kt`、`AppletViews.kt`、`LauncherApplet.kt`：applet 与设置模型、DataStore 多态持久化、活动状态、唯一渲染入口，以及作为特殊 slot 的 launcher。
- `kons/src/uk/yurin/kons/apps`：`.desktop` 解析与扫描、icon theme 查找、SVG 兼容处理、进程启动与固定项持久化；不依赖 Compose 状态，可独立测试。
- `kons/src/App.kt`：实际的窗口排列及装饰策略。

## 使用真实应用

嵌套启动 Kons 后，可让独立 Firefox 实例连接日志中的新显示名：

```sh
MOZ_ENABLE_WAYLAND=1 WAYLAND_DISPLAY=<Kons 的显示名> firefox --no-remote --new-instance
```

使用独立 Firefox 配置，避免复用已运行的浏览器实例或锁定中的配置目录。项目不附带专用外部集成验证环境；默认 `test` 不启动 compositor 或外部客户端。
