package com.crossclip.app.storage

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.crossclip.app.crypto.CryptoUtil
import com.crossclip.app.network.HttpUploader
import java.net.URLDecoder
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.KeyStoreException
import javax.crypto.AEADBadTagException

data class PairingPayload(
    val version: Int,
    val secretKey: String,
    val deviceId: String,
    val deviceName: String,
    val httpPort: Int,
    val remoteUrl: String,
    val lanIps: List<String>
)

data class PairingProfile(
    val deviceId: String = "",
    val deviceName: String = "",
    val secretKey: String = "",
    val httpPort: Int = 18236,
    val remoteUrl: String = "",
    val lanIps: List<String> = emptyList(),
    val lastSavedPcIp: String = "",
    val lastSeq: Long = 0L,
    val lastBootId: String = ""
) {
    fun isPaired(): Boolean = CryptoUtil.isValidMasterKey(secretKey)
    fun fingerprint(): String = if (isPaired()) CryptoUtil.keyFingerprint(secretKey) else ""
}

object PairingUriParser {

    /**
     * 解析 crossclip://pair?v=2&k=...&d=...&n=...&p=...&r=...&l=...
     * 1. 按首个空白字符截断，避免聊天复制附带文字污染尾参数；
     * 2. 强制公网 r= 参数必须为 HTTPS，拒绝 http:// 公网降级。
     */
    fun parse(rawInput: String): PairingPayload? {
        val text = rawInput.trim()
        val startIdx = text.indexOf("crossclip://pair?", ignoreCase = true)
        if (startIdx < 0) return null

        val candidate = text.substring(startIdx).takeWhile { !it.isWhitespace() }
        val queryStart = candidate.indexOf('?')
        if (queryStart < 0 || queryStart + 1 >= candidate.length) return null

        val query = candidate.substring(queryStart + 1).substringBefore('#')
        val params = mutableMapOf<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eqIdx = pair.indexOf('=')
            if (eqIdx <= 0) continue
            val key = pair.substring(0, eqIdx).trim().lowercase()
            val rawVal = pair.substring(eqIdx + 1)
            val decodedVal = try {
                URLDecoder.decode(rawVal, "UTF-8")
            } catch (_: Exception) {
                rawVal
            }
            params[key] = decodedVal
        }

        val version = params["v"]?.toIntOrNull() ?: return null
        if (version != 2) return null

        val secretKey = params["k"]?.trim() ?: return null
        if (!CryptoUtil.isValidMasterKey(secretKey)) return null

        val deviceId = params["d"]?.trim()?.ifEmpty { "win_pc" } ?: "win_pc"
        val deviceName = params["n"]?.trim()?.ifEmpty { "Windows 电脑" } ?: "Windows 电脑"
        val httpPort = params["p"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 18236
        val remoteUrl = params["r"]?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { HttpUploader.normalizeRemoteHttpsUrl(it) }
            ?: ""
        val lanIps = params["l"]
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { HttpUploader.isLanOrTailnetIpv4(it) }
            ?.distinct()
            ?: emptyList()

        return PairingPayload(
            version = version,
            secretKey = secretKey,
            deviceId = deviceId,
            deviceName = deviceName,
            httpPort = httpPort,
            remoteUrl = remoteUrl,
            lanIps = lanIps
        )
    }
}

class PairingStore(context: Context) {

    private val appContext = context.applicationContext
    private val legacyPrefs: SharedPreferences =
        appContext.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
    private val seqPrefs: SharedPreferences =
        appContext.getSharedPreferences(SEQ_PREFS_NAME, Context.MODE_PRIVATE)
    private val securePrefs: SharedPreferences? = createSecurePrefs(appContext)

    // 极端情况下 Keystore 完全不可用时，仅保活于内存，绝不静默明文落盘
    @Volatile
    private var memoryOnlyProfile: PairingProfile? = null
    @Volatile
    private var memoryOnlyIpcToken: String = ""

    // 内存缓存配对信息与非机密 seq 状态，避免高频 updateLastSeq 反复全量解密
    @Volatile
    private var cachedProfile: PairingProfile? = null
    @Volatile
    private var cachedLastSeq: Long = 0L
    @Volatile
    private var cachedLastBootId: String = ""
    @Volatile
    private var seqDirty: Boolean = false
    private var lastSeqWriteElapsedMs: Long = 0L

    val isSecureStorageReady: Boolean
        get() = securePrefs != null

    init {
        purgeLegacySecrets()
        initSeqStateAndMigrate()
        ensureIpcToken()
    }

    private fun isKeystoreOrCryptoFailure(throwable: Throwable): Boolean {
        return generateSequence(throwable) { it.cause }
            .take(10)
            .any {
                it is KeyStoreException ||
                    it is AEADBadTagException ||
                    it is GeneralSecurityException
            }
    }

    private fun createSecurePrefs(ctx: Context): SharedPreferences? {
        // 清理历史上可能残留的明文降级文件
        try {
            ctx.deleteSharedPreferences(OLD_FALLBACK_PREFS_NAME)
        } catch (_: Exception) {}

        return try {
            buildEncryptedPrefs(ctx)
        } catch (e: Exception) {
            if (!isKeystoreOrCryptoFailure(e)) {
                Log.e(
                    TAG,
                    "EncryptedSharedPreferences 初始化遇到非密钥异常，保留原文件并退回仅内存态: ${e.javaClass.name}: ${e.message}"
                )
                return null
            }
            Log.w(TAG, "EncryptedSharedPreferences 密钥/加密异常，清理损坏 Keystore 别名后重建: ${e.javaClass.name}: ${e.message}")
            try {
                val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                if (ks.containsAlias(MasterKey.DEFAULT_MASTER_KEY_ALIAS)) {
                    ks.deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
                }
                ctx.deleteSharedPreferences(SECURE_PREFS_NAME)
                buildEncryptedPrefs(ctx)
            } catch (ex: Exception) {
                Log.e(TAG, "AndroidKeyStore 不可用，拒绝明文落盘，退回仅内存态: ${ex.message}")
                null
            }
        }
    }

    private fun initSeqStateAndMigrate() {
        val hasSeqInPlainPrefs = seqPrefs.contains(KEY_LAST_SEQ) || seqPrefs.contains(KEY_LAST_BOOT_ID)
        if (hasSeqInPlainPrefs) {
            cachedLastSeq = seqPrefs.getLong(KEY_LAST_SEQ, 0L)
            cachedLastBootId = seqPrefs.getString(KEY_LAST_BOOT_ID, "") ?: ""
            return
        }
        val prefs = securePrefs ?: return
        val hasLegacySeq = try {
            prefs.contains(KEY_LAST_SEQ) || prefs.contains(KEY_LAST_BOOT_ID)
        } catch (_: Exception) {
            false
        }
        if (!hasLegacySeq) return
        try {
            val migratedSeq = prefs.getLong(KEY_LAST_SEQ, 0L)
            val migratedBootId = prefs.getString(KEY_LAST_BOOT_ID, "") ?: ""
            val saved = seqPrefs.edit()
                .putLong(KEY_LAST_SEQ, migratedSeq)
                .putString(KEY_LAST_BOOT_ID, migratedBootId)
                .commit()
            cachedLastSeq = migratedSeq
            cachedLastBootId = migratedBootId
            if (saved) {
                lastSeqWriteElapsedMs = SystemClock.elapsedRealtime()
                prefs.edit()
                    .remove(KEY_LAST_SEQ)
                    .remove(KEY_LAST_BOOT_ID)
                    .apply()
            }
        } catch (e: Exception) {
            Log.w(TAG, "迁移 lastSeq/lastBootId 至普通 prefs 失败: ${e.message}")
        }
    }

    private fun buildEncryptedPrefs(ctx: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(ctx)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            ctx,
            SECURE_PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private fun purgeLegacySecrets() {
        val allKeys = legacyPrefs.all.keys
        val toRemove = allKeys.filter {
            it == "pin_code" || it.startsWith("pin_code_") ||
                it == "remote_url" || it == "last_pc_ip" || it == "last_device_id"
        }
        if (toRemove.isNotEmpty()) {
            val editor = legacyPrefs.edit()
            for (k in toRemove) editor.remove(k)
            editor.apply()
        }
    }

    @Synchronized
    fun getOrCreateIpcToken(): String {
        return ensureIpcToken()
    }

    private fun ensureIpcToken(): String {
        val prefs = securePrefs
        if (prefs != null) {
            val existing = prefs.getString(KEY_IPC_TOKEN, "") ?: ""
            if (existing.length == 64) return existing
            val created = CryptoUtil.generateIpcToken()
            prefs.edit().putString(KEY_IPC_TOKEN, created).apply()
            return created
        }
        if (memoryOnlyIpcToken.length != 64) {
            memoryOnlyIpcToken = CryptoUtil.generateIpcToken()
        }
        return memoryOnlyIpcToken
    }

    @Synchronized
    fun loadProfile(): PairingProfile {
        val prefs = securePrefs
        if (prefs == null) {
            val mem = memoryOnlyProfile ?: return PairingProfile()
            return mem.copy(lastSeq = cachedLastSeq, lastBootId = cachedLastBootId)
        }
        val cached = cachedProfile
        if (cached != null) {
            return cached.copy(lastSeq = cachedLastSeq, lastBootId = cachedLastBootId)
        }
        val rawKey = prefs.getString(KEY_SECRET, "") ?: ""
        val validKey = if (CryptoUtil.isValidMasterKey(rawKey)) rawKey else ""
        val lanCsv = prefs.getString(KEY_LAN_IPS, "") ?: ""
        val lanIps = lanCsv.split(',').map { it.trim() }.filter { HttpUploader.isLanOrTailnetIpv4(it) }.distinct()
        val loaded = PairingProfile(
            deviceId = prefs.getString(KEY_DEVICE_ID, "") ?: "",
            deviceName = prefs.getString(KEY_DEVICE_NAME, "") ?: "",
            secretKey = validKey,
            httpPort = prefs.getInt(KEY_HTTP_PORT, 18236),
            remoteUrl = HttpUploader.normalizeRemoteHttpsUrl(prefs.getString(KEY_REMOTE_URL, "") ?: ""),
            lanIps = lanIps,
            lastSavedPcIp = prefs.getString(KEY_LAST_PC_IP, "") ?: "",
            lastSeq = cachedLastSeq,
            lastBootId = cachedLastBootId
        )
        cachedProfile = loaded
        return loaded
    }

    @Synchronized
    fun savePairing(payload: PairingPayload): PairingProfile {
        val firstLan = payload.lanIps.firstOrNull() ?: ""
        val validKey = if (CryptoUtil.isValidMasterKey(payload.secretKey)) payload.secretKey else ""
        val normalizedRemote = HttpUploader.normalizeRemoteHttpsUrl(payload.remoteUrl)
        val filteredLanIps = payload.lanIps.filter { HttpUploader.isLanOrTailnetIpv4(it) }.distinct()
        val savedProfile = PairingProfile(
            deviceId = payload.deviceId,
            deviceName = payload.deviceName,
            secretKey = validKey,
            httpPort = payload.httpPort,
            remoteUrl = normalizedRemote,
            lanIps = filteredLanIps,
            lastSavedPcIp = firstLan,
            lastSeq = 0L,
            lastBootId = ""
        )

        cachedLastSeq = 0L
        cachedLastBootId = ""
        seqDirty = false
        lastSeqWriteElapsedMs = SystemClock.elapsedRealtime()
        seqPrefs.edit()
            .putLong(KEY_LAST_SEQ, 0L)
            .putString(KEY_LAST_BOOT_ID, "")
            .apply()

        val prefs = securePrefs
        if (prefs == null) {
            memoryOnlyProfile = savedProfile
            cachedProfile = savedProfile
            return savedProfile
        }
        prefs.edit()
            .putString(KEY_SECRET, payload.secretKey)
            .putString(KEY_DEVICE_ID, payload.deviceId)
            .putString(KEY_DEVICE_NAME, payload.deviceName)
            .putInt(KEY_HTTP_PORT, payload.httpPort)
            .putString(KEY_REMOTE_URL, normalizedRemote)
            .putString(KEY_LAN_IPS, filteredLanIps.joinToString(","))
            .putString(KEY_LAST_PC_IP, firstLan)
            .remove(KEY_LAST_SEQ)
            .remove(KEY_LAST_BOOT_ID)
            .apply()
        cachedProfile = savedProfile
        return savedProfile
    }

    @Synchronized
    fun updateRuntimeEndpoints(
        deviceId: String? = null,
        deviceName: String? = null,
        httpPort: Int? = null,
        remoteUrl: String? = null,
        lanIps: List<String>? = null,
        lastSavedPcIp: String? = null,
        lastBootId: String? = null,
        resetSeqTo: Long? = null
    ): PairingProfile {
        val cur = loadProfile()
        val nextDeviceId = deviceId?.takeIf { it.isNotBlank() } ?: cur.deviceId
        val nextDeviceName = deviceName?.takeIf { it.isNotBlank() } ?: cur.deviceName
        val nextHttpPort = httpPort?.takeIf { it in 1..65535 } ?: cur.httpPort
        val nextRemoteUrl = remoteUrl?.let { HttpUploader.normalizeRemoteHttpsUrl(it) } ?: cur.remoteUrl
        val nextLanIps = lanIps?.filter { HttpUploader.isLanOrTailnetIpv4(it) }?.distinct() ?: cur.lanIps
        val nextLastSavedPcIp = lastSavedPcIp ?: cur.lastSavedPcIp
        val shouldUpdateSeq = resetSeqTo != null && resetSeqTo >= 0L
        val shouldUpdateBootId = lastBootId != null

        if (shouldUpdateSeq || shouldUpdateBootId) {
            if (resetSeqTo != null && resetSeqTo >= 0L) cachedLastSeq = resetSeqTo
            if (lastBootId != null) cachedLastBootId = lastBootId
            seqDirty = false
            lastSeqWriteElapsedMs = SystemClock.elapsedRealtime()
            val seqEditor = seqPrefs.edit()
            if (shouldUpdateSeq) seqEditor.putLong(KEY_LAST_SEQ, cachedLastSeq)
            if (shouldUpdateBootId) seqEditor.putString(KEY_LAST_BOOT_ID, cachedLastBootId)
            seqEditor.apply()
        }

        val updated = cur.copy(
            deviceId = nextDeviceId,
            deviceName = nextDeviceName,
            httpPort = nextHttpPort,
            remoteUrl = nextRemoteUrl,
            lanIps = nextLanIps,
            lastSavedPcIp = nextLastSavedPcIp,
            lastBootId = cachedLastBootId,
            lastSeq = cachedLastSeq
        )

        val prefs = securePrefs
        if (prefs == null) {
            memoryOnlyProfile = updated
            cachedProfile = updated
            return updated
        }
        val editor = prefs.edit()
        var hasSecureChanges = false
        if (!deviceId.isNullOrBlank()) {
            editor.putString(KEY_DEVICE_ID, nextDeviceId)
            hasSecureChanges = true
        }
        if (!deviceName.isNullOrBlank()) {
            editor.putString(KEY_DEVICE_NAME, nextDeviceName)
            hasSecureChanges = true
        }
        if (httpPort != null && httpPort in 1..65535) {
            editor.putInt(KEY_HTTP_PORT, nextHttpPort)
            hasSecureChanges = true
        }
        if (remoteUrl != null) {
            editor.putString(KEY_REMOTE_URL, nextRemoteUrl)
            hasSecureChanges = true
        }
        if (lanIps != null) {
            editor.putString(KEY_LAN_IPS, nextLanIps.joinToString(","))
            hasSecureChanges = true
        }
        if (lastSavedPcIp != null) {
            editor.putString(KEY_LAST_PC_IP, nextLastSavedPcIp)
            hasSecureChanges = true
        }
        if (hasSecureChanges) {
            editor.apply()
        }
        cachedProfile = updated
        return updated
    }

    @Synchronized
    fun updateLastSeq(seq: Long, bootId: String? = null): PairingProfile {
        val cur = loadProfile()
        if (!cur.isPaired()) return cur
        val nextSeq = if (seq >= 0L) seq else cachedLastSeq
        val nextBootId = bootId?.takeIf { it.isNotBlank() } ?: cachedLastBootId
        if (nextSeq == cachedLastSeq && nextBootId == cachedLastBootId) {
            return cur
        }
        cachedLastSeq = nextSeq
        cachedLastBootId = nextBootId
        seqDirty = true

        val updated = cur.copy(
            lastSeq = nextSeq,
            lastBootId = nextBootId
        )
        if (securePrefs == null) {
            memoryOnlyProfile = updated
        }
        cachedProfile = updated

        val now = SystemClock.elapsedRealtime()
        if (lastSeqWriteElapsedMs == 0L || now - lastSeqWriteElapsedMs >= SEQ_FLUSH_INTERVAL_MS) {
            seqPrefs.edit()
                .putLong(KEY_LAST_SEQ, cachedLastSeq)
                .putString(KEY_LAST_BOOT_ID, cachedLastBootId)
                .apply()
            seqDirty = false
            lastSeqWriteElapsedMs = now
        }
        return updated
    }

    @Synchronized
    fun flush() {
        if (!seqDirty) return
        try {
            seqPrefs.edit()
                .putLong(KEY_LAST_SEQ, cachedLastSeq)
                .putString(KEY_LAST_BOOT_ID, cachedLastBootId)
                .commit()
            seqDirty = false
            lastSeqWriteElapsedMs = SystemClock.elapsedRealtime()
        } catch (e: Exception) {
            Log.w(TAG, "刷新 seq 状态失败: ${e.message}")
        }
    }

    @Synchronized
    fun clearPairing() {
        memoryOnlyProfile = null
        cachedProfile = null
        cachedLastSeq = 0L
        cachedLastBootId = ""
        seqDirty = false
        lastSeqWriteElapsedMs = 0L
        seqPrefs.edit().clear().apply()
        val prefs = securePrefs
        if (prefs != null) {
            // 保留本地 IPC Token，仅清除电脑配对信息
            val ipcToken = prefs.getString(KEY_IPC_TOKEN, "") ?: ""
            prefs.edit().clear().apply()
            if (ipcToken.length == 64) {
                prefs.edit().putString(KEY_IPC_TOKEN, ipcToken).apply()
            }
        }
        purgeLegacySecrets()
    }

    companion object {
        private const val TAG = "CrossClipPairingStore"
        private const val LEGACY_PREFS_NAME = "cross_clip_config"
        private const val SECURE_PREFS_NAME = "cross_clip_secure_v2"
        private const val SEQ_PREFS_NAME = "cross_clip_seq_state"
        private const val OLD_FALLBACK_PREFS_NAME = "cross_clip_secure_fallback_v2"
        private const val SEQ_FLUSH_INTERVAL_MS = 2000L

        private const val KEY_IPC_TOKEN = "ipc_token_v2"
        private const val KEY_SECRET = "secret_key_v2"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_HTTP_PORT = "http_port"
        private const val KEY_REMOTE_URL = "remote_url"
        private const val KEY_LAN_IPS = "lan_ips"
        private const val KEY_LAST_PC_IP = "last_pc_ip"
        private const val KEY_LAST_SEQ = "last_seq"
        private const val KEY_LAST_BOOT_ID = "last_boot_id"
    }
}
