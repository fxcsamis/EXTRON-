package com.jarvis.assistant.shizuku.server

import android.os.Looper
import android.util.Log

/**
 * Entry point executed inside `/system/bin/app_process` when started over Wireless ADB or Root:
 * `CLASSPATH=<apk> /system/bin/app_process /system/bin --nice-name=shizuku_server com.jarvis.assistant.shizuku.server.ArkitakShizukuServerMain <hostPkg> <hostApk>`
 */
object ArkitakShizukuServerMain {
    private const val TAG = "ArkitakShizukuMain"

    @JvmStatic
    fun main(args: Array<String>) {
        val hostPkg = args.getOrNull(0)?.takeIf { it.isNotBlank() } ?: "com.arkitak.assistant"
        val hostApk = args.getOrNull(1)?.takeIf { it.isNotBlank() } ?: ""
        runCatching {
            val cls = Class.forName("android.ddm.DdmHandleAppName")
            val m = cls.getMethod("setAppName", String::class.java, Int::class.javaPrimitiveType)
            m.invoke(null, ServerConstants.SERVER_NICE_NAME, 0)
        }
        Log.i(TAG, "Starting ARKITAK Shizuku server for $hostPkg (apk=$hostApk)")
        @Suppress("DEPRECATION")
        Looper.prepareMainLooper()
        ArkitakShizukuService(hostPkg, hostApk)
        Looper.loop()
    }
}
