package com.crossclip.app.storage

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.crossclip.app.crypto.CryptoUtil
import com.crossclip.app.network.HttpUploader
import java.net.URLDecoder
import java.security.KeyStore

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
            ?.filter { HttpUploader.isPrivateLanIpv4(it) }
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
    private val securePrefs: SharedPreferences? = createSecurePrefs(appContext)

    // 极端情况下 Keystore 完全不可用时，仅保活于内存，绝不静默明文落盘
    @Volatile
    private var memoryOnlyProfile: PairingProfile? = null
    @Volatile
    private var memoryOnlyIpcToken: String = ""

    val isSecureStorageReady: Boolean
        get() = securePrefs != null

    init {
        purgeLegacySecrets()
        ensureIpcToken()
    }

    private fun createSecurePrefs(ctx: Context): SharedPreferences? {
        // 清理历史上可能残留的明文降级文件
        try {
            ctx.deleteSharedPreferences(OLD_FALLBACK_PREFS_NAME)
        } catch (_: Exception) {}

        return try {
            buildEncryptedPrefs(ctx)
        } catch (e: Exception) {
            Log.w(TAG, "EncryptedSharedPreferences 初始化失败，清理损坏 Keystore 别名后重建: ${e.message}")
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
        val prefs = securePrefs ?: return memoryOnlyProfile ?: PairingProfile()
        val rawKey = prefs.getString(KEY_SECRET, "") ?: ""
        val validKey = if (CryptoUtil.isValidMasterKey(rawKey)) rawKey else ""
        val lanCsv = prefs.getString(KEY_LAN_IPS, "") ?: ""
        val lanIps = lanCsv.split(',').map { it.trim() }.filter { HttpUploader.isPrivateLanIpv4(it) }.distinct()
        return PairingProfile(
            deviceId = prefs.getString(KEY_DEVICE_ID, "") ?: "",
            deviceName = prefs.getString(KEY_DEVICE_NAME, "") ?: "",
            secretKey = validKey,
            httpPort = prefs.getInt(KEY_HTTP_PORT, 18236),
            remoteUrl = HttpUploader.normalizeRemoteHttpsUrl(prefs.getString(KEY_REMOTE_URL, "") ?: ""),
            lanIps = lanIps,
            lastSavedPcIp = prefs.getString(KEY_LAST_PC_IP, "") ?: "",
            lastSeq = prefs.getLong(KEY_LAST_SEQ, 0L),
            lastBootId = prefs.getString(KEY_LAST_BOOT_ID, "") ?: ""
        )
    }

    @Synchronized
    fun savePairing(payload: PairingPayload): PairingProfile {
        val firstLan = payload.lanIps.firstOrNull() ?: ""
        val prefs = securePrefs
        if (prefs == null) {
            val mem = PairingProfile(
                deviceId = payload.deviceId,
                deviceName = payload.deviceName,
                secretKey = payload.secretKey,
                httpPort = payload.httpPort,
                remoteUrl = HttpUploader.normalizeRemoteHttpsUrl(payload.remoteUrl),
                lanIps = payload.lanIps,
                lastSavedPcIp = firstLan,
                lastSeq = 0L,
                lastBootId = ""
            )
            memoryOnlyProfile = mem
            return mem
        }
        prefs.edit()
            .putString(KEY_SECRET, payload.secretKey)
            .putString(KEY_DEVICE_ID, payload.deviceId)
            .putString(KEY_DEVICE_NAME, payload.deviceName)
            .putInt(KEY_HTTP_PORT, payload.httpPort)
            .putString(KEY_REMOTE_URL, HttpUploader.normalizeRemoteHttpsUrl(payload.remoteUrl))
            .putString(KEY_LAN_IPS, payload.lanIps.joinToString(","))
            .putString(KEY_LAST_PC_IP, firstLan)
            .putLong(KEY_LAST_SEQ, 0L)
            .putString(KEY_LAST_BOOT_ID, "")
            .apply()
        return loadProfile()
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
        val prefs = securePrefs
        if (prefs == null) {
            val cur = memoryOnlyProfile ?: PairingProfile()
            val updated = cur.copy(
                deviceId = deviceId?.takeIf { it.isNotBlank() } ?: cur.deviceId,
                deviceName = deviceName?.takeIf { it.isNotBlank() } ?: cur.deviceName,
                httpPort = httpPort?.takeIf { it in 1..65535 } ?: cur.httpPort,
                remoteUrl = remoteUrl?.let { HttpUploader.normalizeRemoteHttpsUrl(it) } ?: cur.remoteUrl,
                lanIps = lanIps?.filter { HttpUploader.isPrivateLanIpv4(it) }?.distinct() ?: cur.lanIps,
                lastSavedPcIp = lastSavedPcIp ?: cur.lastSavedPcIp,
                lastBootId = lastBootId ?: cur.lastBootId,
                lastSeq = resetSeqTo ?: cur.lastSeq
            )
            memoryOnlyProfile = updated
            return updated
        }
        val editor = prefs.edit()
        if (!deviceId.isNullOrBlank()) editor.putString(KEY_DEVICE_ID, deviceId)
        if (!deviceName.isNullOrBlank()) editor.putString(KEY_DEVICE_NAME, deviceName)
        if (httpPort != null && httpPort in 1..65535) editor.putInt(KEY_HTTP_PORT, httpPort)
        if (remoteUrl != null) editor.putString(KEY_REMOTE_URL, HttpUploader.normalizeRemoteHttpsUrl(remoteUrl))
        if (lanIps != null) {
            editor.putString(KEY_LAN_IPS, lanIps.filter { HttpUploader.isPrivateLanIpv4(it) }.distinct().joinToString(","))
        }
        if (lastSavedPcIp != null) editor.putString(KEY_LAST_PC_IP, lastSavedPcIp)
        if (lastBootId != null) editor.putString(KEY_LAST_BOOT_ID, lastBootId)
        if (resetSeqTo != null && resetSeqTo >= 0L) editor.putLong(KEY_LAST_SEQ, resetSeqTo)
        editor.apply()
        return loadProfile()
    }

    @Synchronized
    fun updateLastSeq(seq: Long, bootId: String? = null): PairingProfile {
        val cur = loadProfile()
        if (!cur.isPaired()) return cur
        val prefs = securePrefs
        if (prefs == null) {
            val updated = cur.copy(
                lastSeq = if (seq >= 0L) seq else cur.lastSeq,
                lastBootId = bootId?.takeIf { it.isNotBlank() } ?: cur.lastBootId
            )
            memoryOnlyProfile = updated
            return updated
        }
        val editor = prefs.edit()
        if (seq >= 0L) editor.putLong(KEY_LAST_SEQ, seq)
        if (!bootId.isNullOrBlank()) editor.putString(KEY_LAST_BOOT_ID, bootId)
        editor.apply()
        return loadProfile()
    }

    @Synchronized
    fun clearPairing() {
        memoryOnlyProfile = null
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
        private const val OLD_FALLBACK_PREFS_NAME = "cross_clip_secure_fallback_v2"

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
