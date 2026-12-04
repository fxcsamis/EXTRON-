package com.jarvis.assistant.shizuku.server

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.IInterface
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.util.Log
import moe.shizuku.api.BinderContainer
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuApplication
import moe.shizuku.server.IShizukuService
import moe.shizuku.server.IShizukuServiceConnection
import rikka.shizuku.ShizukuApiConstants
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Embedded Shizuku IShizukuService server implementation spawned via `/system/bin/app_process`
 * under UID 2000 (shell) or UID 0 (root).
 *
 * Implements:
 * - Client attach, linkToDeath, and bindApplication handshake
 * - Binder delivery via `IContentProvider.call(..., "sendBinder")` to ARKITAK & API_V23 client apps
 * - Permission request routing, UID flag persistence, and confirmation result dispatch
 * - Privileged Binder proxy (`BINDER_TRANSACTION_transact`) and remote process execution (`newProcess`)
 * - UserService lifecycle (`addUserService` / `removeUserService` / `attachUserService`)
 * - Client enumeration (`BINDER_TRANSACTION_getApplications = 10001`)
 */
class ArkitakShizukuService(
    private val hostPackageName: String,
    private val hostSourceDir: String,
    private val hostUserId: Int = 0
) : IShizukuService.Stub() {

    private data class ClientRecord(
        val uid: Int,
        val pid: Int,
        val client: IShizukuApplication,
        val packageName: String,
        val apiVersion: Int,
        @Volatile var allowed: Boolean
    ) {
        fun dispatchRequestPermissionResult(requestCode: Int, isAllowed: Boolean) {
            val reply = Bundle().apply {
                putBoolean(ShizukuApiConstants.REQUEST_PERMISSION_REPLY_ALLOWED, isAllowed)
                putBoolean(ShizukuApiConstants.REQUEST_PERMISSION_REPLY_IS_ONETIME, false)
            }
            try {
                client.dispatchRequestPermissionResult(requestCode, reply)
            } catch (t: Throwable) {
                Log.w(TAG, "dispatchRequestPermissionResult failed for $packageName ($uid:$pid): ${t.message}")
            }
        }
    }

    private data class UserServiceRecord(
        val token: String,
        val key: String,
        val callingUid: Int,
        val daemon: Boolean,
        val connections: MutableList<IShizukuServiceConnection> = Collections.synchronizedList(ArrayList()),
        @Volatile var serviceBinder: IBinder? = null,
        @Volatile var process: java.lang.Process? = null
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val configStore = ShizukuConfigStore()
    private val clients = Collections.synchronizedList(ArrayList<ClientRecord>())
    private val userServices = ConcurrentHashMap<String, UserServiceRecord>()
    private val serverUid = Process.myUid()
    private val managerAppIds: Set<Int> = resolveManagerAppIds()

    init {
        // Deliver Binder directly to the host app FIRST without waiting for all-package enumeration.
        thread(isDaemon = true) {
            runCatching {
                val hostUsers = linkedSetOf(hostUserId, 0)
                for (uid in hostUsers) {
                    sendBinderToUserApp(hostPackageName, uid)
                }
                if (!isHostAttached()) {
                    for (uid in hostUsers) {
                        sendBinderBroadcastFallback(hostPackageName, uid)
                    }
                }
                sendBinderToAllClients()
            }.onFailure { t ->
                println("Initial binder delivery thread error: ${t.javaClass.simpleName}: ${t.message}")
                t.printStackTrace(System.out)
                System.out.flush()
            }
        }
        mainHandler.post {
            scheduleHostBinderRetry(attempt = 1)
            monitorForegroundRequests()
        }
    }

    private fun isHostAttached(): Boolean = synchronized(clients) {
        clients.any { it.packageName == hostPackageName }
    }

    private fun scheduleHostBinderRetry(attempt: Int) {
        val delaysMs = longArrayOf(300L, 600L, 1_000L, 1_500L, 2_500L)
        if (attempt > delaysMs.size) return
        if (isHostAttached()) return
        mainHandler.postDelayed({
            if (!isHostAttached()) {
                println("Retrying Binder delivery to $hostPackageName (attempt $attempt)...")
                thread(isDaemon = true) {
                    val userIds = linkedSetOf(hostUserId, 0).apply { addAll(getUserIdsViaHiddenApi()) }
                    for (uid in userIds) {
                        sendBinderToUserApp(hostPackageName, uid)
                    }
                    if (!isHostAttached()) {
                        for (uid in userIds) {
                            sendBinderBroadcastFallback(hostPackageName, uid)
                        }
                    }
                }
                scheduleHostBinderRetry(attempt + 1)
            }
        }, delaysMs[attempt - 1])
    }

    private fun resolveManagerAppIds(): Set<Int> {
        val ids = HashSet<Int>()
        for (pkg in listOf(hostPackageName, ServerConstants.MANAGER_APPLICATION_ID)) {
            val uid = resolvePackageUid(pkg, 0)
            if (uid > 0) ids.add(getAppId(uid))
        }
        return ids
    }

    private fun getAppId(uid: Int): Int = uid % 100_000

    private fun getUserId(uid: Int): Int = uid / 100_000

    private fun isManagerCaller(callingUid: Int): Boolean {
        if (callingUid == serverUid || callingUid == Process.ROOT_UID) return true
        if (getAppId(callingUid) in managerAppIds) return true
        val pkgs = resolvePackagesForUid(callingUid)
        return hostPackageName in pkgs || ServerConstants.MANAGER_APPLICATION_ID in pkgs
    }

    private fun enforceManagerPermission(func: String) {
        val uid = Binder.getCallingUid()
        if (!isManagerCaller(uid)) {
            throw SecurityException("$func is restricted to ARKITAK/Shizuku manager (caller uid=$uid)")
        }
    }

    private fun enforceCallingPermission(func: String) {
        val uid = Binder.getCallingUid()
        val pid = Binder.getCallingPid()
        if (isManagerCaller(uid)) return
        val rec = findClient(uid, pid)
        if (rec?.allowed == true) return
        val entry = configStore.find(uid)
        if (entry != null && entry.isAllowed()) return
        throw SecurityException("Permission denied for $func (uid=$uid, pid=$pid)")
    }

    private fun findClient(uid: Int, pid: Int): ClientRecord? = synchronized(clients) {
        clients.firstOrNull { it.uid == uid && it.pid == pid }
    }

    private fun findClientsByUid(uid: Int): List<ClientRecord> = synchronized(clients) {
        clients.filter { it.uid == uid }
    }

    override fun getVersion(): Int = ServerConstants.SERVER_VERSION

    override fun getUid(): Int = serverUid

    override fun checkPermission(permission: String?): Int {
        enforceCallingPermission("checkPermission")
        return PackageManager.PERMISSION_GRANTED
    }

    override fun newProcess(cmd: Array<out String>?, env: Array<out String>?, dir: String?): IRemoteProcess {
        enforceCallingPermission("newProcess")
        val command = cmd?.toList()?.toTypedArray() ?: arrayOf("sh")
        val proc = try {
            Runtime.getRuntime().exec(command, env, dir?.let(::File))
        } catch (e: IOException) {
            throw IllegalStateException(e.message)
        }
        return ArkitakRemoteProcess(proc)
    }

    override fun getSELinuxContext(): String {
        return try {
            File("/proc/self/attr/current").takeIf { it.canRead() }?.readText()?.trim()?.trimEnd('\u0000')
                ?: "u:r:shell:s0"
        } catch (_: Throwable) {
            "u:r:shell:s0"
        }
    }

    override fun getSystemProperty(name: String?, defaultValue: String?): String {
        if (name.isNullOrBlank()) return defaultValue.orEmpty()
        return try {
            val sp = Class.forName("android.os.SystemProperties")
            sp.getMethod("get", String::class.java, String::class.java)
                .invoke(null, name, defaultValue.orEmpty()) as? String ?: defaultValue.orEmpty()
        } catch (_: Throwable) {
            defaultValue.orEmpty()
        }
    }

    override fun setSystemProperty(name: String?, value: String?) {
        enforceCallingPermission("setSystemProperty")
        if (name.isNullOrBlank()) return
        try {
            val sp = Class.forName("android.os.SystemProperties")
            sp.getMethod("set", String::class.java, String::class.java).invoke(null, name, value.orEmpty())
        } catch (t: Throwable) {
            throw IllegalStateException("Unable to set property $name: ${t.message}")
        }
    }

    override fun addUserService(conn: IShizukuServiceConnection?, args: Bundle?): Int {
        enforceCallingPermission("addUserService")
        if (conn == null || args == null) return -1
        val comp: ComponentName? = if (Build.VERSION.SDK_INT >= 33) {
            args.getParcelable(ShizukuApiConstants.USER_SERVICE_ARG_COMPONENT, ComponentName::class.java)
        } else {
            @Suppress("DEPRECATION")
            args.getParcelable(ShizukuApiConstants.USER_SERVICE_ARG_COMPONENT)
        }
        val component = comp ?: return -1
        val tag = args.getString(ShizukuApiConstants.USER_SERVICE_ARG_TAG)
        val key = "${component.packageName}:${tag ?: component.className}"
        val noCreate = args.getBoolean(ShizukuApiConstants.USER_SERVICE_ARG_NO_CREATE, false)
        val daemon = args.getBoolean(ShizukuApiConstants.USER_SERVICE_ARG_DAEMON, true)
        val debug = args.getBoolean(ShizukuApiConstants.USER_SERVICE_ARG_DEBUGGABLE, false)
        val suffix = args.getString(ShizukuApiConstants.USER_SERVICE_ARG_PROCESS_NAME) ?: "user_service"
        val use32 = args.getBoolean(ShizukuApiConstants.USER_SERVICE_ARG_USE_32_BIT_APP_PROCESS, false)

        val existing = userServices[key]
        if (existing != null) {
            existing.connections.add(conn)
            existing.serviceBinder?.let { binder ->
                runCatching { conn.connected(binder) }
            }
            return ServerConstants.SERVER_VERSION
        }
        if (noCreate) return -1

        val token = UUID.randomUUID().toString()
        val callingUid = Binder.getCallingUid()
        val record = UserServiceRecord(token = token, key = key, callingUid = callingUid, daemon = daemon)
        record.connections.add(conn)
        userServices[key] = record

        val apkPath = resolvePackageSourceDir(component.packageName, getUserId(callingUid)) ?: hostSourceDir
        val combinedCp = buildList {
            if (apkPath.isNotBlank()) add(apkPath)
            if (hostSourceDir.isNotBlank() && hostSourceDir != apkPath) add(hostSourceDir)
        }.joinToString(":")
        val escapedCp = combinedCp.replace("'", "'\\''")
        val escapedApk = apkPath.replace("'", "'\\''")
        val appProcess = if (use32 && File("/system/bin/app_process32").exists()) {
            "/system/bin/app_process32"
        } else {
            File("/system/bin/app_process64").takeIf { it.exists() }?.absolutePath ?: "/system/bin/app_process"
        }
        val cmd = buildString {
            append("env CLASSPATH='").append(escapedCp).append("' ")
            append(appProcess).append(" /system/bin ")
            append("--nice-name=").append(component.packageName).append(':').append(suffix).append(' ')
            append(ArkitakUserServiceMain::class.java.name).append(' ')
            append("--token=").append(token).append(' ')
            append("--package=").append(component.packageName).append(' ')
            append("--class=").append(component.className).append(' ')
            append("--uid=").append(callingUid).append(' ')
            append("--host-package=").append(hostPackageName).append(' ')
            append("--apk='").append(escapedApk).append('\'')
            if (debug) append(" --debug-name=").append(component.packageName).append(':').append(suffix)
        }
        thread(isDaemon = true) {
            try {
                val p = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
                record.process = p
                p.waitFor()
            } catch (t: Throwable) {
                Log.w(TAG, "UserService spawn error for $key: ${t.message}")
            } finally {
                val current = userServices[key]
                if (current === record) {
                    userServices.remove(key)
                    record.connections.toList().forEach { runCatching { it.died() } }
                }
            }
        }
        return ServerConstants.SERVER_VERSION
    }

    override fun removeUserService(conn: IShizukuServiceConnection?, args: Bundle?): Int {
        enforceCallingPermission("removeUserService")
        val comp: ComponentName? = if (args != null) {
            if (Build.VERSION.SDK_INT >= 33) {
                args.getParcelable(ShizukuApiConstants.USER_SERVICE_ARG_COMPONENT, ComponentName::class.java)
            } else {
                @Suppress("DEPRECATION")
                args.getParcelable(ShizukuApiConstants.USER_SERVICE_ARG_COMPONENT)
            }
        } else null
        comp ?: return 0
        val tag = args?.getString(ShizukuApiConstants.USER_SERVICE_ARG_TAG)
        val key = "${comp.packageName}:${tag ?: comp.className}"
        val record = userServices[key] ?: return 0
        if (conn != null) record.connections.remove(conn)
        if (!record.daemon && record.connections.isEmpty()) {
            userServices.remove(key)
            runCatching { record.process?.destroy() }
        }
        return 0
    }

    @SuppressLint("RestrictedApi")
    override fun attachUserService(binder: IBinder?, options: Bundle?) {
        if (binder == null || options == null) return
        val token = options.getString(ShizukuApiConstants.USER_SERVICE_ARG_TOKEN) ?: return
        val record = userServices.values.firstOrNull { it.token == token } ?: return
        record.serviceBinder = binder
        runCatching {
            binder.linkToDeath({
                userServices.remove(record.key)
                record.connections.toList().forEach { runCatching { it.died() } }
            }, 0)
        }
        record.connections.toList().forEach { conn ->
            runCatching { conn.connected(binder) }
        }
    }

    override fun checkSelfPermission(): Boolean {
        val uid = Binder.getCallingUid()
        val pid = Binder.getCallingPid()
        if (isManagerCaller(uid)) return true
        val rec = findClient(uid, pid)
        if (rec != null) return rec.allowed
        return configStore.find(uid)?.isAllowed() == true
    }

    override fun requestPermission(requestCode: Int) {
        val callingUid = Binder.getCallingUid()
        val callingPid = Binder.getCallingPid()
        if (isManagerCaller(callingUid)) {
            findClient(callingUid, callingPid)?.dispatchRequestPermissionResult(requestCode, true)
            return
        }
        val client = findClient(callingUid, callingPid)
        if (client?.allowed == true || configStore.find(callingUid)?.isAllowed() == true) {
            client?.dispatchRequestPermissionResult(requestCode, true)
            return
        }
        val entry = configStore.find(callingUid)
        if (entry != null && entry.isDenied()) {
            client?.dispatchRequestPermissionResult(requestCode, false)
            return
        }

        val pkgName = client?.packageName ?: resolvePackagesForUid(callingUid).firstOrNull().orEmpty()
        dispatchPermissionConfirmationToHost(callingUid, callingPid, requestCode, pkgName)
    }

    override fun shouldShowRequestPermissionRationale(): Boolean {
        val callingUid = Binder.getCallingUid()
        if (isManagerCaller(callingUid)) return false
        return configStore.find(callingUid)?.isDenied() == true
    }

    override fun attachApplication(application: IShizukuApplication?, args: Bundle?) {
        if (application == null || args == null) return
        val callingUid = Binder.getCallingUid()
        val callingPid = Binder.getCallingPid()
        val pkgName = args.getString(ShizukuApiConstants.ATTACH_APPLICATION_PACKAGE_NAME)
            ?: resolvePackagesForUid(callingUid).firstOrNull()
            ?: "uid:$callingUid"
        val apiVersion = args.getInt(ShizukuApiConstants.ATTACH_APPLICATION_API_VERSION, -1)

        val autoAllowed = isManagerCaller(callingUid) || configStore.find(callingUid)?.isAllowed() == true
        val record = ClientRecord(callingUid, callingPid, application, pkgName, apiVersion, autoAllowed)
        runCatching {
            application.asBinder().linkToDeath({ clients.remove(record) }, 0)
        }
        synchronized(clients) {
            clients.removeAll { it.uid == callingUid && it.pid == callingPid }
            clients.add(record)
        }

        val reply = Bundle().apply {
            putInt(ShizukuApiConstants.BIND_APPLICATION_SERVER_VERSION, ServerConstants.SERVER_VERSION)
            putInt(ShizukuApiConstants.BIND_APPLICATION_SERVER_PATCH_VERSION, ServerConstants.SERVER_PATCH_VERSION)
            putInt(ShizukuApiConstants.BIND_APPLICATION_SERVER_UID, serverUid)
            putString(ShizukuApiConstants.BIND_APPLICATION_SERVER_SECONTEXT, getSELinuxContext())
            putBoolean(ShizukuApiConstants.BIND_APPLICATION_PERMISSION_GRANTED, autoAllowed)
            putBoolean(
                ShizukuApiConstants.BIND_APPLICATION_SHOULD_SHOW_REQUEST_PERMISSION_RATIONALE,
                configStore.find(callingUid)?.isDenied() == true
            )
        }
        try {
            application.bindApplication(reply)
        } catch (t: Throwable) {
            Log.w(TAG, "bindApplication failed for $pkgName: ${t.message}")
        }
    }

    override fun exit() {
        enforceManagerPermission("exit")
        Log.i(TAG, "ArkitakShizukuService exiting on manager request.")
        exitProcess(0)
    }

    override fun dispatchPackageChanged(intent: Intent?) {
        // Not required outside Sui mode
    }

    override fun isHidden(uid: Int): Boolean = false

    override fun dispatchPermissionConfirmationResult(
        requestUid: Int,
        requestPid: Int,
        requestCode: Int,
        data: Bundle?
    ) {
        enforceManagerPermission("dispatchPermissionConfirmationResult")
        val allowed = data?.getBoolean(ShizukuApiConstants.REQUEST_PERMISSION_REPLY_ALLOWED, false) ?: false
        val onetime = data?.getBoolean(ShizukuApiConstants.REQUEST_PERMISSION_REPLY_IS_ONETIME, false) ?: false
        val packages = resolvePackagesForUid(requestUid)
        for (client in findClientsByUid(requestUid)) {
            client.allowed = allowed
            client.dispatchRequestPermissionResult(requestCode, allowed)
        }
        if (!onetime) {
            updateFlagsForUid(
                requestUid,
                ServerConstants.MASK_PERMISSION,
                if (allowed) ServerConstants.FLAG_ALLOWED else ServerConstants.FLAG_DENIED,
                packages
            )
        }
    }

    override fun getFlagsForUid(uid: Int, mask: Int): Int {
        enforceManagerPermission("getFlagsForUid")
        return (configStore.find(uid)?.flags ?: 0) and mask
    }

    override fun updateFlagsForUid(uid: Int, mask: Int, value: Int) {
        updateFlagsForUid(uid, mask, value, resolvePackagesForUid(uid))
    }

    private fun updateFlagsForUid(uid: Int, mask: Int, value: Int, packages: List<String>) {
        enforceManagerPermission("updateFlagsForUid")
        configStore.update(uid, packages.takeIf { it.isNotEmpty() }, mask, value)
        if ((mask and ServerConstants.MASK_PERMISSION) != 0) {
            val allowed = (value and ServerConstants.FLAG_ALLOWED) != 0
            for (client in findClientsByUid(uid)) {
                client.allowed = allowed
            }
        }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        when (code) {
            ServerConstants.BINDER_TRANSACTION_transact -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                transactRemote(data, reply, flags)
                return true
            }
            ServerConstants.BINDER_TRANSACTION_getApplications -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceManagerPermission("getApplications")
                val userId = data.readInt()
                val result = buildApplicationsSlice(userId)
                reply?.writeNoException()
                writeParcelableListSliceCompat(reply, result)
                return true
            }
        }
        return super.onTransact(code, data, reply, flags)
    }

    private fun transactRemote(data: Parcel, reply: Parcel?, flags: Int) {
        enforceCallingPermission("transactRemote")
        val targetBinder = data.readStrongBinder()
        val targetCode = data.readInt()
        val newData = Parcel.obtain()
        try {
            newData.appendFrom(data, data.dataPosition(), data.dataAvail())
            val id = Binder.clearCallingIdentity()
            try {
                targetBinder.transact(targetCode, newData, reply, flags)
            } finally {
                Binder.restoreCallingIdentity(id)
            }
        } finally {
            newData.recycle()
        }
    }

    private fun buildApplicationsSlice(userId: Int): List<PackageInfo> {
        val out = ArrayList<PackageInfo>()
        for (pi in getInstalledPackagesViaHiddenApi(PackageManager.GET_PERMISSIONS or PackageManager.GET_META_DATA, userId)) {
            if (pi.packageName == hostPackageName || pi.packageName == ServerConstants.MANAGER_APPLICATION_ID) continue
            val uid = pi.applicationInfo?.uid ?: continue
            val entry = configStore.find(uid)
            val flags = (entry?.flags ?: 0) and ServerConstants.MASK_PERMISSION
            val declaresV3 = pi.applicationInfo?.metaData?.getBoolean("moe.shizuku.client.V3_SUPPORT", false) == true
            val requestsPerm = pi.requestedPermissions?.contains(ServerConstants.PERMISSION) == true
            if (flags != 0 || (declaresV3 && requestsPerm)) {
                out.add(pi)
            }
        }
        return out
    }

    private fun writeParcelableListSliceCompat(reply: Parcel?, items: List<PackageInfo>) {
        if (reply == null) return
        try {
            val cls = Class.forName("rikka.parcelablelist.ParcelableListSlice")
            val ctor = cls.getConstructor(List::class.java)
            val slice = ctor.newInstance(items) as android.os.Parcelable
            slice.writeToParcel(reply, android.os.Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
        } catch (_: Throwable) {
            reply.writeInt(items.size)
            for (item in items) {
                reply.writeParcelable(item, android.os.Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
            }
        }
    }

    private fun dispatchPermissionConfirmationToHost(
        requestUid: Int,
        requestPid: Int,
        requestCode: Int,
        packageName: String
    ) {
        // Notify ARKITAK's in-app permission request queue + open confirmation activity
        val broadcastIntent = Intent(ServerConstants.ARKITAK_PERMISSION_EVENT_ACTION).apply {
            setPackage(hostPackageName)
            putExtra("uid", requestUid)
            putExtra("pid", requestPid)
            putExtra("requestCode", requestCode)
            putExtra("packageName", packageName)
        }
        val uiIntent = Intent(ServerConstants.ARKITAK_REQUEST_PERMISSION_ACTION).apply {
            setPackage(hostPackageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            putExtra("uid", requestUid)
            putExtra("pid", requestPid)
            putExtra("requestCode", requestCode)
            putExtra("packageName", packageName)
        }
        startBroadcastViaHiddenApi(broadcastIntent, getUserId(requestUid))
        startActivityViaHiddenApi(uiIntent, getUserId(requestUid))
    }

    private fun sendBinderToAllClients() {
        for (userId in getUserIdsViaHiddenApi()) {
            sendBinderToUserApp(hostPackageName, userId)
            val packages = getInstalledPackagesViaHiddenApi(PackageManager.GET_PERMISSIONS, userId)
            for (pi in packages) {
                if (pi.packageName == hostPackageName) continue
                val reqs = pi.requestedPermissions ?: continue
                if (ServerConstants.PERMISSION in reqs || pi.packageName == ServerConstants.MANAGER_APPLICATION_ID) {
                    sendBinderToUserApp(pi.packageName, userId)
                }
            }
        }
    }

    private fun monitorForegroundRequests() {
        // Watch host APK still present so orphan server exits cleanly if ARKITAK is uninstalled
        mainHandler.postDelayed(object : Runnable {
            override fun run() {
                if (!File(hostSourceDir).exists()) {
                    Log.w(TAG, "Host APK $hostSourceDir removed; shutting down server.")
                    exitProcess(ServerConstants.MANAGER_APP_NOT_FOUND)
                }
                mainHandler.postDelayed(this, 10_000L)
            }
        }, 10_000L)
    }

    @SuppressLint("RestrictedApi")
    private fun sendBinderBroadcastFallback(packageName: String, userId: Int) {
        if (packageName != hostPackageName) return
        val binderIntent = Intent(ServerConstants.ARKITAK_BINDER_ACTION).apply {
            setPackage(hostPackageName)
            component = ComponentName(hostPackageName, "com.jarvis.assistant.shizuku.ShizukuBinderReceiver")
            putExtra(ServerConstants.EXTRA_BINDER, BinderContainer(this@ArkitakShizukuService))
        }
        startBroadcastViaHiddenApi(binderIntent, userId)
        println("Dispatched fallback Binder broadcast to $hostPackageName (user $userId)")
    }

    @SuppressLint("RestrictedApi")
    private fun sendBinderToUserApp(packageName: String, userId: Int) {
        val authority = "$packageName.shizuku"
        val token = Binder()
        try {
            val am = getActivityManagerService() ?: run {
                println("sendBinderToUserApp($packageName): IActivityManager unavailable")
                return
            }
            val amIfc = runCatching { Class.forName("android.app.IActivityManager") }.getOrNull() ?: am.javaClass
            val getProvider = runCatching {
                amIfc.getMethod(
                    "getContentProviderExternal",
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    IBinder::class.java,
                    String::class.java
                )
            }.getOrNull() ?: runCatching {
                amIfc.getMethod(
                    "getContentProviderExternal",
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    IBinder::class.java
                )
            }.getOrNull() ?: amIfc.methods.firstOrNull {
                it.name == "getContentProviderExternal" && it.parameterTypes.size >= 3
            } ?: am.javaClass.methods.firstOrNull {
                it.name == "getContentProviderExternal" && it.parameterTypes.size >= 3
            } ?: run {
                println("sendBinderToUserApp($packageName): getContentProviderExternal not found")
                return
            }
            getProvider.isAccessible = true
            val holder = when (getProvider.parameterTypes.size) {
                4 -> getProvider.invoke(am, authority, userId, token, authority)
                3 -> getProvider.invoke(am, authority, userId, token)
                else -> null
            } ?: run {
                println("sendBinderToUserApp($packageName, u$userId): getContentProviderExternal returned null for $authority")
                return
            }
            val providerField = holder.javaClass.getField("provider").apply { isAccessible = true }.get(holder) ?: run {
                println("sendBinderToUserApp($packageName): ContentProviderHolder.provider is null")
                return
            }
            val bundle = Bundle().apply {
                putParcelable(ServerConstants.EXTRA_BINDER, BinderContainer(this@ArkitakShizukuService))
            }
            val called = callContentProviderCompat(providerField, authority, "sendBinder", bundle)
            if (called) {
                val msg = "Sent Shizuku binder to $packageName (user $userId)"
                Log.i(TAG, msg)
                println(msg)
            } else {
                val msg = "callContentProviderCompat returned false for $packageName (user $userId)"
                Log.w(TAG, msg)
                println(msg)
            }
            runCatching {
                val removeAsUser = amIfc.methods.firstOrNull {
                    it.name == "removeContentProviderExternalAsUser" && it.parameterTypes.size == 3
                }
                if (removeAsUser != null) {
                    removeAsUser.isAccessible = true
                    removeAsUser.invoke(am, authority, token, userId)
                } else {
                    val removeProvider = amIfc.methods.firstOrNull { it.name == "removeContentProviderExternal" }
                        ?: am.javaClass.methods.firstOrNull { it.name == "removeContentProviderExternal" }
                    removeProvider?.let {
                        it.isAccessible = true
                        it.invoke(am, authority, token)
                    }
                }
            }
        } catch (t: Throwable) {
            val real = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
            val msg = "sendBinderToUserApp($packageName) error: ${real.javaClass.simpleName}: ${real.message}"
            Log.w(TAG, msg)
            println(msg)
        }
    }

    private fun callContentProviderCompat(provider: Any, authority: String, method: String, extras: Bundle): Boolean {
        val icpClass = runCatching { Class.forName("android.content.IContentProvider") }.getOrNull()
        val candidateMethods = buildList {
            if (icpClass != null) addAll(icpClass.methods.filter { it.name == "call" })
            addAll(provider.javaClass.methods.filter { it.name == "call" })
        }.sortedBy { m ->
            when {
                m.parameterTypes.firstOrNull()?.name == "android.content.AttributionSource" -> 0
                m.parameterTypes.size == 6 && m.parameterTypes[0] == String::class.java -> 1
                m.parameterTypes.size == 5 && m.parameterTypes[0] == String::class.java -> 2
                else -> 3
            }
        }
        val pkg = if (serverUid == 0) "root" else "com.android.shell"
        var lastError: Throwable? = null
        for (m in candidateMethods) {
            val p = m.parameterTypes
            try {
                m.isAccessible = true
                when {
                    // Android 12+ AttributionSource: call(AttributionSource, String authority, String method, String arg, Bundle extras)
                    p.size == 5 && p[0].name == "android.content.AttributionSource" -> {
                        val attr: Any? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            runCatching {
                                val b = android.content.AttributionSource.Builder(serverUid)
                                    .setPackageName(pkg)
                                runCatching {
                                    b.javaClass.getMethod("setPid", Int::class.javaPrimitiveType)
                                        .invoke(b, Process.myPid())
                                }
                                b.build()
                            }.getOrNull()
                        } else {
                            null
                        } ?: runCatching {
                            val attrCls = Class.forName("android.content.AttributionSource")
                            val ctor = attrCls.getConstructor(Int::class.javaPrimitiveType, String::class.java, String::class.java)
                            ctor.isAccessible = true
                            ctor.newInstance(serverUid, pkg, null)
                        }.getOrNull()
                        if (attr != null) {
                            m.invoke(provider, attr, authority, method, null, extras)
                            return true
                        }
                    }
                    // Android 11: call(String callingPkg, String attributionTag, String authority, String method, String arg, Bundle extras)
                    p.size == 6 && p[0] == String::class.java -> {
                        m.invoke(provider, pkg, null, authority, method, null, extras)
                        return true
                    }
                    // Android 10: call(String callingPkg, String authority, String method, String arg, Bundle extras)
                    p.size == 5 && p[0] == String::class.java -> {
                        m.invoke(provider, pkg, authority, method, null, extras)
                        return true
                    }
                    // Android 9-: call(String callingPkg, String method, String arg, Bundle extras)
                    p.size == 4 && p[0] == String::class.java -> {
                        m.invoke(provider, pkg, method, null, extras)
                        return true
                    }
                }
            } catch (t: Throwable) {
                lastError = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
            }
        }
        if (lastError != null) {
            println("callContentProviderCompat error: ${lastError.javaClass.simpleName}: ${lastError.message}")
        }
        return false
    }

    private fun getService(name: String): IBinder? = runCatching {
        val sm = Class.forName("android.os.ServiceManager")
        val m = sm.getMethod("getService", String::class.java).apply { isAccessible = true }
        m.invoke(null, name) as? IBinder
    }.getOrNull()

    private fun getActivityManagerService(): Any? = runCatching {
        val binder = getService(Context.ACTIVITY_SERVICE) ?: return null
        val stub = Class.forName("android.app.IActivityManager\$Stub")
        stub.getMethod("asInterface", IBinder::class.java).apply { isAccessible = true }.invoke(null, binder)
    }.getOrNull()

    private fun getPackageManagerService(): Any? = runCatching {
        val binder = getService("package") ?: return null
        val stub = Class.forName("android.content.pm.IPackageManager\$Stub")
        stub.getMethod("asInterface", IBinder::class.java).apply { isAccessible = true }.invoke(null, binder)
    }.getOrNull()

    private fun getUserIdsViaHiddenApi(): List<Int> {
        return try {
            val binder = getService(Context.USER_SERVICE) ?: return listOf(0)
            val stub = Class.forName("android.os.IUserManager\$Stub")
            val um = stub.getMethod("asInterface", IBinder::class.java).apply { isAccessible = true }.invoke(null, binder)
            val umIfc = runCatching { Class.forName("android.os.IUserManager") }.getOrNull() ?: um.javaClass
            val method = umIfc.methods.firstOrNull { it.name == "getUsers" }
                ?: um.javaClass.methods.firstOrNull { it.name == "getUsers" }
                ?: return listOf(0)
            method.isAccessible = true
            val users = when (method.parameterTypes.size) {
                1 -> method.invoke(um, false) as? List<*>
                3 -> method.invoke(um, false, false, false) as? List<*>
                else -> null
            } ?: return listOf(0)
            users.mapNotNull { u -> runCatching { u?.javaClass?.getField("id")?.apply { isAccessible = true }?.getInt(u) }.getOrNull() }
                .ifEmpty { listOf(0) }
        } catch (_: Throwable) {
            listOf(0)
        }
    }

    private fun resolvePackageUid(packageName: String, userId: Int): Int = try {
        val pm = getPackageManagerService() ?: return -1
        val pmIfc = runCatching { Class.forName("android.content.pm.IPackageManager") }.getOrNull() ?: pm.javaClass
        val m = pmIfc.methods.firstOrNull {
            it.name == "getPackageUid" && it.parameterTypes.size == 3
        } ?: pm.javaClass.methods.firstOrNull {
            it.name == "getPackageUid" && it.parameterTypes.size == 3
        } ?: return -1
        m.isAccessible = true
        if (m.parameterTypes[1] == Long::class.javaPrimitiveType) {
            m.invoke(pm, packageName, 0L, userId) as? Int ?: -1
        } else {
            m.invoke(pm, packageName, 0, userId) as? Int ?: -1
        }
    } catch (_: Throwable) {
        -1
    }

    private fun resolvePackageSourceDir(packageName: String, userId: Int): String? = try {
        val pm = getPackageManagerService() ?: return null
        val pmIfc = runCatching { Class.forName("android.content.pm.IPackageManager") }.getOrNull() ?: pm.javaClass
        val m = pmIfc.methods.firstOrNull {
            it.name == "getApplicationInfo" && it.parameterTypes.size == 3
        } ?: pm.javaClass.methods.firstOrNull {
            it.name == "getApplicationInfo" && it.parameterTypes.size == 3
        } ?: return null
        m.isAccessible = true
        val ai = if (m.parameterTypes[1] == Long::class.javaPrimitiveType) {
            m.invoke(pm, packageName, 0L, userId)
        } else {
            m.invoke(pm, packageName, 0, userId)
        } as? android.content.pm.ApplicationInfo
        ai?.sourceDir
    } catch (_: Throwable) {
        null
    }

    private fun resolvePackagesForUid(uid: Int): List<String> = try {
        val pm = getPackageManagerService() ?: return emptyList()
        val pmIfc = runCatching { Class.forName("android.content.pm.IPackageManager") }.getOrNull() ?: pm.javaClass
        val m = pmIfc.getMethod("getPackagesForUid", Int::class.javaPrimitiveType).apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (m.invoke(pm, uid) as? Array<String>)?.toList() ?: emptyList()
    } catch (_: Throwable) {
        emptyList()
    }

    private fun getInstalledPackagesViaHiddenApi(flags: Int, userId: Int): List<PackageInfo> {
        return try {
            val pm = getPackageManagerService() ?: return emptyList()
            val pmIfc = runCatching { Class.forName("android.content.pm.IPackageManager") }.getOrNull() ?: pm.javaClass
            val m = pmIfc.methods.firstOrNull {
                it.name == "getInstalledPackages" && it.parameterTypes.size == 2
            } ?: pm.javaClass.methods.firstOrNull {
                it.name == "getInstalledPackages" && it.parameterTypes.size == 2
            } ?: return emptyList()
            m.isAccessible = true
            val slice = if (m.parameterTypes[0] == Long::class.javaPrimitiveType) {
                m.invoke(pm, flags.toLong(), userId)
            } else {
                m.invoke(pm, flags, userId)
            } ?: return emptyList()
            val getList = slice.javaClass.getMethod("getList").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            getList.invoke(slice) as? List<PackageInfo> ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun startActivityViaHiddenApi(intent: Intent, userId: Int) {
        try {
            val am = getActivityManagerService() ?: return
            val pkg = if (serverUid == 0) "root" else "com.android.shell"
            val amIfc = runCatching { Class.forName("android.app.IActivityManager") }.getOrNull() ?: am.javaClass
            val m = amIfc.methods.firstOrNull { it.name == "startActivityAsUser" }
                ?: am.javaClass.methods.firstOrNull { it.name == "startActivityAsUser" }
            if (m != null && m.parameterTypes.size >= 10) {
                m.isAccessible = true
                val p = m.parameterTypes
                val args = arrayOfNulls<Any?>(p.size)
                for (i in p.indices) {
                    args[i] = when (p[i]) {
                        Int::class.javaPrimitiveType -> 0
                        Boolean::class.javaPrimitiveType -> false
                        Long::class.javaPrimitiveType -> 0L
                        else -> null
                    }
                }
                args[0] = null // IApplicationThread
                args[1] = pkg
                var idx = 2
                if (idx < p.size && p[idx] == String::class.java) {
                    args[idx++] = null // callingFeatureId / attributionTag
                }
                if (idx < p.size) args[idx++] = intent
                if (idx < p.size) args[idx++] = intent.type
                if (idx < p.size) args[idx++] = null // resultTo
                if (idx < p.size) args[idx++] = null // resultWho
                if (idx < p.size) args[idx++] = 0 // requestCode
                if (idx < p.size) args[idx++] = 0 // flags
                if (idx < p.size) args[idx++] = null // profilerInfo
                if (idx < p.size) args[idx++] = null // options
                if (idx < p.size && p[idx] == Int::class.javaPrimitiveType) {
                    args[idx] = userId
                } else if (p.lastOrNull() == Int::class.javaPrimitiveType) {
                    args[p.lastIndex] = userId
                }
                m.invoke(am, *args)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "startActivityAsUser failed: ${t.message}")
        }
    }

    private fun startBroadcastViaHiddenApi(intent: Intent, userId: Int) {
        try {
            val am = getActivityManagerService() ?: return
            val amIfc = runCatching { Class.forName("android.app.IActivityManager") }.getOrNull() ?: am.javaClass
            val mWithFeature = (amIfc.methods.firstOrNull {
                it.name == "broadcastIntentWithFeature" && it.parameterTypes.size >= 13 && it.parameterTypes.getOrNull(2) == Intent::class.java
            } ?: am.javaClass.methods.firstOrNull {
                it.name == "broadcastIntentWithFeature" && it.parameterTypes.size >= 13 && it.parameterTypes.getOrNull(2) == Intent::class.java
            })
            val mLegacy = (amIfc.methods.firstOrNull {
                it.name == "broadcastIntent" && it.parameterTypes.size >= 12 && it.parameterTypes.getOrNull(1) == Intent::class.java
            } ?: am.javaClass.methods.firstOrNull {
                it.name == "broadcastIntent" && it.parameterTypes.size >= 12 && it.parameterTypes.getOrNull(1) == Intent::class.java
            })
            val method = mWithFeature ?: mLegacy ?: return
            method.isAccessible = true
            val p = method.parameterTypes
            val args = arrayOfNulls<Any?>(p.size)
            for (i in p.indices) {
                args[i] = when (p[i]) {
                    Int::class.javaPrimitiveType -> 0
                    Boolean::class.javaPrimitiveType -> false
                    Long::class.javaPrimitiveType -> 0L
                    else -> null
                }
            }
            var idx = 0
            args[idx++] = null // caller
            if (method === mWithFeature) {
                args[idx++] = null // callingFeatureId
            }
            args[idx++] = intent
            args[idx++] = null // resolvedType
            args[idx++] = null // resultTo
            args[idx++] = 0 // resultCode
            args[idx++] = null // resultData
            args[idx++] = null // map
            // Skip any String[] parameters: requiredPermissions, excludedPermissions, excludedPackages (API 33+)
            while (idx < args.size && p[idx] == Array<String>::class.java) {
                args[idx++] = null
            }
            if (idx < args.size && p[idx] == Int::class.javaPrimitiveType) {
                args[idx++] = -1 // appOp
            }
            if (idx < args.size && p[idx] == Bundle::class.java) {
                args[idx++] = null // options
            }
            if (idx < args.size && p[idx] == Boolean::class.javaPrimitiveType) {
                args[idx++] = false // serialized
            }
            if (idx < args.size && p[idx] == Boolean::class.javaPrimitiveType) {
                args[idx++] = false // sticky
            }
            if (idx < args.size && p[idx] == Int::class.javaPrimitiveType) {
                args[idx] = userId
            } else if (p.lastOrNull() == Int::class.javaPrimitiveType) {
                args[p.lastIndex] = userId
            }
            method.invoke(am, *args)
        } catch (t: Throwable) {
            val real = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
            println("broadcastIntent failed: ${real.javaClass.simpleName}: ${real.message}")
            Log.w(TAG, "broadcastIntent failed: ${real.message}")
        }
    }

    private class ArkitakRemoteProcess(
        private val process: java.lang.Process
    ) : IRemoteProcess.Stub() {

        override fun getOutputStream(): ParcelFileDescriptor = pipeToOutputStream(process.outputStream)
        override fun getInputStream(): ParcelFileDescriptor = pipeFromInputStream(process.inputStream)
        override fun getErrorStream(): ParcelFileDescriptor = pipeFromInputStream(process.errorStream)

        override fun waitFor(): Int = process.waitFor()

        override fun exitValue(): Int = process.exitValue()

        override fun destroy() {
            process.destroy()
        }

        override fun alive(): Boolean = process.isAlive

        override fun waitForTimeout(timeout: Long, unit: String?): Boolean {
            val tu = runCatching { TimeUnit.valueOf(unit ?: "MILLISECONDS") }.getOrDefault(TimeUnit.MILLISECONDS)
            return process.waitFor(timeout, tu)
        }

        private fun pipeFromInputStream(src: java.io.InputStream): ParcelFileDescriptor {
            val pipe = ParcelFileDescriptor.createPipe()
            val readFd = pipe[0]
            val writeFd = pipe[1]
            thread(isDaemon = true) {
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(writeFd).use { dst ->
                        src.copyTo(dst)
                    }
                } catch (_: Throwable) {
                    runCatching { writeFd.close() }
                }
            }
            return readFd
        }

        private fun pipeToOutputStream(dst: java.io.OutputStream): ParcelFileDescriptor {
            val pipe = ParcelFileDescriptor.createPipe()
            val readFd = pipe[0]
            val writeFd = pipe[1]
            thread(isDaemon = true) {
                try {
                    ParcelFileDescriptor.AutoCloseInputStream(readFd).use { src ->
                        src.copyTo(dst)
                    }
                } catch (_: Throwable) {
                    runCatching { readFd.close() }
                }
            }
            return writeFd
        }
    }

    companion object {
        private const val TAG = "ArkitakShizukuServer"
    }
}
