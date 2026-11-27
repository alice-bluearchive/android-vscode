package com.example.termuxvscode

import android.content.Context
import java.io.File

object ShellRunner {
    data class Result(val exitCode: Int, val output: String)

    private fun buildPath(context: Context, nativeDir: String, usrBin: String): String {
        val pathList = mutableListOf<String>()
        
        val pythonBin = File(context.filesDir, "langs/python/bin").absolutePath
        val goBin = File(context.filesDir, "langs/go/bin").absolutePath
        pathList.add(pythonBin)
        pathList.add(goBin)

        pathList.add(usrBin)
        pathList.add(nativeDir)
        pathList.add("/system/bin")
        pathList.add("/system/xbin")

        val langsDir = File(context.filesDir, "langs")
        if (langsDir.exists() && langsDir.isDirectory) {
            langsDir.listFiles()?.forEach { langDir ->
                val langBin = File(langDir, "bin")
                if (langBin.exists() && langBin.isDirectory) {
                    if (!pathList.contains(langBin.absolutePath)) {
                        pathList.add(langBin.absolutePath)
                    }
                }
            }
        }
        return pathList.joinToString(":")
    }

    private fun buildLdPath(context: Context, nativeDir: String, usrLib: String): String {
        val libPathList = mutableListOf<String>()
        libPathList.add(usrLib)
        libPathList.add(nativeDir)

        val langsDir = File(context.filesDir, "langs")
        if (langsDir.exists() && langsDir.isDirectory) {
            langsDir.listFiles()?.forEach { langDir ->
                val libDir = File(langDir, "lib")
                if (libDir.exists() && libDir.isDirectory) {
                    libPathList.add(libDir.absolutePath)
                }
            }
        }
        return libPathList.joinToString(":")
    }

    private fun detectPythonHome(context: Context): String? {
        val langsDir = File(context.filesDir, "langs")
        if (langsDir.exists() && langsDir.isDirectory) {
            for (langDir in langsDir.listFiles() ?: emptyArray()) {
                val libDir = File(langDir, "lib")
                if (libDir.exists()) {
                    val hasPythonLib = libDir.listFiles()?.any { 
                        it.isDirectory && it.name.startsWith("python3.") 
                    } ?: false
                    if (hasPythonLib) {
                        return langDir.absolutePath
                    }
                }
            }
        }
        return null
    }

    private fun buildProcessBuilder(context: Context, script: String): ProcessBuilder {
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val prefix    = File(context.filesDir, "usr")
        val usrLib    = File(prefix, "lib").absolutePath
        val usrBin    = File(prefix, "bin").absolutePath
        val bash      = File(nativeDir, "libbash.so").absolutePath

        val pb = ProcessBuilder(bash, "-lc", script)
        pb.directory(context.filesDir)
        pb.redirectErrorStream(true)
        
        val dynamicPath = buildPath(context, nativeDir, usrBin)
        val dynamicLdPath = buildLdPath(context, nativeDir, usrLib)
        val pythonHome = detectPythonHome(context)
        
        pb.environment().apply {
            put("LD_LIBRARY_PATH", dynamicLdPath)
            put("HOME", context.filesDir.absolutePath)
            put("PREFIX", prefix.absolutePath)
            put("PATH", dynamicPath)
            put("TMPDIR", context.cacheDir.absolutePath)
            put("GIT_SSL_CAINFO", File(context.filesDir, "etc/cert.pem").absolutePath)
            put("SSL_CERT_FILE", File(context.filesDir, "etc/cert.pem").absolutePath)
            
            if (pythonHome != null) {
                put("PYTHONHOME", pythonHome)
                put("PYTHONPATH", "$pythonHome/lib:${File(pythonHome, "lib").absolutePath}") 
            }
        }
        return pb
    }

    fun runBash(context: Context, script: String): Result {
        val pb = buildProcessBuilder(context, script)
        return try {
            val p = pb.start()
            val out = p.inputStream.bufferedReader().readText()
            Result(p.waitFor(), out)
        } catch (e: Exception) {
            Result(-1, "EXCEPTION: ${e.message}\n${e.stackTraceToString()}")
        }
    }

    fun runBashBackground(context: Context, script: String): Process {
        val pb = buildProcessBuilder(context, script)
        return pb.start()
    }
}