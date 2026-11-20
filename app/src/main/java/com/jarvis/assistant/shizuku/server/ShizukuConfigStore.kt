package com.jarvis.assistant.shizuku.server

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class ShizukuConfigPackageEntry(
    val uid: Int,
    val flags: Int,
    val packages: List<String> = emptyList()
) {
    fun isAllowed(): Boolean = (flags and ServerConstants.FLAG_ALLOWED) != 0
    fun isDenied(): Boolean = (flags and ServerConstants.FLAG_DENIED) != 0
}

/**
 * Persistent JSON configuration store mirroring ShizukuConfigManager for UID flags & allowed packages.
 * Used both inside the elevated `app_process` server (`/data/local/tmp/arkitak_shizuku_config.json`)
 * and inside unit-testable stores.
 */
class ShizukuConfigStore(
    private val file: File = File(ServerConstants.CONFIG_FILE_PATH)
) {
    private val entries = LinkedHashMap<Int, ShizukuConfigPackageEntry>()
    private val lock = Any()

    init {
        load()
    }

    fun find(uid: Int): ShizukuConfigPackageEntry? = synchronized(lock) { entries[uid] }

    fun allEntries(): List<ShizukuConfigPackageEntry> = synchronized(lock) { entries.values.toList() }

    fun update(uid: Int, packages: List<String>?, mask: Int, values: Int) {
        synchronized(lock) {
            val prev = entries[uid]
            val mergedFlags = ((prev?.flags ?: 0) and mask.inv()) or (values and mask)
            val mergedPackages = packages?.distinct() ?: prev?.packages.orEmpty()
            entries[uid] = ShizukuConfigPackageEntry(uid = uid, flags = mergedFlags, packages = mergedPackages)
            save()
        }
    }

    fun remove(uid: Int) {
        synchronized(lock) {
            if (entries.remove(uid) != null) {
                save()
            }
        }
    }

    fun clearAll() {
        synchronized(lock) {
            entries.clear()
            save()
        }
    }

    private fun load() {
        synchronized(lock) {
            if (!file.exists()) return
            try {
                val root = JSONObject(file.readText())
                val arr = root.optJSONArray("packages") ?: return
                entries.clear()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val uid = obj.optInt("uid", -1)
                    if (uid < 0) continue
                    val flags = obj.optInt("flags", 0)
                    val pkgs = buildList {
                        val pa = obj.optJSONArray("packages") ?: JSONArray()
                        for (j in 0 until pa.length()) {
                            pa.optString(j).takeIf { it.isNotBlank() }?.let(::add)
                        }
                    }
                    entries[uid] = ShizukuConfigPackageEntry(uid, flags, pkgs)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun save() {
        try {
            file.parentFile?.mkdirs()
            val arr = JSONArray()
            for (entry in entries.values) {
                arr.put(
                    JSONObject()
                        .put("uid", entry.uid)
                        .put("flags", entry.flags)
                        .put("packages", JSONArray(entry.packages))
                )
            }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(JSONObject().put("version", 2).put("packages", arr).toString(2))
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText())
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }
}
