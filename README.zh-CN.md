# Kons

[English](README.md) | 简体中文

Kons 是一个用 Kotlin 编写、运行在 JVM 上的 Linux Wayland 合成器与桌面外壳。桌面界面与窗口布局由 Jetpack Compose 负责，底层通过 Java FFM 直接调用 wlroots 0.21，并由魔改的 Skiko 通过 EGL/GLES 完成渲染。

## 特性

- 多工作区窗口管理，内置全功能 Main/Sub（多主窗、四向摆放与提升主窗）、BSP（Balanced/Dwindle/Spiral 与节点独立比例/切分轴）、Niri（单列宽度预设、列内垂直堆叠 Consume/Expel 与聚焦居中）与可配置 Grid 四种布局
- Material 3 桌面外壳，包含顶栏、工作区切换器、窗口与 Applet 侧栏、通知中心、控制中心、应用启动器与设置页
- 内置音频、蓝牙、亮度与夜览、剪贴板历史（文本与图片缩略图、置顶、搜索、密码提示过滤、退出保活）、时钟日历、输入法、带同步歌词的媒体控制、电源、截图与 Wi-Fi 等常用 Applet
- 原生 `text-input-v3` 输入法支持，自带私有 Fcitx5/libime 运行时与屏幕键盘，并支持 `ext-data-control-v1`、`wlr-data-control-v1` 与 `primary-selection-v1` 剪贴板协议
- 完整桌面集成，包含 D-Bus 通知、内置 `xdg-desktop-portal` 后端与 PipeWire 录屏采集
- 提供扩展 SDK（`:kons-api`）与 JAR 插件系统，支持 X.509 签名验证、信任策略设置与运行时热加载/卸载自定义 Applet、布局、启动器、壁纸与快捷键

## 构建

Kons 面向 Linux x86_64 平台，需要 JDK 27。`:wlroots` 模块会通过 Meson/Ninja 从锁定版本（`wlroots/sources.lock.json`）私有编译 `wlroots 0.21` 并内嵌进 JAR，构建期与运行期均不再依赖系统预装的 `wlroots`。

构建前请先安装所需的原生工具链与开发包：

- 核心构建与 Wayland/图形依赖：C/C++ 编译器、CMake、Meson（`>= 1.3`）、Ninja、`pkg-config`、`curl`、`wayland`（`>= 1.24`）、`wayland-protocols`（`>= 1.48`）、`libdrm`（`>= 2.4.134`）、`libinput`、`seatd`（`libseat`）、`libdisplay-info`、`hwdata`、`EGL`、`GLESv2`、`gbm`、`xkbcommon`（`>= 1.8`）、`pixman`（`>= 0.46`）、`fontconfig`、`X11`（Skiko JNI 链接依赖）、`dbus-1` 与 `PipeWire`（`libpipewire-0.3`、`libspa-0.2`），以及可选的 `libliftoff`
- 私有 Fcitx5 运行时（`:fcitx5`）：`extra-cmake-modules`、`gettext`、`libuv`、`libuuid`、`Boost.Iostreams`、`zstd`、`OpenCC` 与 `nlohmann_json`

项目已关闭 Gradle 工具链自动下载，构建前请通过 `JAVA_HOME` 指定本机 JDK 27：

```sh
export JAVA_HOME=/usr/lib/jvm/java-27-openjdk
./gradlew build
```

Gradle 会自动从校验过的固定归档编译私有 `:wlroots` 与 `:skiko`（首次构建会下载并校验固定版本的 Skia SDK）、通过 `jextract` 生成 FFM 绑定、构建私有 Fcitx5 运行时，并通过无头训练生成 OpenJDK AOTCache（`kons-shell.aot`）以加速启动。

Arch Linux 用户可直接使用仓库提供的 [packaging/arch/PKGBUILD](packaging/arch/PKGBUILD)（包含已签名的 `:extra` 插件）通过 `makepkg` 构建安装。

## 运行

在现有 Wayland 桌面中以嵌套模式运行（不会抢占宿主的 DRM 设备）：

```sh
export JAVA_HOME=/usr/lib/jvm/java-27-openjdk
WLR_BACKENDS=wayland WLR_RENDERER=gles2 ./gradlew :kons-shell:run
```

`kons-shell` 默认以 `-XX:+UseG1GC -Xmx512m` 参数启动（可通过 `KONS_SHELL_OPTS` 覆盖）。`:kons-shell:run` 与安装后的 `bin/kons-shell` 启动脚本会自动开启 OpenJDK AOTCache（`-XX:AOTCache=.../kons-shell.aot`），训练期与运行期保持相同的 GC 与堆参数。若预置 AOTCache 缺失或因 JDK 升级、自定义 JVM 参数等原因失效，`bin/kons-shell` 会在后台自动按当前环境哈希重新训练并保存到 `${XDG_CACHE_HOME:-$HOME/.cache}/Kons/<hash>/kons-shell.aot`（可通过 `KONS_AOT_RETRAIN=async|sync|off` 控制）。如需在构建期跳过 AOTCache 生成（例如无 EGL/GLES 的构建环境），可传入 `-PkonsAotCache=false`；如需在运行期临时禁用，可设置 `KONS_DISABLE_AOT_CACHE=1`。

启动后日志会打印新的 `WAYLAND_DISPLAY` 名称。在同一个 `XDG_RUNTIME_DIR` 下的另一个终端里将其传入客户端即可接入 Kons（不要传入 `DISPLAY`）：

```sh
WAYLAND_DISPLAY=<日志中的名称> your-wayland-client
```

无头运行可使用 `WLR_BACKENDS=headless WLR_HEADLESS_OUTPUTS=2 WLR_RENDERER=gles2`；裸机 DRM 会话需要可用的 DRM 设备和 seat/logind 权限。

如需将桌面会话（`kons-shell --session`）与 `xdg-desktop-portal` 配置安装到指定前缀：

```sh
./gradlew :kons-shell:installPortal -PportalPrefix=/usr/local
```

打包时可配合 `DESTDIR` 环境变量使用。

## 插件与 `:extra`

Kons 会按顺序扫描 `$XDG_DATA_HOME/kons/plugins`、`$XDG_DATA_DIRS/kons/plugins` 以及环境变量 `KONS_PLUGIN_DIRS` 中以冒号分隔的目录。默认开启严格签名校验：仅允许加载完整通过 X.509 签名验证且证书指纹在信任列表中的 JAR（可在「设置 → Plugins」中信任签名者、导入证书，或放置 PEM/DER 证书至 `$XDG_CONFIG_HOME/kons/trusted-certs`、`/etc/kons/trusted-certs`）；如需加载未签名 JAR，可在设置中显式开启 SHA-256 哈希信任开关。

构建并签名 `:extra` 示例插件集（AppIndicator/StatusNotifierItem 托盘、全功能 Monocle/Centered Master 布局、渐变与本地文件夹轮播壁纸、精简启动器与快捷键）：

```sh
./gradlew :extra:stagePlugins
# 可选：安装签名后的插件 JAR 到 $XDG_DATA_HOME/kons/plugins
./gradlew :extra:installUserPlugins
# 或开发时直接指向构建产物运行：
KONS_PLUGIN_DIRS="$PWD/extra/build/staged-plugins" WLR_BACKENDS=wayland WLR_RENDERER=gles2 ./gradlew :kons-shell:run
```

## 默认快捷键

`Mod` 等价于 `Super` 或 `Alt`。在 Kons 中按 `Mod+/` 可随时打开可搜索的快捷键速查表，也可以在设置中修改键位。

| 快捷键 | 动作 |
| --- | --- |
| `Mod+方向键` / `Mod+H J K L` | 移动焦点 |
| `Mod+Shift+方向键` / `Mod+Shift+H J K L` | 移动或交换当前窗口槽位 |
| `Mod+1..6` / `Mod+Shift+1..6` | 切换工作区 / 将当前槽位发送到对应工作区 |
| `Mod+Space` / `Mod+Shift+N` | 打开或关闭应用启动器 |
| `Mod+W` / `Mod+Tab` | 打开或关闭左侧抽屉 / 工作区切换器 |
| `Mod+C` / `Mod+Shift+C` | 打开或关闭通知中心 / 控制中心 |
| `Mod+I` / `Mod+/` / `Mod+Esc` | 打开设置 / 快捷键帮助 / 关闭所有抽屉 |
| `Mod+,` / `Mod+.` | 切换上一个 / 下一个布局 |
| `Mod+-` / `Mod+=` / `Mod+\` / `Mod+[` / `Mod+]` / `Mod+R` / `Mod+Enter` / `Mod+0` | 调整布局比例、分割轴/模式、提升主窗、Niri 预设与 Consume/Expel 或重置 |
| `Mod+V` | 打开剪贴板历史 |
| `Mod+Shift+W` / `Mod+Shift+B` / `Mod+Shift+P` | 轮播壁纸下一张 / 上一张 / 暂停（启用轮播壁纸时生效） |
| `Mod+F` / `Mod+M` / `Mod+N` / `Mod+Q` | 全屏 / 最大化 / 最小化 / 关闭当前槽位 |
| `Ctrl+Space` / `Ctrl+Shift+Space` | 开关 / 轮换输入法 |
| `BrightnessUp` / `BrightnessDown` / `Mod+B` | 调节亮度 / 开关夜览 |
| `PrintScreen` | 截取桌面截图 |
| `XF86Audio*` | 媒体播放与音量控制 |

## 模块结构

| 模块 | 职责 |
| --- | --- |
| `:wlroots` | wlroots 0.21 FFM 绑定与原生封装（不依赖 Skia 或 Compose） |
| `:skiko` | 精简版 JVM Skia JNI 绑定与 EGL/GLES 合成器渲染后端 |
| `:ime` | 输入法抽象、键盘模型、屏幕键盘与候选窗 UI |
| `:fcitx5` | 私有 Fcitx5/libime 原生辅助进程与配置桥接 |
| `:kons-api` | 面向扩展的公开 SDK（Applet、布局、启动器、壁纸与快捷键） |
| `:kons-base` | Compose 场景宿主、seat 输入路由、窗口槽位、图标加载与 PipeWire 采集 |
| `:kons-lib` | 可复用服务层（Applet、应用、通知、D-Bus、Portal、歌词与系统控制） |
| `:kons-shell` | 窗口管理器、桌面外壳 UI、设置页、内置 Applet 与会话入口 |
| `:extra` | 示例插件子项目（`:extra:appindicator`、`:extra:layouts`、`:extra:wallpapers`、`:extra:launcher`）与签名打包任务 |

## 许可

Kons 原创代码基于 GNU GPL v3 或更新版本（`GPL-3.0-or-later`）发布，详见 [LICENSE](LICENSE)。第三方组件保留各自原有许可与归属声明，详见 [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES)、[skiko/LICENSE](skiko/LICENSE) 与 [skiko/NOTICE](skiko/NOTICE)。
