package com.crossclip.app.shizuku

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.util.Log
import com.crossclip.app.util.DebugLogger
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 精简 Shizuku 权限薄壳与缓存 Binder 读写兜底。
 *
 * 正常运行时由 UID 2000 独立 ClipShellDaemon (18240 二进制长连) 承担剪贴板监听与读写；
 * 本类仅保留 Shizuku 权限状态/申请/自动拉起 Daemon，以及缓存标准 AOSP 签名的 Binder 读写兜底（供 Daemon 未启动瞬间回退）。
 */
object ShizukuClipboardManager {

    private const val TAG = "ShizukuClipboard"
    private const val ICLIPBOARD_STUB_CLASS = "android.content.IClipboard\$Stub"
    private const val LISTENER_CLASS = "android.content.IOnPrimaryClipChangedListener"
    private const val LISTENER_STUB_CLASS = "android.content.IOnPrimaryClipChangedListener\$Stub"
    private const val LISTENER_DESCRIPTOR = "android.content.IOnPrimaryClipChangedListener"
    private const val SHELL_PACKAGE = "com.android.shell"
    private const val METHOD_GET = "getPrimaryClip"
    private const val METHOD_SET = "setPrimaryClip"
    private const val METHOD_LISTENER = "addPrimaryClipChangedListener"

    enum class State {
        NOT_RUNNING,   // Shizuku 未运行且独立 Daemon 未在线
        UNAUTHORIZED,  // Shizuku 运行中但未向 CrossClip 授权
        READY          // 已授权或独立 Daemon 在线
    }

    private class CachedBinderProxy(
        val rawBinder: IBinder,
        val invokeClass: Class<*>,
        val proxy: Any
    )

    private class CachedGetMethod(
        val method: Method?,
        val args: Array<Any?>
    )

    private class CachedSetMethod(
        val method: Method?,
        val template: Array<Any?>,
        val clipIndex: Int
    ) {
        fun buildArgs(clip: ClipData): Array<Any?> {
            val copy = template.copyOf()
            if (clipIndex in copy.indices) {
                copy[clipIndex] = clip
            }
            return copy
        }
    }

    @Volatile
    private var appContext: Context? = null
    private val binderListenersRegistered = AtomicBoolean(false)
    private val listenerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CrossClip-ShizukuListener").apply { isDaemon = true }
    }

    @Volatile
    private var onChangeListener: (() -> Unit)? = null
    @Volatile
    private var primaryClipListenerRegistered = false
    @Volatile
    private var internalListenerBinder: IBinder? = null

    private val binderLock = Any()
    @Volatile
    private var cachedProxy: CachedBinderProxy? = null
    @Volatile
    private var cachedGetMethod: CachedGetMethod? = null
    @Volatile
    private var cachedSetMethod: CachedSetMethod? = null

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        DebugLogger.log("Shizuku", "收到 Shizuku Binder 恢复通知，尝试注入白名单并注册剪贴板监听")
        clearBinderCache()
        primaryClipListenerRegistered = false
        internalListenerBinder = null
        appContext?.let { ctx ->
            if (isShizukuBinderReady()) {
                ShizukuPrivilegeHelper.applySystemWhitelists(ctx, force = true)
                tryRegisterListenerAsync()
            }
        }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        DebugLogger.log("Shizuku", "Shizuku Binder 已断开，由独立 ClipShellDaemon 继续守护")
        clearBinderCache()
        primaryClipListenerRegistered = false
        internalListenerBinder = null
    }

    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        DebugLogger.init(ctx)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                HiddenApiBypass.addHiddenApiExemptions("L")
            } catch (_: Throwable) {}
        }
        if (binderListenersRegistered.compareAndSet(false, true)) {
            try {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                Shizuku.addBinderDeadListener(binderDeadListener)
            } catch (_: Throwable) {}
        }
        if (isShizukuBinderReady()) {
            ShizukuPrivilegeHelper.applySystemWhitelists(ctx)
        }
    }

    fun isShizukuBinderReady(): Boolean {
        return try {
            Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * 是否处于“Shizuku 自身已退出，但独立 UID 2000 守护进程仍在线”状态（纯内存读取，主线程安全）。
     */
    fun isDaemonAliveOnly(): Boolean {
        return !isShizukuBinderReady() && ShizukuPrivilegeHelper.isDaemonConnected()
    }

    /**
     * 获取特权剪贴板引擎状态（零网络阻塞，主线程安全）。
     */
    fun getState(): State {
        return try {
            if (Shizuku.pingBinder()) {
                if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                    State.READY
                } else {
                    State.UNAUTHORIZED
                }
            } else if (ShizukuPrivilegeHelper.isDaemonConnected()) {
                State.READY
            } else {
                State.NOT_RUNNING
            }
        } catch (_: Throwable) {
            if (ShizukuPrivilegeHelper.isDaemonConnected()) State.READY else State.NOT_RUNNING
        }
    }

    fun isReady(): Boolean = getState() == State.READY

    fun isListenerRegistered(): Boolean =
        primaryClipListenerRegistered || ShizukuPrivilegeHelper.isDaemonConnected()

    fun registerListener(onChanged: () -> Unit) {
        onChangeListener = onChanged
        tryRegisterListenerAsync()
    }

    fun unregisterListener() {
        onChangeListener = null
        primaryClipListenerRegistered = false
        internalListenerBinder = null
    }

    fun requestPermission(requestCode: Int = 10086) {
        try {
            if (Shizuku.pingBinder() && Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(requestCode)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "请求 Shizuku 权限失败: ${e.message}")
        }
    }

    fun onPermissionGranted() {
        clearBinderCache()
        primaryClipListenerRegistered = false
        internalListenerBinder = null
        appContext?.let { ShizukuPrivilegeHelper.applySystemWhitelists(it, force = true) }
        tryRegisterListenerAsync()
    }

    private fun tryRegisterListenerAsync() {
        if (onChangeListener == null || primaryClipListenerRegistered) return
        try {
            listenerExecutor.execute {
                if (onChangeListener != null && !primaryClipListenerRegistered && isShizukuBinderReady()) {
                    tryRegisterBinderListener(forceRefreshProxy = false)
                }
            }
        } catch (_: Throwable) {}
    }

    private fun tryRegisterBinderListener(forceRefreshProxy: Boolean): Boolean {
        val entry = getCachedProxy(forceRefresh = forceRefreshProxy) ?: return false
        return try {
            val binder = object : Binder() {
                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    if (code == IBinder.FIRST_CALL_TRANSACTION) {
                        try {
                            data.enforceInterface(LISTENER_DESCRIPTOR)
                        } catch (_: Throwable) {}
                        if (internalListenerBinder === this) {
                            try {
                                onChangeListener?.invoke()
                            } catch (_: Throwable) {}
                        }
                        reply?.writeNoException()
                        return true
                    }
                    return super.onTransact(code, data, reply, flags)
                }
            }

            val listenerProxy: Any = try {
                val stubClass = Class.forName(LISTENER_STUB_CLASS)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    HiddenApiBypass.invoke(stubClass, null, "asInterface", binder)
                } else {
                    stubClass.getDeclaredMethod("asInterface", IBinder::class.java).apply {
                        isAccessible = true
                    }.invoke(null, binder)
                }
            } catch (_: Throwable) {
                val listenerMethod = getDeclaredMethodsSafe(entry.invokeClass)
                    .firstOrNull { it.name == METHOD_LISTENER }
                val listenerIf = listenerMethod?.parameterTypes?.firstOrNull {
                    it.isInterface && (it.name == LISTENER_CLASS || it.name.contains("PrimaryClipChanged"))
                } ?: return false
                Proxy.newProxyInstance(
                    listenerIf.classLoader,
                    arrayOf(listenerIf, IBinder::class.java)
                ) { _, method, _ ->
                    if (method.name == "asBinder") binder else null
                }
            } ?: return false

            // 1. 优先尝试标准 AOSP 签名
            val userId = Process.myUid() / 100000
            val standardVariants = prioritizeBySdk(
                listOf(
                    arrayOf<Any?>(listenerProxy, SHELL_PACKAGE, null, userId, 0),
                    arrayOf<Any?>(listenerProxy, SHELL_PACKAGE, null, userId),
                    arrayOf<Any?>(listenerProxy, SHELL_PACKAGE, userId),
                    arrayOf<Any?>(listenerProxy, SHELL_PACKAGE)
                )
            )
            for (args in standardVariants) {
                try {
                    invokeHidden(entry.invokeClass, entry.proxy, METHOD_LISTENER, args)
                    internalListenerBinder = binder
                    primaryClipListenerRegistered = true
                    DebugLogger.log("Shizuku", "Shizuku Binder 剪贴板监听注册成功 (标准签名 args=${args.size})")
                    return true
                } catch (_: Throwable) {}
            }

            // 2. 兜底匹配厂商定制 ROM 签名（例如 MIUI/HyperOS/ColorOS 扩展参数）
            val methods = getDeclaredMethodsSafe(entry.invokeClass).filter { it.name == METHOD_LISTENER }
            for (method in methods) {
                method.isAccessible = true
                for (args in buildListenerCandidates(method, listenerProxy, userId)) {
                    try {
                        method.invoke(entry.proxy, *args)
                        internalListenerBinder = binder
                        primaryClipListenerRegistered = true
                        DebugLogger.log("Shizuku", "Shizuku Binder 剪贴板监听注册成功 (反射签名 args=${args.size})")
                        return true
                    } catch (_: Throwable) {}
                }
            }

            if (!forceRefreshProxy) {
                clearBinderCache()
                return tryRegisterBinderListener(forceRefreshProxy = true)
            }
            false
        } catch (e: Throwable) {
            DebugLogger.log("Shizuku", "Shizuku Binder 监听注册异常: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    private fun getDeclaredMethodsSafe(clazz: Class<*>): List<Method> {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                HiddenApiBypass.getDeclaredMethods(clazz).filterIsInstance<Method>()
            } else {
                clazz.declaredMethods.toList()
            }
        } catch (_: Throwable) {
            clazz.declaredMethods.toList()
        }
    }

    private fun buildListenerCandidates(method: Method, listenerProxy: Any, userId: Int): List<Array<Any?>> {
        val params = method.parameterTypes
        val primary = Array<Any?>(params.size) { null }
        val altPkg = Array<Any?>(params.size) { null }
        var stringIdx = 0
        var intIdx = 0
        for (i in params.indices) {
            val p = params[i]
            when {
                p.isInterface && (p.name == LISTENER_CLASS || p.name.contains("PrimaryClipChanged")) -> {
                    primary[i] = listenerProxy
                    altPkg[i] = listenerProxy
                }
                p == String::class.java -> {
                    stringIdx++
                    if (stringIdx == 1) {
                        primary[i] = SHELL_PACKAGE
                        altPkg[i] = appContext?.packageName ?: SHELL_PACKAGE
                    }
                }
                p == Int::class.javaPrimitiveType || p == java.lang.Integer::class.java -> {
                    intIdx++
                    val v = if (intIdx == 1) userId else 0
                    primary[i] = v
                    altPkg[i] = v
                }
                p == Boolean::class.javaPrimitiveType || p == java.lang.Boolean::class.java -> {
                    primary[i] = false
                    altPkg[i] = false
                }
                p == Long::class.javaPrimitiveType || p == java.lang.Long::class.java -> {
                    primary[i] = 0L
                    altPkg[i] = 0L
                }
            }
        }
        return listOf(primary, altPkg)
    }

    fun extractTextFromClipData(clip: ClipData?): String? {
        if (clip == null || clip.itemCount <= 0) return null
        for (i in 0 until clip.itemCount) {
            val item = clip.getItemAt(i) ?: continue
            val direct = item.text?.toString()
            if (!direct.isNullOrEmpty()) return direct
            val uriStr = item.uri?.toString()
            if (!uriStr.isNullOrEmpty()) return uriStr
            val coerced = try {
                item.coerceToText(appContext)?.toString()
            } catch (_: Throwable) {
                null
            }
            if (!coerced.isNullOrEmpty()) return coerced
        }
        return null
    }

    /**
     * 特权读取剪贴板（后台线程调用）：优先走 18240 独立守护长连，未就绪瞬间回退缓存 Binder 代理。
     */
    fun readClipboard(): String? {
        val daemonText = ShizukuPrivilegeHelper.readClipboardViaDaemon()
        if (!daemonText.isNullOrEmpty()) {
            return daemonText
        }
        return readViaBinderFallback()
    }

    /**
     * 特权静默写入剪贴板并回读校验（后台线程调用）：优先走 18240 独立守护长连，未就绪瞬间回退缓存 Binder 代理。
     */
    fun writeClipboard(text: String): Boolean {
        if (text.isEmpty()) return false
        if (ShizukuPrivilegeHelper.writeClipboardViaDaemon(text)) {
            return true
        }
        return writeViaBinderFallback(text)
    }

    // --- 精简缓存 Binder 代理兜底（仅按 SDK 标准 AOSP 签名尝试，命中即缓存复用）---

    private fun clearBinderCache() {
        synchronized(binderLock) {
            cachedProxy = null
            cachedGetMethod = null
            cachedSetMethod = null
        }
    }

    private fun getCachedProxy(forceRefresh: Boolean = false): CachedBinderProxy? {
        if (!isShizukuBinderReady()) return null
        if (!forceRefresh) {
            val cur = cachedProxy
            if (cur != null && try { cur.rawBinder.isBinderAlive } catch (_: Throwable) { false }) {
                return cur
            }
        }
        return synchronized(binderLock) {
            if (!forceRefresh) {
                val cur = cachedProxy
                if (cur != null && try { cur.rawBinder.isBinderAlive } catch (_: Throwable) { false }) {
                    return@synchronized cur
                }
            }
            cachedProxy = null
            cachedGetMethod = null
            cachedSetMethod = null
            try {
                val rawBinder = SystemServiceHelper.getSystemService("clipboard") ?: return@synchronized null
                val wrapped = ShizukuBinderWrapper(rawBinder)
                val proxy = buildProxy(wrapped) ?: return@synchronized null
                val invokeClass = resolveInvokeClass(proxy)
                CachedBinderProxy(rawBinder, invokeClass, proxy).also { cachedProxy = it }
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun buildProxy(wrappedBinder: IBinder): Any? {
        try {
            val stubClass = Class.forName(ICLIPBOARD_STUB_CLASS)
            val proxy = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                HiddenApiBypass.invoke(stubClass, null, "asInterface", wrappedBinder)
            } else {
                stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, wrappedBinder)
            }
            if (proxy != null) return proxy
        } catch (_: Throwable) {}

        return try {
            val ctx = appContext ?: return null
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val localProxy = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val field = HiddenApiBypass.getInstanceFields(ClipboardManager::class.java)
                    .firstOrNull { it.name == "mService" } ?: return null
                field.get(cm)
            } else {
                val field = ClipboardManager::class.java.getDeclaredField("mService").apply {
                    isAccessible = true
                }
                field.get(cm)
            } ?: return null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                HiddenApiBypass.newInstance(localProxy.javaClass, wrappedBinder)
            } else {
                localProxy.javaClass.getConstructor(IBinder::class.java).newInstance(wrappedBinder)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolveInvokeClass(proxy: Any): Class<*> {
        return try {
            val methods = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                HiddenApiBypass.getDeclaredMethods(proxy.javaClass).filterIsInstance<java.lang.reflect.Method>()
            } else {
                proxy.javaClass.declaredMethods.toList()
            }
            methods.firstOrNull { it.name == METHOD_GET || it.name == METHOD_SET }?.declaringClass ?: proxy.javaClass
        } catch (_: Throwable) {
            proxy.javaClass
        }
    }

    private fun invokeHidden(clazz: Class<*>, proxy: Any, methodName: String, args: Array<Any?>): Any? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            HiddenApiBypass.invoke(clazz, proxy, methodName, *args)
        } else {
            val m = clazz.methods.firstOrNull { it.name == methodName && it.parameterTypes.size == args.size }
                ?: throw NoSuchMethodException(methodName)
            m.invoke(proxy, *args)
        }
    }

    private fun buildStandardGetArgs(): List<Array<Any?>> {
        val uid = Process.myUid() / 100000
        val list = listOf(
            arrayOf<Any?>(SHELL_PACKAGE, null, uid, 0),
            arrayOf<Any?>(SHELL_PACKAGE, null, uid),
            arrayOf<Any?>(SHELL_PACKAGE, uid),
            arrayOf<Any?>(SHELL_PACKAGE)
        )
        return prioritizeBySdk(list)
    }

    private fun buildStandardSetTemplates(): List<Array<Any?>> {
        val uid = Process.myUid() / 100000
        val list = listOf(
            arrayOf<Any?>(null, SHELL_PACKAGE, null, uid, 0),
            arrayOf<Any?>(null, SHELL_PACKAGE, null, uid),
            arrayOf<Any?>(null, SHELL_PACKAGE, uid),
            arrayOf<Any?>(null, SHELL_PACKAGE)
        )
        return prioritizeBySdk(list)
    }

    private fun prioritizeBySdk(variants: List<Array<Any?>>): List<Array<Any?>> {
        val idx = when {
            Build.VERSION.SDK_INT >= 34 -> 0
            Build.VERSION.SDK_INT >= 31 -> 1
            Build.VERSION.SDK_INT >= 29 -> 2
            else -> 3
        }.coerceAtMost(variants.lastIndex)
        return listOf(variants[idx]) + variants.filterIndexed { i, _ -> i != idx }
    }

    private fun invokeMethodSafe(
        entry: CachedBinderProxy,
        method: Method?,
        methodName: String,
        args: Array<Any?>
    ): Any? {
        if (method != null) {
            return try {
                method.isAccessible = true
                method.invoke(entry.proxy, *args)
            } catch (_: Throwable) {
                invokeHidden(method.declaringClass, entry.proxy, methodName, args)
            }
        }
        return invokeHidden(entry.invokeClass, entry.proxy, methodName, args)
    }

    private fun formatMethodSignature(method: Method): String {
        return method.parameterTypes.joinToString(prefix = "(", postfix = ")") { it.name }
    }

    /**
     * 按设备上真实声明的方法参数表动态构造候选实参（覆盖 Android 15 / HyperOS 新增 boolean 等厂商签名）。
     */
    private fun buildDynamicMethodCandidates(
        method: Method,
        clipData: ClipData?,
        userId: Int
    ): List<Array<Any?>> {
        val params = method.parameterTypes
        val boolIndices = ArrayList<Int>(1)
        val firstStringIdx = params.indexOfFirst { it == String::class.java }
        val base = Array<Any?>(params.size) { null }
        var stringIdx = 0
        var intIdx = 0

        for (i in params.indices) {
            val p = params[i]
            when {
                p == ClipData::class.java -> base[i] = clipData
                p == String::class.java -> {
                    stringIdx++
                    if (stringIdx == 1) base[i] = SHELL_PACKAGE
                }
                p == Int::class.javaPrimitiveType || p == java.lang.Integer::class.java -> {
                    intIdx++
                    base[i] = if (intIdx == 1) userId else 0
                }
                p == Boolean::class.javaPrimitiveType || p == java.lang.Boolean::class.java -> {
                    base[i] = false
                    boolIndices.add(i)
                }
                p == Long::class.javaPrimitiveType || p == java.lang.Long::class.java -> base[i] = 0L
            }
        }

        val candidates = ArrayList<Array<Any?>>(4)
        candidates.add(base)
        // 若存在 boolean 参数（如 Android 15 / HyperOS 的 6 参 setPrimaryClip / 5 参 getPrimaryClip），同时尝试 true
        if (boolIndices.isNotEmpty()) {
            val withBoolTrue = base.copyOf()
            for (idx in boolIndices) {
                withBoolTrue[idx] = true
            }
            candidates.add(withBoolTrue)
        }
        // 备选：首个 String 换用本应用包名
        val appPkg = appContext?.packageName
        if (firstStringIdx >= 0 && !appPkg.isNullOrEmpty() && appPkg != SHELL_PACKAGE) {
            val altPkg = base.copyOf()
            altPkg[firstStringIdx] = appPkg
            candidates.add(altPkg)
            if (boolIndices.isNotEmpty()) {
                val altPkgBoolTrue = altPkg.copyOf()
                for (idx in boolIndices) {
                    altPkgBoolTrue[idx] = true
                }
                candidates.add(altPkgBoolTrue)
            }
        }
        return candidates
    }

    private fun readViaBinderFallback(allowRefresh: Boolean = true): String? {
        val entry = getCachedProxy(forceRefresh = !allowRefresh) ?: return null
        val cached = cachedGetMethod
        if (cached != null) {
            return try {
                val res = invokeMethodSafe(entry, cached.method, METHOD_GET, cached.args)
                if (res is ClipData) extractTextFromClipData(res) else null
            } catch (_: Throwable) {
                clearBinderCache()
                if (allowRefresh) readViaBinderFallback(allowRefresh = false) else null
            }
        }

        // 1. 优先尝试标准 AOSP 签名
        for (args in buildStandardGetArgs()) {
            try {
                val res = invokeHidden(entry.invokeClass, entry.proxy, METHOD_GET, args)
                if (res is ClipData) {
                    val text = extractTextFromClipData(res)
                    if (!text.isNullOrEmpty()) {
                        cachedGetMethod = CachedGetMethod(null, args)
                        DebugLogger.log("Shizuku", "Binder 读取签名已锁定 (标准 args=${args.size})")
                        return text
                    }
                }
            } catch (_: Throwable) {}
        }

        // 2. 动态匹配设备真实声明方法（覆盖 Android 15 / HyperOS 等多参数签名）
        val userId = Process.myUid() / 100000
        val methods = getDeclaredMethodsSafe(entry.invokeClass).filter { it.name == METHOD_GET }
        var firstSucceededEmpty: CachedGetMethod? = null
        for (method in methods) {
            for (args in buildDynamicMethodCandidates(method, null, userId)) {
                try {
                    val res = invokeMethodSafe(entry, method, METHOD_GET, args)
                    if (res is ClipData) {
                        val text = extractTextFromClipData(res)
                        if (!text.isNullOrEmpty()) {
                            cachedGetMethod = CachedGetMethod(method, args)
                            DebugLogger.log(
                                "Shizuku",
                                "Binder 读取签名已锁定: ${formatMethodSignature(method)}"
                            )
                            return text
                        }
                    }
                    if (firstSucceededEmpty == null) {
                        firstSucceededEmpty = CachedGetMethod(method, args)
                    }
                } catch (_: Throwable) {}
            }
        }
        if (firstSucceededEmpty != null) {
            cachedGetMethod = firstSucceededEmpty
        }
        return null
    }

    private fun writeViaBinderFallback(text: String, allowRefresh: Boolean = true): Boolean {
        val entry = getCachedProxy(forceRefresh = !allowRefresh) ?: return false
        val clip = ClipData.newPlainText("CrossClip", text)
        val cached = cachedSetMethod
        if (cached != null) {
            try {
                val args = cached.buildArgs(clip)
                invokeMethodSafe(entry, cached.method, METHOD_SET, args)
                if (readViaBinderFallback(allowRefresh = false) == text) return true
            } catch (_: Throwable) {}
            clearBinderCache()
            return if (allowRefresh) writeViaBinderFallback(text, allowRefresh = false) else false
        }

        // 1. 优先尝试标准 AOSP 签名
        for (tpl in buildStandardSetTemplates()) {
            try {
                val args = tpl.copyOf().also { it[0] = clip }
                invokeHidden(entry.invokeClass, entry.proxy, METHOD_SET, args)
                if (readViaBinderFallback(allowRefresh = false) == text) {
                    cachedSetMethod = CachedSetMethod(null, tpl, 0)
                    DebugLogger.log("Shizuku", "Binder 写入签名已锁定 (标准 args=${tpl.size})")
                    return true
                }
            } catch (_: Throwable) {}
        }

        // 2. 动态匹配设备真实声明方法（覆盖 (ClipData, String, String, int, int, boolean) 等厂商签名）
        val userId = Process.myUid() / 100000
        val methods = getDeclaredMethodsSafe(entry.invokeClass).filter { it.name == METHOD_SET }
        for (method in methods) {
            val clipIdx = method.parameterTypes.indexOfFirst { it == ClipData::class.java }
            if (clipIdx < 0) continue
            for (args in buildDynamicMethodCandidates(method, clip, userId)) {
                try {
                    invokeMethodSafe(entry, method, METHOD_SET, args)
                    if (readViaBinderFallback(allowRefresh = false) == text) {
                        val tpl = args.copyOf().also { it[clipIdx] = null }
                        cachedSetMethod = CachedSetMethod(method, tpl, clipIdx)
                        DebugLogger.log(
                            "Shizuku",
                            "Binder 写入签名已锁定: ${formatMethodSignature(method)}"
                        )
                        return true
                    }
                } catch (_: Throwable) {}
            }
        }
        return false
    }

    // --- 界面自检诊断接口（后台线程调用）---

    fun debugReadClipboard(): String {
        return try {
            if (!isReady() && !ShizukuPrivilegeHelper.isShellDaemonAlive(forceCheck = true)) {
                return "特权未激活或未运行"
            }
            val daemonAlive = ShizukuPrivilegeHelper.isShellDaemonAlive(forceCheck = true)
            val text = readClipboard()
            val channel = if (daemonAlive) "独立后台守护 (18240 长连)" else "Shizuku Binder 通道"
            if (!text.isNullOrEmpty()) {
                "$channel 读取成功 (长度 ${text.length})"
            } else {
                "$channel 在线，当前剪贴板为空"
            }
        } catch (e: Throwable) {
            "读取自检异常: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    fun debugWriteClipboard(): String {
        return try {
            if (!isReady() && !ShizukuPrivilegeHelper.isShellDaemonAlive(forceCheck = true)) {
                return "写入自检: 未授权或未运行"
            }
            val original = readClipboard()
            val marker = "CROSSCLIP_SELFTEST_" + System.currentTimeMillis()
            val writeOk = writeClipboard(marker)
            val verified = readClipboard()
            val restored = if (original.isNullOrEmpty()) true else writeClipboard(original)
            buildString {
                append("特权写入自检:\n")
                append("  写入校验: ").append(if (writeOk && verified == marker) "一致" else "未通过").append("\n")
                append("  恢复原剪贴板: ").append(if (restored) "成功" else "失败，请重新复制")
            }
        } catch (e: Throwable) {
            "特权写入自检异常: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    fun debugFullSelfTest(): String {
        val daemonAlive = ShizukuPrivilegeHelper.isShellDaemonAlive(forceCheck = true)
        val binderReady = isShizukuBinderReady()
        val authPart = when {
            binderReady -> "Shizuku 授权: 已授权"
            daemonAlive -> "Shizuku 授权: Shizuku 已休眠（后台守护接管中）"
            else -> "Shizuku 授权: 未激活"
        }
        val listenPart = "剪贴板监听: 独立守护=${if (daemonAlive) "在线" else "未连接"} · Binder 监听=${if (primaryClipListenerRegistered) "已注册" else "未注册"}"
        return "$authPart\n$listenPart\n${debugReadClipboard()}\n${debugWriteClipboard()}"
    }
}
