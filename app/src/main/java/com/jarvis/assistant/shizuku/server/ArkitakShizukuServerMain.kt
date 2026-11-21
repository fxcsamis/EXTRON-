package com.jarvis.assistant.shizuku.server

import android.os.Looper
import android.os.Process
import android.util.Log
import kotlin.system.exitProcess

/**
 * Entry point executed inside `/system/bin/app_process` when started over Wireless ADB or Root:
 * `CLASSPATH=<apk> /system/bin/app_process /system/bin --nice-name=shizuku_server com.jarvis.assistant.shizuku.server.ArkitakShizukuServerMain <hostPkg> <hostApk>`
 */
object ArkitakShizukuServerMain {
    private const val TAG = "ArkitakShizukuMain"

    @JvmStatic
    fun main(args: Array<String>) {
        try {
            val hostPkg = args.getOrNull(0)?.takeIf { it.isNotBlank() } ?: "com.arkitak.assistant"
            val hostApk = args.getOrNull(1)?.takeIf { it.isNotBlank() } ?: ""
            runCatching {
                val cls = Class.forName("android.ddm.DdmHandleAppName")
                val m = cls.getMethod("setAppName", String::class.java, Int::class.javaPrimitiveType)
                m.isAccessible = true
                m.invoke(null, ServerConstants.SERVER_NICE_NAME, 0)
            }
            val msg = "Starting ARKITAK Shizuku server pid=${Process.myPid()} uid=${Process.myUid()} for $hostPkg"
            Log.i(TAG, msg)
            println(msg)
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
            ArkitakShizukuService(hostPkg, hostApk)
            Looper.loop()
        } catch (t: Throwable) {
            System.err.println("ArkitakShizukuServerMain fatal error: ${t.javaClass.name}: ${t.message}")
            t.printStackTrace(System.err)
            exitProcess(1)
        }
    }
}
