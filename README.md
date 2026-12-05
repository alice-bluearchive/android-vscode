# TermuxVSCode

把 [code-server](https://github.com/coder/code-server) 装进安卓手机，配 Mozilla **GeckoView**
（Firefox 内核）当浏览器外壳。没有 Termux、不用 root，装完就是一台能写代码、能编译、能跑终端
的移动工作站。

> 目标不是「在手机上看代码」，而是「在手机上真的能干活」：编译 C/C++、跑脚本、
> 用 git、ssh 连服务器。

## 特性

**编辑器**
- code-server 4.145（VS Code Web 内核），离线运行，只监听本机 `localhost:8080`
- 缩放用 code-server 自己的机制（注入同源脚本 + CSS `zoom`），字体与控件一起重排，不是位图拉伸
- 界面语言跟随系统：中文设备启动时带 `--locale zh-cn`，内置中文语言包直接生效
- 编辑器背景图：相册选图或下载背景包，浓度可调、随时关闭（无需 background 扩展）
- 内置 Material Icon Theme，开箱即用
- 退出编辑器不销毁页面，再进来是原来那一屏（终端里跑着的进程也还在）

**终端**
- 软键盘适配：键盘弹出时界面整体上移，让出键盘高度；**只在焦点位于终端时**才动，
  正常写代码不受打扰
- 单击终端只查看输出、双击才获得焦点输入，避免误触弹出键盘
- 常驻修饰键 `Ctrl` `Alt` `Shift`：点一下锁存，套到下一次输入上自动松开
  —— `Ctrl+C` 中断、`Ctrl+D` 退出、`Ctrl+Z` 挂起、`Alt+B/F` 按词移动、`Shift+Tab` 反向补全
- 快捷键条：`esc` `tab` `^C` `^D` `^L` `←` `↑` `↓` `→` `|` `~` `/` `-`
  （安卓软键盘没有这些键，而终端里都是刚需）
- 点快捷键条空白处召出软键盘，终端和编辑器都行（编辑器里配合修饰键可按 `Ctrl+Shift+P`）
- 内置 40 个 terminfo 条目，`clear` / `vim` / `top` / `less` 正常工作
- 自带 `bash` `tar` `gzip/gunzip` `git` `find` `grep` `sed` `ps` `which` `xargs` `clear`
- 环境自检：插件页一键跑完六项验收（bash / 软链 / terminfo / exec 权限 / 动态链接 / 环境变量），
  报告落在 `files/env-doctor.log`

**语言包（按需下载，独立于 APK）**
- C / C++：clang 21 + lld + make + NDK sysroot，`clang++ x.cpp && ./a.out` 直接可用
- Python 3.14 + pip + 离线 wheel
- 下载支持镜像加速与断点续传，也支持从本地文件导入

**扩展**
- 内置了市场里最不好装的几个
- 市场默认走 Open VSX；也可以在「扩展管理」里直接导入任意 `.vsix`
  —— 微软独占的扩展（C/C++、C#、Pylance、Remote 系列）只能走这条路

## 安装

从 [Releases](../../releases) 下载最新的 `TermuxVSCode-*.apk` 覆盖安装。

- 仅 **arm64-v8a**（Android 8.0 / API 26 及以上）
- 首次启动会把 code-server 解压到应用私有目录，约 500 MB，需要预留 **1 GB** 空间
- 工作区默认在应用私有目录：`/data/user/0/com.example.termuxvscode/files/workspace`
  —— **共享存储（`/sdcard`）是 noexec 挂载，编译出来的程序在那里根本跑不起来**，
  `chmod +x` 也会被静默忽略。想让产物可执行，请留在私有目录。

## 从源码构建

```bash
git clone https://github.com/alice-bluearchive/android-vscode.git
cd android-vscode
./gradlew assembleDebug
```

需要 JDK 17+ 和 Android SDK（compileSdk 36）。

**注意：内核包不在仓库里。** `app/src/main/assets/CS.pkg.xz`（约 125 MB）是 code-server
的 xz 压缩 tar，超过 GitHub 单文件 100 MB 的限制，因此没有入库。构建前需要自己放一份：

```bash
# 从已有的 CS.pkg（tar.gz）转成 xz
python - <<'PY'
import gzip, lzma, shutil
with gzip.open("CS.pkg", "rb") as src, lzma.open("app/src/main/assets/CS.pkg.xz", "wb", preset=6) as dst:
    shutil.copyfileobj(src, dst, 8 << 20)
PY
```

语言包可用 `tools/build_langpack.py` 从 Termux 官方源重新打：

```bash
LANGPACK_ID=c python tools/build_langpack.py
```

## 已知限制

- 只有 arm64，x86 模拟器跑不了
- `targetSdk` 固定在 28：Android 10 起按 targetSdk 划分 SELinux 域，29+ 会禁止执行
  应用私有目录里运行时下载的二进制 —— 这条不锁，语言包里的 `python`/`clang` 全都跑不起来
- 共享存储上的编译产物无法执行（见上）
- 微软独占扩展即使拿到 `.vsix` 也大概率不可用：它们依赖原生组件，Web 版不加载

## 目录结构

```
app/                      安卓外壳
  src/main/java/...       ServerManager / WebViewActivity / ZoomBridge / 语言包与扩展安装
  src/main/assets/        languages.json、内置扩展、（自备）CS.pkg.xz
docs/                     插件 SDK 与发布说明
tools/                    语言包打包、图标生成
```

## 致谢与许可

外壳代码以 MIT 发布。运行时打包的 [code-server](https://github.com/coder/code-server)（MIT）、
[GeckoView](https://wiki.mozilla.org/Mobile/GeckoView)（MPL-2.0）以及各语言包中的
第三方二进制，遵循它们各自的许可证。
