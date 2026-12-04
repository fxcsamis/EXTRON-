package com.jarvis.assistant.shizuku.server

import android.annotation.SuppressLint
import android.content.Context
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.Process
import dalvik.system.PathClassLoader
import moe.shizuku.api.BinderContainer
import moe.shizuku.server.IShizukuService
import rikka.shizuku.ShizukuApiConstants
import kotlin.system.exitProcess

/**
 * In-APK Shizuku UserService host executed via `/system/bin/app_process` when a client
 * (such as ARKITAK's [com.jarvis.assistant.shizuku.ShizukuUserService]) binds through
 * `Shizuku.bindUserService(...)`. Replaces external `rikka.shizuku.server.UserService`
 * which is not shipped in `dev.rikka.shizuku:api/provider`.
 */
object ArkitakUserServiceMain {

    @SuppressLint("RestrictedApi")
    @JvmStatic
    fun main(args: Array<String>) {
        try {
            ArkitakShizukuServerMain.exemptHiddenApis()

            var token: String? = null
            var pkg: String? = null
            var clsName: String? = null
            var uid = -1
            var hostPkg = "com.arkitak.assistant"
            var apkPath: String? = null

            for (arg in args) {
                when {
                    arg.startsWith("--token=") -> token = arg.substringAfter("--token=")
                    arg.startsWith("--package=") -> pkg = arg.substringAfter("--package=")
                    arg.startsWith("--class=") -> clsName = arg.substringAfter("--class=")
                    arg.startsWith("--uid=") -> uid = arg.substringAfter("--uid=").toIntOrNull() ?: -1
                    arg.startsWith("--host-package=") -> hostPkg = arg.substringAfter("--host-package=").ifBlank { hostPkg }
                    arg.startsWith("--apk=") -> apkPath = arg.substringAfter("--apk=").ifBlank { null }
                    arg.startsWith("--debug-name=") -> Unit
                }
            }

            if (token.isNullOrBlank() || pkg.isNullOrBlank() || clsName.isNullOrBlank()) {
                System.err.println("ArkitakUserServiceMain: missing required arguments")
                exitProcess(1)
            }

            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()

            val userId = if (uid >= 0) uid / 100_000 else 0
            val serviceBinder = fetchShizukuBinder(hostPkg, userId)
                ?: (if (pkg != hostPkg) fetchShizukuBinder(pkg, userId) else null)
                ?: run {
                    System.err.println("ArkitakUserServiceMain: unable to resolve IShizukuService binder from $hostPkg.shizuku")
                    exitProcess(1)
                }

            val service = IShizukuService.Stub.asInterface(serviceBinder)
            runCatching {
                serviceBinder.linkToDeath({ exitProcess(0) }, 0)
            }

            val targetClass = loadServiceClass(clsName, apkPath)
            val instance = instantiateService(targetClass) as IBinder

            val options = Bundle().apply {
                putString(ShizukuApiConstants.USER_SERVICE_ARG_TOKEN, token)
            }
            service.attachUserService(instance, options)
            Looper.loop()
        } catch (t: Throwable) {
            System.err.println("ArkitakUserServiceMain fatal: ${t.javaClass.name}: ${t.message}")
            t.printStackTrace(System.err)
            exitProcess(1)
        }
    }

    private fun loadServiceClass(className: String, apkPath: String?): Class<*> {
        return try {
            Class.forName(className)
        } catch (primaryError: Throwable) {
            if (!apkPath.isNullOrBlank()) {
                val loader = PathClassLoader(apkPath, ClassLoader.getSystemClassLoader())
                Class.forName(className, true, loader)
            } else {
                throw primaryError
            }
        }
    }

    private fun instantiateService(cls: Class<*>): Any {
        runCatching {
            val noArg = cls.getDeclaredConstructor()
            noArg.isAccessible = true
            return noArg.newInstance()
        }
        val ctxCtor = cls.getDeclaredConstructor(Context::class.java)
        ctxCtor.isAccessible = true
        return ctxCtor.newInstance(null)
    }

    private fun fetchShizukuBinder(authorityPkg: String, userId: Int): IBinder? {
        val authorities = linkedSetOf("$authorityPkg.shizuku", "com.arkitak.assistant.shizuku")
        val userIds = linkedSetOf(userId, 0)
        for (uidCandidate in userIds) {
            for (authority in authorities) {
                val found = queryProviderForBinder(authority, uidCandidate)
                if (found != null && found.pingBinder()) return found
            }
        }
        return null
    }

    @SuppressLint("RestrictedApi")
    private fun queryProviderForBinder(authority: String, userId: Int): IBinder? {
        val token = Binder()
        return try {
            val sm = Class.forName("android.os.ServiceManager")
            val amBinder = sm.getMethod("getService", String::class.java).apply { isAccessible = true }
                .invoke(null, Context.ACTIVITY_SERVICE) as? IBinder ?: return null
            val amStub = Class.forName("android.app.IActivityManager\$Stub")
            val am = amStub.getMethod("asInterface", IBinder::class.java).apply { isAccessible = true }
                .invoke(null, amBinder) ?: return null
            val amIfc = runCatching { Class.forName("android.app.IActivityManager") }.getOrNull() ?: am.javaClass
            val getProvider = runCatching {
                amIfc.getMethod(
                    "getContentProviderExternal",
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    IBinder::class.java,
                    String::class.java
                )
            }.getOrNull() ?: amIfc.methods.firstOrNull {
                it.name == "getContentProviderExternal" && it.parameterTypes.size >= 3
            } ?: return null
            getProvider.isAccessible = true
            val holder = when (getProvider.parameterTypes.size) {
                4 -> getProvider.invoke(am, authority, userId, token, authority)
                3 -> getProvider.invoke(am, authority, userId, token)
                else -> null
            } ?: return null
            val provider = holder.javaClass.getField("provider").apply { isAccessible = true }.get(holder) ?: return null
            val reply = callGetBinderCompat(provider, authority)
            runCatching {
                val removeProvider = amIfc.methods.firstOrNull {
                    it.name == "removeContentProviderExternal" && it.parameterTypes.size == 2
                }
                removeProvider?.let {
                    it.isAccessible = true
                    it.invoke(am, authority, token)
                }
            }
            if (reply != null) {
                reply.classLoader = BinderContainer::class.java.classLoader
                @Suppress("DEPRECATION")
                val container = if (Build.VERSION.SDK_INT >= 33) {
                    reply.getParcelable(ServerConstants.EXTRA_BINDER, BinderContainer::class.java)
                } else {
                    reply.getParcelable(ServerConstants.EXTRA_BINDER)
                }
                container?.binder
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun callGetBinderCompat(provider: Any, authority: String): Bundle? {
        val icpClass = runCatching { Class.forName("android.content.IContentProvider") }.getOrNull()
        val methods = buildList {
            if (icpClass != null) addAll(icpClass.methods.filter { it.name == "call" })
            addAll(provider.javaClass.methods.filter { it.name == "call" })
        }.sortedBy { if (it.parameterTypes.firstOrNull()?.name == "android.content.AttributionSource") 0 else 1 }

        val myUid = Process.myUid()
        val pkg = if (myUid == 0) "root" else "com.android.shell"
        val argsBundle = Bundle()
        for (m in methods) {
            val p = m.parameterTypes
            try {
                m.isAccessible = true
                val res = when {
                    p.size == 5 && p[0].name == "android.content.AttributionSource" -> {
                        val attr = buildAttributionSource(myUid, pkg) ?: continue
                        m.invoke(provider, attr, authority, "getBinder", null, argsBundle)
                    }
                    p.size == 6 && p[0] == String::class.java ->
                        m.invoke(provider, pkg, null, authority, "getBinder", null, argsBundle)
                    p.size == 5 && p[0] == String::class.java ->
                        m.invoke(provider, pkg, authority, "getBinder", null, argsBundle)
                    p.size == 4 && p[0] == String::class.java ->
                        m.invoke(provider, pkg, "getBinder", null, argsBundle)
                    else -> null
                }
                if (res is Bundle) return res
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun buildAttributionSource(uid: Int, pkg: String): Any? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                val builder = android.content.AttributionSource.Builder(uid).setPackageName(pkg)
                runCatching {
                    val setPid = builder.javaClass.getMethod("setPid", Int::class.javaPrimitiveType)
                    setPid.invoke(builder, Process.myPid())
                }
                return builder.build()
            }
        }
        return runCatching {
            val attrCls = Class.forName("android.content.AttributionSource")
            val ctor = attrCls.getConstructor(Int::class.javaPrimitiveType, String::class.java, String::class.java)
            ctor.isAccessible = true
            ctor.newInstance(uid, pkg, null)
        }.getOrNull()
    }
}
