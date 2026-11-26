package com.jarvis.assistant.terminal.ssh

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Encrypted persistent store for saved remote SSH host profiles (alias, host, port,
 * username, key/password credentials, pinned SHA-256 host key fingerprint).
 *
 * Uses Android Keystore AES256-GCM + EncryptedSharedPreferences on Android devices.
 * Only falls back to an ephemeral in-memory map inside Robolectric JVM tests where
 * AndroidKeyStore may be unavailable; NEVER writes plaintext credentials to disk prefs.
 */
class SshHostStore private constructor(
    private val encryptedPrefs: SharedPreferences?,
    private val memoryOnlyFallback: MutableMap<String, String>?
) {
    companion object {
        private const val TAG = "SshHostStore"
        private const val PREF_FILE_NAME = "arkitak_ssh_hosts_encrypted"
        private const val KEY_HOSTS_JSON = "hosts_v1_json"
        private val lock = Any()
        private val robolectricStores = ConcurrentHashMap<String, MutableMap<String, String>>()

        @Volatile
        private var instance: SshHostStore? = null

        fun getInstance(context: Context): SshHostStore {
            return instance ?: synchronized(lock) {
                instance ?: create(context.applicationContext).also { instance = it }
            }
        }

        internal fun createFreshForTest(context: Context): SshHostStore =
            create(context.applicationContext)

        internal fun resetForTest() {
            synchronized(lock) {
                instance = null
                robolectricStores.clear()
            }
        }

        private fun isRobolectric(): Boolean =
            Build.FINGERPRINT.contains("robolectric", ignoreCase = true) ||
                Build.MODEL.contains("robolectric", ignoreCase = true)

        private fun create(appContext: Context): SshHostStore {
            val prefs = try {
                val masterKey = MasterKey.Builder(appContext)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                EncryptedSharedPreferences.create(
                    appContext,
                    PREF_FILE_NAME,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                )
            } catch (e: Exception) {
                if (isRobolectric()) {
                    Log.w(TAG, "Robolectric Keystore unavailable; using memory-only SSH test store")
                    val map = robolectricStores.getOrPut(appContext.packageName) { ConcurrentHashMap() }
                    return SshHostStore(null, map)
                }
                Log.e(TAG, "Encrypted SSH storage failed to initialize; failing closed without plaintext disk fallback", e)
                null
            }
            return SshHostStore(prefs, null)
        }
    }

    val isEncryptionReady: Boolean
        get() = encryptedPrefs != null || memoryOnlyFallback != null

    fun listHosts(): List<SshHostProfile> = synchronized(lock) {
        loadAllLocked().sortedBy { it.alias.lowercase(Locale.ROOT) }
    }

    fun getHost(alias: String): SshHostProfile? = synchronized(lock) {
        val norm = alias.trim()
        loadAllLocked().firstOrNull { it.alias.equals(norm, ignoreCase = true) }
    }

    fun saveHost(profile: SshHostProfile): SshCommandSanitizer.ValidationResult = synchronized(lock) {
        val clean = profile.copy(
            alias = profile.alias.trim(),
            hostname = profile.hostname.trim(),
            username = profile.username.trim(),
            updatedAtMs = System.currentTimeMillis()
        )
        val validation = SshCommandSanitizer.validateProfile(clean)
        if (validation is SshCommandSanitizer.ValidationResult.Error) return validation
        if (!isEncryptionReady) {
            return SshCommandSanitizer.ValidationResult.Error("Encrypted SSH storage is unavailable on this device.")
        }

        val current = loadAllLocked().toMutableList()
        val existingIdx = current.indexOfFirst { it.alias.equals(clean.alias, ignoreCase = true) }
        if (existingIdx >= 0) {
            val prev = current[existingIdx]
            current[existingIdx] = clean.copy(createdAtMs = prev.createdAtMs)
        } else {
            current.add(clean)
        }
        persistAllLocked(current)
        SshCommandSanitizer.ValidationResult.Ok
    }

    fun deleteHost(alias: String): Boolean = synchronized(lock) {
        val norm = alias.trim()
        val current = loadAllLocked().toMutableList()
        val removed = current.removeAll { it.alias.equals(norm, ignoreCase = true) }
        if (removed) persistAllLocked(current)
        removed
    }

    fun updateKnownHostFingerprint(alias: String, sha256Fingerprint: String): Boolean = synchronized(lock) {
        val fp = sha256Fingerprint.trim()
        if (fp.isEmpty()) return false
        val current = loadAllLocked().toMutableList()
        val idx = current.indexOfFirst { it.alias.equals(alias.trim(), ignoreCase = true) }
        if (idx < 0) return false
        current[idx] = current[idx].copy(
            knownHostFingerprint = fp,
            updatedAtMs = System.currentTimeMillis()
        )
        persistAllLocked(current)
        true
    }

    fun listSafeSummaries(): JSONArray = JSONArray().apply {
        listHosts().forEach { put(it.toSafeSummaryJson()) }
    }

    private fun loadAllLocked(): List<SshHostProfile> {
        val raw = encryptedPrefs?.getString(KEY_HOSTS_JSON, null)
            ?: memoryOnlyFallback?.get(KEY_HOSTS_JSON)
            ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<SshHostProfile>(arr.length())
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { SshHostProfile.fromEncryptedStorageJson(it) }?.let(out::add)
            }
            out
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse encrypted SSH host store: ${e.message}")
            emptyList()
        }
    }

    private fun persistAllLocked(hosts: List<SshHostProfile>) {
        val serialized = JSONArray().apply {
            hosts.forEach { put(it.toEncryptedStorageJson()) }
        }.toString()
        if (encryptedPrefs != null) {
            encryptedPrefs.edit().putString(KEY_HOSTS_JSON, serialized).commit()
        } else {
            memoryOnlyFallback?.put(KEY_HOSTS_JSON, serialized)
        }
    }
}
