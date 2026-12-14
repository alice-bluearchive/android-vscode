# TermuxVSCode

[![Release](https://img.shields.io/github/v/release/alice-bluearchive/android-vscode?label=release)](https://github.com/alice-bluearchive/android-vscode/releases)
[![Build](https://github.com/alice-bluearchive/android-vscode/actions/workflows/release.yml/badge.svg)](https://github.com/alice-bluearchive/android-vscode/actions/workflows/release.yml)
[![License](https://img.shields.io/badge/license-MIT-blue)](./LICENSE)

把 [code-server](https://github.com/coder/code-server) 装进安卓手机，用 Mozilla **GeckoView**
（Firefox 内核）当外壳。不要 Termux、不用 root，装完就是一台能写代码、能编译、能跑终端的移动工作站。

> 目标不是「在手机上看代码」，而是「在手机上真的能干活」：编译 C/C++、跑 Python、用 git、ssh 连服务器。

---

## 它长什么样

- **编辑器**：完整 VS Code（code-server 4.145），离线运行，只监听 `0.0.0.0:8080`（局域网可访问）
- **终端**：真正的 bash + coreutils，不是模拟器
- **语言**：C/C++、Python 按需下载，不占安装包体积
- **外观**：编辑器背景图、中文界面、缩放，都按手机场景重做过

---

## 特性

### 编辑器

- 缩放走 code-server 自己的机制（同源脚本 + CSS `zoom`），字体和控件一起重排，不是位图拉伸
- 退出编辑器不销毁页面，再进来还是原来那一屏 —— 终端里跑着的进程也还在
- 界面语言跟随系统：中文设备启动时带 `--locale zh-cn`，内置中文语言包直接生效
- 内置 Material Icon Theme

### 终端

- 软键盘适配：键盘弹出时界面整体上移让出高度，**只在焦点位于终端时**才动
- 单击终端只看输出、双击才获得焦点输入，避免误触弹键盘
- **常驻修饰键** `Ctrl` `Alt` `Shift`：点一下锁存，套到下一次输入自动松开
  —— `Ctrl+C` 中断、`Ctrl+D` 退出、`Ctrl+Z` 挂起、`Alt+B/F` 按词移动、`Shift+Tab` 反向补全
- **快捷键条**：`esc` `tab` `^C` `^D` `^L` `←` `↑` `↓` `→` `|` `~` `/` `-`
- 点快捷键条空白处召出软键盘，终端和编辑器都行（编辑器里配合修饰键可按 `Ctrl+Shift+P`）
- 内置 40 个 terminfo 条目，`clear` / `vim` / `top` / `less` 正常
- 自带 `bash` `tar` `gzip/gunzip` `git` `find` `grep` `sed` `ps` `which` `xargs` `clear`
- **环境自检**：插件页一键跑完六项验收（bash / 软链 / terminfo / exec 权限 / 动态链接 / 环境变量），
  报告落在 `files/env-doctor.log`

### 语言包（按需下载，独立于 APK）

| 包 | 内容 |
|---|---|
| C / C++ | clang 21 + lld + make + NDK sysroot，`clang++ x.cpp && ./a.out` 直接可用 |
| Python | 3.14 + pip + venv + sqlite3 + ssl，可装 wheel |
| Go | 规划中 |

下载支持镜像加速（ghproxy）与断点续传，也能从本地文件导入。

### 扩展

- **内置扩展市场**：搜 Open VSX，App 自己下载 vsix（带百分比进度），装完提示重载
- **导入 `.vsix`**：任意来源的包都能装，绕开市场收录限制
- **文件管理器直接装**：手机上点 `.vsix` 选本应用即可
- **兼容性预检**：只有 `main`（Node 入口）、没有 `browser` 的扩展会先警告 ——
  Web 版跑不了这类（C/C++、Pylance、C#、Remote 系列）

### 外观

- **编辑器背景图**：相册选图或下载背景包，浓度可调、随时关闭
  —— 不依赖 `background` 扩展，那东西在 Web 版跑不了
- **背景包**：`tar.gz` 格式（`.bgpack`），和语言包共用一条下载通道，也能自己做（见下文）

### 桌面模式（实验）

在 proot 里跑精简 Ubuntu，里面是**微软官方 deb 的桌面版 code**（Electron），
画面经 Xvnc → noVNC 交给 GeckoView。不带桌面环境，省 400 MB。

- proot 随 App 带（386 KB），rootfs 自己导入（解压约 650 MB）
- 配置/扩展落在 Android 侧，重导 rootfs 不丢
- Electron 以 `--no-sandbox --disable-gpu` 运行
- **VNC 有 100–300 ms 延迟**；Android 12+ 可能触发 phantom 进程限制

准备 rootfs 的方法见 [2.7.0 发布说明](./docs/releases/2.7.0.md)。

### 网络与安全

- 局域网访问：`http://<手机IP>:8080`
- **可关闭密码**：首页「运行配置」里的「不使用密码」开关，开启后 `--auth none`
  —— 只建议在完全可信的网络里用，同一 Wi-Fi 下任何人都能进

---

## 安装

从 [Releases](https://github.com/alice-bluearchive/android-vscode/releases/latest) 下载最新的
`TermuxVSCode-*-debug.apk` 覆盖安装。

- 仅 **arm64-v8a**，Android 8.0（API 26）及以上
- 首次启动会把 code-server 解压到应用私有目录，约 500 MB，**预留 1 GB 空间**
- 签名固定（`keystore/debug.jks`），后续版本可直接覆盖升级

## 首次使用

1. 打开 App → 授予存储权限（用于工作区，可拒绝）
2. 等首页日志出现「✅ 服务已成功启动」
3. 点「打开编辑器」进入 VS Code
4. 需要 C/C++ 或 Python 时，去「语言包市场」下载对应包

---

## 键盘速查

| 想做的事 | 操作 |
|---|---|
| 中断程序 | 点 `Ctrl` 再点 `^C`，或 `Ctrl` + 敲 `c` |
| 退出 vim / less | 点 `esc`，再敲 `:q` |
| 反向补全 | 点 `Shift` 再点 `tab` |
| 命令面板 | 点 `Ctrl`、点 `Shift`，再敲 `p` |
| 召出键盘 | 点快捷键条空白处 |
| 终端输入 | 双击终端区域 |

---

## 常见问题

**背景图设了但没变化**
看编辑器底部那行小字：`bg=1` 表示样式已下发，`bg=1E` 表示图片加载失败（重启服务），
`bg=0n` / `bg=0o` / `bg=0s` 分别是没图 / 开关关着 / 未同步。

**电脑上看不到背景图**
背景由页面脚本绘制，每台设备各自加载。电脑上按 `Ctrl+Shift+R` 硬刷新一次。

**装完扩展没反应**
大概率是只有 Node 入口的扩展（市场里会先警告）。Web 版的 code-server 只能跑带
`browser` 入口的扩展。

**编译出来的程序跑不起来**
工作区不要在 `/sdcard` —— 那是 noexec 挂载，`chmod +x` 会被静默忽略。用默认的私有目录。

**`clear` 报 terminals database is inaccessible**
term-info 没找到。正常情况下内置了一份，用「环境自检」跑一遍看哪项不过。

**升级提示「应用未安装」**
2.6.1 之前的云端包签名不固定，跨版本覆盖会冲突。卸载重装一次即可，之后不会再出现。

---

## 从源码构建

需要 JDK 17+、Android SDK（compileSdk 36 / build-tools 36）。

```bash
git clone https://github.com/alice-bluearchive/android-vscode.git
cd android-vscode

# 内核包以分卷形式入库，先合并
cat kernel/CS.pkg.xz.part-* > app/src/main/assets/CS.pkg.xz

./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

**为什么内核要分包**：`CS.pkg.xz` 约 130 MB，超过 GitHub 单文件 100 MB 的限制，
所以用 `split -b 45m` 切成三片放 `kernel/`，构建前合并。

**为什么用 Git LFS**：`*.so` / `*.jar` / `*.pkg` 走 LFS，克隆后需要 `git lfs pull`，
否则拿到的是指针文件，会看到 `Invalid or corrupt jarfile`。

### 云端构建

`.github/workflows/release.yml`：推送 `v*` 标签（或手动触发）→ 装 JDK 21 / SDK →
合并内核分卷 → `assembleDebug` → 按 `versionName` 命名 → 发到 Release，
说明自动取 `docs/releases/<version>.md`。

```bash
git tag -a v2.6.9 -m "2.6.9 ..."
git push origin v2.6.9
```

签名用仓库里的 `keystore/debug.jks`（密码就是公开的 `android`，仅供调试分发），
这样云端包和本地包可以互相覆盖安装。正式发布请另配 release keystore。

### 做一个背景包

```bash
python tools/make_bgpack.py                    # 默认生成一张渐变图
python tools/make_bgpack.py --image bg.jpg --name "我的背景" --opacity 0.5
```

生成的 `.bgpack` 传到 `packs/`，在 `app/src/main/assets/languages.json` 里加一条
`type: "background"` 记录就进了市场。

### 重新打语言包

```bash
LANGPACK_ID=c python tools/build_langpack.py
```

---

## 目录结构

```
app/
  src/main/java/com/example/termuxvscode/
    ServerManager.kt       启动 code-server、管理进程与环境
    WebViewActivity.kt     GeckoView 外壳、缩放与快捷键条
    ZoomBridge.kt          注入页面的脚本（缩放 / 修饰键 / 背景图）
    LanguageInstaller.kt   语言包下载、解压、权限修复
    ExtensionInstaller.kt  vsix 安装与预检
    MarketActivity.kt      扩展市场
    BackgroundManager.kt   背景图与背景包
  src/main/assets/         languages.json、内置扩展、CS.pkg.xz（构建时合并）
  src/main/jniLibs/        可执行文件（bash/tar/git… 以 lib*.so 形式打包）
kernel/                    内核分卷（CI 与本地合并用）
keystore/                  固定 debug 签名
packs/                     背景包
tools/                     语言包 / 背景包 / 图标打包脚本
docs/
  releases/                每版发布说明
  android-linux-runtime-prompt.md   在 Android 里跑 Linux 环境的工程规格
```

---

## 已知限制

- 只有 arm64，x86 模拟器跑不了
- `targetSdk` 固定在 28：Android 10 起按 targetSdk 划分 SELinux 域，29+ 会禁止执行
  应用私有目录里运行时下载的二进制 —— 这条不锁，语言包里的 `python` / `clang` 全跑不起来
- 共享存储上的编译产物无法执行（noexec）
- 微软独占扩展即使拿到 `.vsix` 也大概率不可用：依赖原生组件，Web 版不加载
- GitHub Free 的 LFS 带宽 1 GB/月，每次云端构建拉约 60 MB，大约够每月 17 次

---

## 版本历史

发布说明在 [`docs/releases/`](./docs/releases)，完整列表见
[Releases](https://github.com/alice-bluearchive/android-vscode/releases)。

---

## 致谢与许可

外壳代码以 **MIT** 发布。运行时打包的
[code-server](https://github.com/coder/code-server)（MIT）、
[GeckoView](https://wiki.mozilla.org/Mobile/GeckoView)（MPL-2.0）
以及各语言包中的第三方二进制，遵循它们各自的许可证。
