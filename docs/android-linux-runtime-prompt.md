# 提示词：在 Android 应用内运行 Linux（Termux 式）环境

> 把下面整段内容交给负责 Android 项目的 agent。它描述的是**一套已经在真机上跑通**的
> 方案（TermuxVSCode 项目），不是理论设想。照做即可，不要重新发明。

---

## 你的任务

在 Android 应用内部运行一个 Linux 用户态环境（bash + coreutils + 你需要的工具链），
不 root、不依赖 Termux 应用、不需要外部存储权限。用户可以在这个环境里跑命令，
你的 App 通过 `ProcessBuilder` 与它交互。

## 一句话架构

**可执行文件改名成 `libXXX.so` 放进 `jniLibs`，APK 安装时由系统释放到
`nativeLibraryDir`（这个目录一定可执行）；其余文件（库、配置、大数据）打进
一个 `tar.xz` 放 `assets`，首次启动解压到应用私有目录；用一个 `<filesDir>/usr`
作为 `PREFIX`，把两类文件用软链接到一起；最后用 `ProcessBuilder` + 一整套环境变量
执行 `bash -lc "你的脚本"`。**

## 为什么必须是这个结构（每条都是踩过的坑）

1. **不能直接把二进制放 `assets` 再解压执行**。APK 打包会丢掉 Unix 权限位，
   解压出来的 bash 没有 `x` 位；运行时 `chmod` 在某些 ROM 上会被静默忽略。
2. **不能放在 `/sdcard`、`/storage/emulated/0`**。这些是 FUSE/sdcardfs 的 **noexec**
   挂载：编译、`chmod +x` 全都"成功"，一执行就 `Permission denied`。
3. **`jniLibs` 是唯一保证可执行的落点**。Android 安装时会把 `.so` 释放到
   `/data/app/.../lib/arm64`（`context.applicationInfo.nativeLibraryDir`），
   带执行权限、不受 noexec 影响、不需要运行时 chmod。
   文件名必须是 `lib*.so` 形式，否则不会被当作 native lib 打包。
   同时 `android:extractNativeLibs="true"` + `packaging { jniLibs { useLegacyPackaging = true } }`
   两个开关都要开，否则 `.so` 会留在 APK 里不释放。
4. **`assets` 里的 tar 保留权限位**，所以库文件、脚本、数据走 tar 是对的；
   但解压后仍建议对 `bin/` 下的文件补一次 `setExecutable(true)` 兜底。
5. **Termux 二进制的 shebang 是写死的绝对路径**：`#!/data/data/com.termux/files/usr/bin/bash`。
   你的包名不一样，直接 exec 会 `No such file or directory`。
   → **永远不要直接 exec 这些二进制，一律 `bash 本体 -lc "脚本"` 由 bash 去解释。**
6. **部分 .so 的 `DT_RUNPATH` 指向 Termux 的绝对路径**，加载会失败。
   → 设置 `LD_LIBRARY_PATH` 指向你的 `usr/lib`；仍然失败时用 `patchelf --set-rpath` 改库。
7. **ncurses 把 terminfo 路径写死**成 `$PREFIX/share/terminfo`，包名不同就报
   `terminals database is inaccessible`（`clear`、`vim`、`top` 全中）。
   → 内置一份 terminfo，并用 `TERMINFO_DIRS` 指过去。**注意**：设了 `TERMINFO_DIRS`
   会**整体替换**编译期默认值，所以要把所有候选目录一次性列全。
8. **Android 没有 `xz` 命令**。内核包用 `.xz` 压缩时，Java 侧用 `org.tukaani:xz`
   解成 `.tar`，再交给 `nativeLibraryDir` 里的 `tar` 展开。
9. **必须跑前台服务**。普通后台进程会被系统回收，环境随之消失。

## 目录布局

```
app/src/main/jniLibs/arm64-v8a/
    libbash.so          ← 由 bash 二进制改名而来
    libtar.so            ← busybox tar 或 GNU tar
    libgzip.so           ← 可选
    libnode.so / libgit.so / … 按需
app/src/main/assets/
    rootfs.pkg.xz        ← 其余 usr 树的 tar.xz（lib/、share/、etc/…）
    terminfo/            ← 常用 terminfo 条目（可选，也可以留在 rootfs 里）
```

运行时布局：

```
filesDir/
    usr/
        bin/             ← 用软链指向 nativeLibraryDir 里的 libXXX.so
        lib/
        share/terminfo/
        etc/
    work/                ← 用户工作区，可写、可执行
```

## 关键代码骨架（Kotlin）

### 1) 建立软链（每次启动都做，幂等）

```kotlin
fun createSymlinks(context: Context) {
    val nativeDir = context.applicationInfo.nativeLibraryDir
    val usrBin = File(context.filesDir, "usr/bin").apply { mkdirs() }
    val script = """
        ln -sf $nativeDir/libbash.so $usrBin/bash
        ln -sf $nativeDir/libbash.so $usrBin/sh
        ln -sf $nativeDir/libtar.so  $usrBin/tar
    """.trimIndent()
    ShellRunner.runBash(context, script)
}
```

### 2) 环境变量（每次启动进程都重新拼，不要缓存）

```kotlin
val nativeDir = context.applicationInfo.nativeLibraryDir
val prefix    = File(context.filesDir, "usr")
val bash      = File(nativeDir, "libbash.so").absolutePath

val pb = ProcessBuilder(bash, "-lc", script)
pb.directory(context.filesDir)
pb.redirectErrorStream(true)

pb.environment().apply {
    put("HOME",   context.filesDir.absolutePath)
    put("PREFIX", prefix.absolutePath)
    put("PATH",   listOf(
        File(prefix, "bin").absolutePath,
        nativeDir,
        "/system/bin", "/system/xbin"
    ).joinToString(":"))
    put("LD_LIBRARY_PATH", listOf(
        File(prefix, "lib").absolutePath, nativeDir
    ).joinToString(":"))
    put("TMPDIR", context.cacheDir.absolutePath)
    put("TERM", "xterm-256color")
    put("TERMINFO_DIRS", listOf(
        File(prefix, "share/terminfo").absolutePath,
        "/system/usr/share/terminfo"
    ).joinToString(":"))
    put("SSL_CERT_FILE", File(context.filesDir, "etc/cert.pem").absolutePath)
}
```

**必须设的**：`HOME` `PREFIX` `PATH` `LD_LIBRARY_PATH` `TMPDIR` `TERMINFO_DIRS`。
少一个就会出现"命令找不到""库加载失败""clear 报错"这类怪现象。

### 3) 解压 rootfs（xz → tar → 系统 tar 展开）

```kotlin
val tmpTar = File(context.filesDir, "rootfs.tmp.tar")
org.tukaani.xz.XZInputStream(pkgFile.inputStream().buffered()).use { input ->
    tmpTar.outputStream().buffered().use { it.write(input.readBytes()) }
}
ShellRunner.runBash(context, "tar -xf ${tmpTar.absolutePath} -C ${dest.absolutePath}")
tmpTar.delete()
```

用 G1 `org.tukaani:xz:1.9`。压缩率参考：tar.gz 200 MB → xz 125 MB。
**`.xz` 必须在 `androidResources.noCompress` 里**（`noCompress += listOf("xz")`），
否则 AGP 会再压一次，解压时反而更慢。

### 4) 版本戳，避免升级时白解几百 MB

```kotlin
private const val ROOTFS_REV = "termux-usr-2026.11"
val revFile = File(dest, ".rootfs-rev")
val needExtract = !dest.isDirectory ||
    runCatching { revFile.readText().trim() }.getOrDefault("") != ROOTFS_REV
```

### 5) 执行并读输出

```kotlin
fun runBash(context: Context, script: String): Result {
    val p = buildProcessBuilder(context, script).start()
    val out = p.inputStream.bufferedReader().readText()
    return Result(p.waitFor(), out)
}
```

交互式终端（要光标、要 Ctrl+C）需要 pty，纯 `Process` 做不到 ——
先用上面的方式跑非交互命令验证环境，pty 是第二阶段的事。

## 打包步骤

1. 从 Termux 的 bootstrap（`termux-bootstrap-*.zip`）或某个 Termux 包的 `usr/` 里取文件。
2. 把要直接执行的二进制改名：`bash → libbash.so`、`tar → libtar.so`，放 `jniLibs/arm64-v8a/`。
   **只保留 `arm64-v8a`**，多架构建包体积会翻几倍。
3. 其余 `usr/` 打成 tar：`tar -cJf rootfs.pkg.xz -C rootfs .`
4. 放 `assets/`，并在 `noCompress` 里排除 `xz`。
5. Manifest：`android:extractNativeLibs="true"`，前台服务 `foregroundServiceType`。

## 验收清单（按顺序做，每步都要真机验证）

1. `bash -lc "echo hello"` 有输出 → 说明 jniLibs 释放、exec、PATH 都对
2. `bash -lc "ls $PREFIX/bin | head"` 能看到软链
3. `bash -lc "clear"` 不报 `terminals database is inaccessible`
4. `bash -lc "cp /data/local/tmp/x $HOME/x && chmod +x $HOME/x && $HOME/x"` 能执行 →
   说明私有目录确实可执行（若失败，改用 nativeLibraryDir）
5. `bash -lc "ldd $PREFIX/bin/ls"`（或 `readelf -d`）确认库路径可解析
6. 杀进程重进，环境仍在、`$HOME` 里的文件还在

## 常见报错对照

| 现象 | 原因 |
|---|---|
| `No such file or directory`（文件明明在） | shebang 指向 Termux 绝对路径 → 用 `bash -lc` 间接执行 |
| `Permission denied`（`chmod +x` 也无效） | 在 `/sdcard` 或 noexec 挂载上 → 换私有目录 / nativeLibraryDir |
| `CANNOT LINK EXECUTABLE ... library "libxxx.so" not found` | 缺 `LD_LIBRARY_PATH`，或 `DT_RUNPATH` 写死 Termux 路径 → `patchelf --set-rpath` |
| `terminals database is inaccessible` | 缺 `TERMINFO_DIRS` / terminfo 未内置 |
| `$HOME` 只读 / 到处 Permission denied | 没设 `HOME`、`TMPDIR` |
| 装完 APK 后 `.so` 不见了 | 没开 `useLegacyPackaging` 或 `extractNativeLibs` |
| 环境时好时坏、隔一会儿就没了 | 没跑前台服务，进程被回收 |

## 如果目标是「在手机上编译 Android 应用」

在上面基础上追加：

- **JDK**：Termux 的 `openjdk-17` 可用。JDK 依赖 `JAVA_HOME` 指向解压后的 jdk 根目录，
  且 `bin/java` 是**符号链接链**，必须原样保留（打包时用 tar，别复制成实体）。
- **aapt2 / d8 / apksigner**：都在 `build-tools` 里，需要 `libc++_shared.so` 等，
  一并放进 rootfs 的 `lib/`，靠 `LD_LIBRARY_PATH` 解析。
- **Gradle**：能跑但慢，建议 `--offline` + 预热缓存；首次别在手机上拉依赖。
- **内存**：gradle daemon 在手机上很容易被 LMK 杀掉，建议 `org.gradle.daemon=false`
  并限制 `-Xmx1g`。

---

**最后一条纪律**：这套结构里任何一处"看起来能简化"的改动（比如把二进制直接放
assets、把工具放进 `/sdcard`、去掉 `LD_LIBRARY_PATH`）都会在真机上以
`Permission denied` / `not found` 的形式失败。这些不是配置问题，是 Android 的
挂载选项和打包规则决定的。
