package com.example.termuxvscode

import android.content.Context
import java.io.File

/**
 * 工作区路径策略。
 *
 * ## 为什么默认不用 /sdcard
 * 共享存储（`/storage/emulated/0`、`/sdcard`、`/mnt/media_rw`）在 Android 上是带
 * **noexec** 挂载的 FUSE / sdcardfs。表现很容易误导人：
 *
 *     $ clang++ 1.cpp -o 1     # 编译成功，毫无报错
 *     $ ./1
 *     bash: ./1: Permission denied
 *     $ chmod +x 1             # 也不报错（FUSE 层直接忽略权限位）
 *     $ ./1
 *     bash: ./1: Permission denied
 *
 * `chmod` 静默无效是最典型的信号 —— 这不是文件权限问题，是挂载点禁止 exec，
 * 内核直接拒绝，App 层绕不过去。
 *
 * 所以默认工作区放在应用私有目录：`/data/user/0/<包名>/files/workspace`，
 * 这里可以 exec（targetSdk 锁 28 换来的），clang / gcc 的产物能直接跑。
 *
 * 用户仍可在首页把工作区改成共享存储（方便拷文件出去），但编译产物得先搬到私有目录
 * 才能执行，[isNoExec] 就是用来判断并提示的。
 */
object WorkspacePaths {

    /** 旧版本硬编码的默认工作区（noexec，编译产物跑不起来） */
    const val LEGACY_DEFAULT = "/storage/emulated/0/Code"

    /** 应用私有工作区，可执行 */
    fun privateDir(context: Context): String =
        File(context.filesDir, "workspace").absolutePath

    /** 是否落在禁止 exec 的共享存储上 */
    fun isNoExec(path: String): Boolean {
        val p = path.trim()
        return p.startsWith("/storage/emulated/") ||
            p.startsWith("/sdcard") ||
            p.startsWith("/mnt/media_rw/") ||
            p.startsWith("/mnt/user/") ||
            p.startsWith("/mnt/runtime/")
    }

    /** 新装 / 未设置时的默认工作区 */
    fun default(context: Context): String = privateDir(context)
}
