package com.crossclip.app.util

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

object DebugLogger {

    private const val TAG = "CrossClipDebug"
    private const val MAX_FILE_BYTES = 5 * 1024 * 1024L
    private const val MAX_PENDING_ENTRIES = 512
    private const val MAX_DISPLAY_ENTRIES = 300
    private const val FLUSH_INTERVAL_SECONDS = 45L

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())
    @Volatile
    private var internalLogFile: File? = null

    private val bufferLock = Any()
    private val fileWriteLock = Any()
    private val pendingQueue = ArrayDeque<String>(MAX_PENDING_ENTRIES)
    private val displayRing = ArrayDeque<String>(MAX_DISPLAY_ENTRIES)

    private val flushScheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "CrossClipLogFlusher").apply { isDaemon = true }
        }
    @Volatile
    private var schedulerStarted = false

    val sessionId: String = java.util.UUID.randomUUID().toString().take(8)
    private val appStartTimeMs = System.currentTimeMillis()

    fun init(context: Context) {
        try {
            val appCtx = context.applicationContext
            val logDir = File(appCtx.filesDir, "logs")
            if (!logDir.exists()) logDir.mkdirs()
            synchronized(fileWriteLock) {
                internalLogFile = File(logDir, "crossclip_debug.log")
                // 清理历史上写入外部存储的旧日志，避免敏感拓扑信息暴露
                try {
                    appCtx.getExternalFilesDir(null)?.let { File(it, "crossclip_debug.log").delete() }
                    File(appCtx.filesDir, "crossclip_debug.log").delete()
                } catch (_: Exception) {}
                if (!schedulerStarted) {
                    schedulerStarted = true
                    flushScheduler.scheduleWithFixedDelay(
                        {
                            try {
                                flush()
                            } catch (_: Throwable) {}
                        },
                        FLUSH_INTERVAL_SECONDS,
                        FLUSH_INTERVAL_SECONDS,
                        TimeUnit.SECONDS
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "初始化日志文件失败: ${e.message}")
        }
    }

    fun log(tag: String, message: String, throwable: Throwable? = null) {
        val nowStr = synchronized(dateFormat) { dateFormat.format(Date()) }
        val elapsedSec = (System.currentTimeMillis() - appStartTimeMs) / 1000
        val threadName = Thread.currentThread().name
        val pid = Process.myPid()

        val sb = StringBuilder()
        sb.append("[$nowStr] [+$elapsedSec s] [S:$sessionId] [PID:$pid/$threadName] [$tag] $message\n")
        if (throwable != null) {
            val sw = StringWriter()
            throwable.printStackTrace(PrintWriter(sw))
            sb.append(sw.toString()).append("\n")
        }
        val entry = sb.toString()

        Log.i(TAG, "[$tag] $message")
        if (throwable != null) {
            Log.w(TAG, throwable)
        }

        // 零热路径阻塞写盘：仅追加至内存环形缓冲，由后台定时线程每 45s 或 flush() 批量落盘
        synchronized(bufferLock) {
            if (pendingQueue.size >= MAX_PENDING_ENTRIES) {
                pendingQueue.removeFirst()
            }
            pendingQueue.addLast(entry)
            if (displayRing.size >= MAX_DISPLAY_ENTRIES) {
                displayRing.removeFirst()
            }
            displayRing.addLast(entry)
        }
    }

    fun flush() {
        synchronized(fileWriteLock) {
            val file = internalLogFile ?: return
            val batch = synchronized(bufferLock) {
                if (pendingQueue.isEmpty()) return
                val sb = StringBuilder(pendingQueue.size * 128)
                for (item in pendingQueue) {
                    sb.append(item)
                }
                pendingQueue.clear()
                sb.toString()
            }
            writeToFile(file, batch)
        }
    }

    private fun writeToFile(file: File?, text: String) {
        if (file == null || text.isEmpty()) return
        try {
            if (!file.exists()) {
                file.parentFile?.mkdirs()
                file.createNewFile()
            }
            if (file.length() > MAX_FILE_BYTES) { // 5MB 轮转
                file.delete()
                file.createNewFile()
            }
            file.appendText(text)
        } catch (_: Exception) {}
    }

    fun getPrimaryLogFile(): File? = internalLogFile

    fun getLogFilePath(): String = internalLogFile?.absolutePath ?: "应用私有目录"

    fun readTail(maxLines: Int = 200): String {
        flush()
        return synchronized(fileWriteLock) {
            try {
                val file = getPrimaryLogFile() ?: return@synchronized "日志文件未初始化"
                if (!file.exists()) return@synchronized "暂无日志记录"
                val lines = file.readLines()
                lines.takeLast(maxLines).joinToString("\n")
            } catch (e: Exception) {
                "读取日志失败: ${e.javaClass.simpleName}: ${e.message}"
            }
        }
    }

    fun readAll(): String {
        flush()
        return synchronized(fileWriteLock) {
            try {
                val file = getPrimaryLogFile() ?: return@synchronized "日志文件未初始化"
                if (!file.exists()) return@synchronized "暂无日志记录"
                file.readText()
            } catch (e: Exception) {
                "读取全部日志失败: ${e.javaClass.simpleName}: ${e.message}"
            }
        }
    }

    fun clear(): Boolean {
        val cleared = synchronized(fileWriteLock) {
            try {
                synchronized(bufferLock) {
                    pendingQueue.clear()
                    displayRing.clear()
                }
                internalLogFile?.delete()
                true
            } catch (e: Exception) {
                false
            }
        }
        if (cleared) {
            log("LOG", "日志文件已清空")
        }
        return cleared
    }

    fun shareLogFile(context: Context) {
        flush()
        val file = getPrimaryLogFile()
        if (file == null || !file.exists() || file.length() == 0L) {
            android.widget.Toast.makeText(context, "暂无日志可导出", android.widget.Toast.LENGTH_SHORT).show()
            return
        }

        try {
            val authority = "${context.packageName}.fileprovider"
            val uri: Uri = FileProvider.getUriForFile(context, authority, file)

            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "CrossClip 调试日志文档")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(shareIntent, "导出 CrossClip 日志文档").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (e: Exception) {
            android.widget.Toast.makeText(context, "导出失败: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    fun setupCrashHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            log("CRASH", "捕获未捕获异常: 线程=${thread.name}", throwable)
            flush()
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    fun dumpHistoricalProcessExitReasons(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            log("EXIT_REASON", "当前系统版本低于 Android 11 (API 30)，不支持 getHistoricalProcessExitReasons")
            return
        }
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            val exitList = am.getHistoricalProcessExitReasons(context.packageName, 0, 5)
            if (exitList.isEmpty()) {
                log("EXIT_REASON", "系统未记录到历史进程退出记录 (首次运行或记录已被系统清理)")
                return
            }
            log("EXIT_REASON", "==== 历史进程退出诊断报告 (最近 ${exitList.size} 次) ====")
            for ((idx, info) in exitList.withIndex()) {
                val reasonStr = when (info.reason) {
                    ApplicationExitInfo.REASON_EXIT_SELF -> "REASON_EXIT_SELF (应用主动退出)"
                    ApplicationExitInfo.REASON_SIGNALED -> "REASON_SIGNALED (被操作系统信号杀死)"
                    ApplicationExitInfo.REASON_LOW_MEMORY -> "REASON_LOW_MEMORY (系统内存不足 LMK 回收)"
                    ApplicationExitInfo.REASON_CRASH -> "REASON_CRASH (Java 未捕获异常崩溃)"
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> "REASON_CRASH_NATIVE (底层 C/C++ 崩溃)"
                    ApplicationExitInfo.REASON_ANR -> "REASON_ANR (主线程无响应卡死)"
                    ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "REASON_INITIALIZATION_FAILURE (初始化失败)"
                    ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "REASON_PERMISSION_CHANGE (权限变更导致重启)"
                    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "REASON_EXCESSIVE_RESOURCE_USAGE (资源/功耗超标被系统杀死)"
                    ApplicationExitInfo.REASON_USER_REQUESTED -> "REASON_USER_REQUESTED (用户主动停止应用)"
                    ApplicationExitInfo.REASON_USER_STOPPED -> "REASON_USER_STOPPED (用户划掉多任务卡片/Force Stop)"
                    ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "REASON_DEPENDENCY_DIED (强依赖进程死亡)"
                    ApplicationExitInfo.REASON_OTHER -> "REASON_OTHER (系统其他策略)"
                    else -> "REASON_UNKNOWN (${info.reason})"
                }

                val statusStr = if (info.reason == ApplicationExitInfo.REASON_SIGNALED) {
                    when (info.status) {
                        9 -> "信号 9 (SIGKILL，强制直接击杀)"
                        15 -> "信号 15 (SIGTERM，终止请求)"
                        11 -> "信号 11 (SIGSEGV，内存段错误)"
                        6 -> "信号 6 (SIGABRT，异常中止)"
                        else -> "信号 ${info.status}"
                    }
                } else {
                    "状态码=${info.status}"
                }

                val importanceStr = when (info.importance) {
                    ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND -> "FOREGROUND (前台交互中)"
                    ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE -> "FOREGROUND_SERVICE (前台服务常驻)"
                    ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE -> "VISIBLE (前台可见)"
                    ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE -> "SERVICE (后台服务)"
                    ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED -> "CACHED (后台缓存进程)"
                    else -> "等级=${info.importance}"
                }

                val dateStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(info.timestamp))
                val desc = info.description ?: "无额外系统描述"
                val pssMb = info.pss / 1024
                val rssMb = info.rss / 1024

                log("EXIT_REASON", "#${idx + 1} [$dateStr] PID=${info.pid} | $reasonStr | $statusStr | 进程级别=$importanceStr | 内存(PSS=${pssMb}MB, RSS=${rssMb}MB) | 系统描述=$desc")
            }
            log("EXIT_REASON", "==================================================")
        } catch (e: Throwable) {
            log("EXIT_REASON", "提取历史进程退出记录异常: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    fun dumpSystemStatus(context: Context) {
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val isIgnored = pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false
            val isIdle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) pm?.isDeviceIdleMode ?: false else false
            val isPowerSave = pm?.isPowerSaveMode ?: false

            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val isMetered = cm?.isActiveNetworkMetered ?: false

            log("SYS_STATE", "电池优化已忽略(白名单)=$isIgnored | 设备处于Doze空闲=$isIdle | 全局省电模式=$isPowerSave | 计费网络=$isMetered")
        } catch (e: Exception) {
            log("SYS_STATE", "检查系统状态异常: ${e.message}")
        }
    }

    fun dumpCgroupStatus() {
        try {
            val cgroupFile = File("/proc/self/cgroup")
            if (cgroupFile.exists()) {
                val lines = cgroupFile.readLines().take(5).joinToString(" ; ")
                log("CGROUP", "当前进程 Cgroup: $lines")
            }
        } catch (e: Exception) {
            log("CGROUP", "读取 /proc/self/cgroup 异常: ${e.message}")
        }
    }

    fun logTrimMemory(level: Int) {
        val desc = when (level) {
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> "RUNNING_MODERATE (前台运行但系统内存吃紧)"
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> "RUNNING_LOW (前台运行且系统内存极度匮乏)"
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> "RUNNING_CRITICAL (前台运行且系统内存极度危急，即将启动杀后台)"
            ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> "UI_HIDDEN (界面退入后台)"
            ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> "BACKGROUND (位于后台缓存列表开始处)"
            ComponentCallbacks2.TRIM_MEMORY_MODERATE -> "MODERATE (位于后台缓存列表中间)"
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> "COMPLETE (位于后台缓存末尾，系统即将杀死本进程)"
            else -> "LEVEL_$level"
        }
        log("SYS_MEMORY", "收到系统内存告警 onTrimMemory: $desc")
    }
}
