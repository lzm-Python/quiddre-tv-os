# Quiddre TV OS

一个跑在低配安卓电视盒子上的电视桌面系统。视觉走 Apple TV 那一路：整屏剧照背景、大标题、焦点放大、景深联动。

本仓库是**可编译的完整源码**，不是一个空壳说明。编译出来是一个可以直接装到电视上的 APK。

## 它基于什么

上游是 [couch-tv](https://github.com/Seagey/couch-tv)（MIT，作者 Joshua Seage）。它是「Android 壳 + WebView 加载本地网页」的结构，和我们想要的形态一致，所以直接复用它的壳，把里头的网页换成自己写的。

- 壳：Android 侧的原生代码、`TVOS` 注入桥、Watch Next 读取、应用列表、Home 键接管，全部来自上游。
- 脸：`tv-home/web/index.html` 及 `assets/` 是本项目自己写的，不依赖上游任何前端代码。

上游的 MIT 授权与署名保留在 `LICENSE` 与 `README-upstream.md` 里。

## 目标设备

实测机型：微影 Q5 投影仪 / 型号 `D40A3-UO-UI4UP-FT-ROM480-2G`

| 项 | 值 |
| --- | --- |
| SoC | Rockchip RK3128，Cortex-A7，**32 位** |
| 系统 | Android 7.1.2 / API 25 |
| 内存 | 1 GB |
| 分辨率 | 1280×720，density 160 |
| WebView | 52.0.2743.100（Chrome 52 内核） |

因为 WebView 是 Chrome 52，前端代码有硬约束，改样式时请遵守：

- 不能用 `async/await`（用回调）
- 不能用 CSS Grid、`gap`、`inset` 简写
- 不能用 `backdrop-filter`（这个内核没有，RK3128 也扛不住全屏模糊）
- 不要用 `filter: blur()` 做整屏背景模糊，会掉帧

箭头函数、`class`、模板字符串、解构、`object-fit`、`closest` 都可以用。

## 编译

需要 JDK 17、Android SDK（platform 34、build-tools 34.0.0）。Gradle 用仓库自带的 wrapper。

```bat
cd tv-home\android
gradlew.bat assembleDebug
```

`local.properties` 里写 `sdk.dir=C:\\android-sdk`。

产物：`tv-home\android\app\build\outputs\apk\debug\app-debug.apk`

要签名发布版：

```bat
set COUCHTV_KEYSTORE=C:\path\to\your.keystore
gradlew.bat assembleRelease
```

keystore 需满足上游约定：alias `androiddebugkey`，密码 `android`。

## 目录

```
tv-home/android/      Android 工程（壳）
tv-home/web/          桌面页面本体（index.html + assets）
on-tv/                上游的原生共享代码、Matter 库、手机端设置页
```

改界面只需要动 `tv-home/web/`，编译时会整体打进 APK 的 `assets/www/tv`，不用碰 Kotlin。

## 页面与壳的接口

页面里可以直接调用注入的 `window.TVOS`：

| 方法 | 说明 |
| --- | --- |
| `apps()` | 返回 JSON 字符串，`[{package,label,hasBanner}]` |
| `launch(pkg)` | 启动应用，返回布尔 |
| `watchNext()` | 返回 JSON 字符串，正在看的片子 |
| `openWatchNext(id)` | 跳到某个片子的续播位置 |
| `openSettings()` | 打开系统设置 |
| `setSleepTimer(min)` | 定时关机 |
| `is24Hour()` | 系统是否 24 小时制 |
| `memoryMb()` | 可用内存 |
| `version()` | 壳版本 |

页面侧需要提供 `window.tv` 的空实现（`resume` / `pause` / `home`），壳会调用它们。

## 6.0：系统管理

设置面板从 12 项加到 14 项，新增「文件」和「电源」，并开三个二级面板。

- 文件：只开放本机存储和 U 盘。列表、网格两种视图，图片和视频取首帧做缩略图，图片能全屏看，视频和 APK 交给系统播放器与安装器；菜单键出动作条（打开 / 详情 / 删除）。
- 应用：按 APK 体积从大到小排，图标直接读系统里的应用图标；用户应用和系统应用分区显示；动作条里有打开、强制停止、卸载、应用详情、清缓存。
- 存储：扫应用缓存、7 天前的残留安装包、临时文件，勾选后确认清理。
- 电源：无人操作一段时间自动断电（30/60/120/180 分钟）、每天固定时刻断电、只待机不断电、立刻断电；触发后 60 秒倒计时，可以取消。

这套东西在 `SysPage.kt` 里，注册成页面的 `window.TVSYS`，`MainActivity` 只加了一行注册和一处菜单键转发。

关于权限：这台机器的 `su` 只对 root 和 shell 组开放，应用进程起不了 root。所以「应用缓存」只能清本应用缓存和外部缓存目录，`/data/data/*/cache` 要 root，面板里直接写明。`REBOOT`、`FORCE_STOP_PACKAGES` 作为 priv-app 是拿得到的，强停和断电走系统接口。

装机后建议补一条，否则 HOME 键会在两个桌面之间弹选择器：

```
adb shell cmd package set-home-activity app.quiddre.tv/app.couchtv.launcher.MainActivity
```

## 已知限制

- 央视影音（CBOX）官方没有 TV 版，且只出 arm64 包，32 位的 RK3128 装不上。想看央视全频道请用「央视频 TV 版」。
- 上游那套「连电脑做中控」的能力（bridge）本项目没接，纯本地运行。

## 授权

MIT，见 `LICENSE`。
