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
            exemptHiddenApis()
            val hostPkg = args.getOrNull(0)?.takeIf { it.isNotBlank() } ?: "com.arkitak.assistant"
            val hostApk = args.getOrNull(1)?.takeIf { it.isNotBlank() } ?: ""
            val hostUserId = args.getOrNull(2)?.toIntOrNull()?.takeIf { it >= 0 } ?: 0
            val uid = Process.myUid()
            val pid = Process.myPid()
            runCatching {
                java.io.File("/data/local/tmp/arkitak_shizuku_$uid.pid").writeText(pid.toString())
            }
            runCatching {
                val cls = Class.forName("android.ddm.DdmHandleAppName")
                val m = cls.getMethod("setAppName", String::class.java, Int::class.javaPrimitiveType)
                m.isAccessible = true
                m.invoke(null, ServerConstants.SERVER_NICE_NAME, uid)
            }
            val msg = "Starting ARKITAK Shizuku server pid=$pid uid=$uid for $hostPkg (user=$hostUserId)"
            Log.i(TAG, msg)
            println(msg)
            System.out.flush()
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
            ArkitakShizukuService(hostPkg, hostApk, hostUserId)
            Looper.loop()
        } catch (t: Throwable) {
            System.err.println("ArkitakShizukuServerMain fatal error: ${t.javaClass.name}: ${t.message}")
            t.printStackTrace(System.err)
            System.err.flush()
            exitProcess(1)
        }
    }

    /**
     * Exempts all hidden API signatures (`"L"`) in the elevated `app_process` VM so
     * Android 11-15 OEM ROMs never block reflection onto `ServiceManager`, `IActivityManager`,
     * `IContentProvider`, `ContentProviderHolder`, or `IPackageManager`.
     */
    internal fun exemptHiddenApis() {
        try {
            val vmRuntimeClass = Class.forName("dalvik.system.VMRuntime")
            val getRuntime = vmRuntimeClass.getDeclaredMethod("getRuntime").apply { isAccessible = true }
            val runtime = getRuntime.invoke(null)
            val setExemptions = vmRuntimeClass.getDeclaredMethod(
                "setHiddenApiExemptions",
                Array<String>::class.java
            ).apply { isAccessible = true }
            setExemptions.invoke(runtime, arrayOf("L"))
            return
        } catch (_: Throwable) {
        }
        // Double meta-reflection fallback for stricter ART builds
        runCatching {
            val forName = Class::class.java.getDeclaredMethod("forName", String::class.java)
            val classArrayType = emptyArray<Class<*>>().javaClass
            val getDeclaredMethod = Class::class.java.getDeclaredMethod(
                "getDeclaredMethod",
                String::class.java,
                classArrayType
            )
            val vmRuntimeClass = forName.invoke(null, "dalvik.system.VMRuntime") as Class<*>
            val getRuntime = getDeclaredMethod.invoke(vmRuntimeClass, "getRuntime", emptyArray<Class<*>>()) as java.lang.reflect.Method
            val setExemptions = getDeclaredMethod.invoke(
                vmRuntimeClass,
                "setHiddenApiExemptions",
                arrayOf<Class<*>>(Array<String>::class.java)
            ) as java.lang.reflect.Method
            val runtime = getRuntime.invoke(null)
            setExemptions.invoke(runtime, arrayOf("L"))
        }
    }
}
