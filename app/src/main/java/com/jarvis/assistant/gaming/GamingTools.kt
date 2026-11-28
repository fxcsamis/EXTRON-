package com.jarvis.assistant.gaming

import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.jarvis.assistant.gaming.catalog.CommandExecutionCenter
import com.jarvis.assistant.gaming.catalog.GamingCommandCatalog
import com.jarvis.assistant.gaming.catalog.ResolveContext
import com.jarvis.assistant.gaming.data.GamingPreferencesStore
import com.jarvis.assistant.gaming.data.GamingRepository
import com.jarvis.assistant.gaming.data.GamingRunMode
import com.jarvis.assistant.gaming.data.MetricModuleId
import com.jarvis.assistant.gaming.data.OverlayLayoutMode
import com.jarvis.assistant.gaming.data.OverlayPresentationMode
import com.jarvis.assistant.gaming.freeze.AppFreezeManager
import com.jarvis.assistant.gaming.metrics.MetricsEngine
import com.jarvis.assistant.gaming.metrics.SensorTemperatureAdvisory
import com.jarvis.assistant.gaming.overlay.FloatingPerformanceOverlay
import com.jarvis.assistant.gaming.overlay.GameGestureLockManager
import com.jarvis.assistant.gaming.privilege.PrivilegeBridge
import com.jarvis.assistant.gaming.thermal.SmartCoolingEngine
import com.jarvis.assistant.gaming.ui.GamingHubActivity
import com.jarvis.assistant.gaming.ui.OverlayConfigActivity
import com.jarvis.assistant.thermal.ThermalMonitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Unified AI/Voice/Telegram/Autonomous tool adapter for ARKITAK's FrameX-powered
 * Gaming Mode, Performance Monitor Overlay, App Freeze Manager, Gesture Lock,
 * Command Execution Center, and Smart Thermal Cooling.
 */
object GamingTools {

    const val TOOL_MONITOR = "gaming_monitor_control"
    const val TOOL_MODE = "gaming_mode_control"
    const val TOOL_FREEZE = "gaming_app_freeze"
    const val TOOL_OVERLAY = "gaming_overlay_config"
    const val TOOL_GESTURE_LOCK = "gaming_gesture_lock"
    const val TOOL_COMMAND_CENTER = "gaming_command_center"
    const val TOOL_SMART_COOLING = "gaming_smart_cooling"

    val TOOL_NAMES: Set<String> = setOf(
        TOOL_MONITOR,
        TOOL_MODE,
        TOOL_FREEZE,
        TOOL_OVERLAY,
        TOOL_GESTURE_LOCK,
        TOOL_COMMAND_CENTER,
        TOOL_SMART_COOLING
    )

    suspend fun handle(name: String, ctx: Context, args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val app = ctx.applicationContext
        try {
            when (name) {
                TOOL_MONITOR -> handleMonitor(app, args)
                TOOL_MODE -> handleMode(app, args)
                TOOL_FREEZE -> handleFreeze(app, args)
                TOOL_OVERLAY -> handleOverlayConfig(app, args)
                TOOL_GESTURE_LOCK -> handleGestureLock(app, args)
                TOOL_COMMAND_CENTER -> handleCommandCenter(app, args)
                TOOL_SMART_COOLING -> handleSmartCooling(app, args)
                else -> JSONObject().put("success", false).put("message", "Unknown gaming tool: $name")
            }
        } catch (t: Throwable) {
            JSONObject().put("success", false).put("message", "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private suspend fun handleMonitor(ctx: Context, args: JSONObject): JSONObject {
        val action = args.optString("action", "status").trim().lowercase(Locale.ROOT)
        val prefs = GamingPreferencesStore.getInstance(ctx)
        val engine = GamingModeEngine.getInstance(ctx)
        val metrics = MetricsEngine.getInstance(ctx)

        return when (action) {
            "start", "on", "enable" -> {
                val modules = parseModuleIds(args)
                val pres = parsePresentation(args.optString("presentation", ""))
                val layout = parseLayout(args.optString("layout", ""))
                if (layout != null) {
                    prefs.updateOverlayConfig { it.copy(layoutMode = layout) }
                }
                val msg = engine.startMonitor(targetedModules = modules, presentationMode = pres)
                val snap = metrics.sampleNow()
                JSONObject()
                    .put("success", true)
                    .put("monitorEnabled", true)
                    .put("overlayPermission", Settings.canDrawOverlays(ctx))
                    .put("overlayShowing", FloatingPerformanceOverlay.getInstance(ctx).isOverlayShowing())
                    .put("targetedModules", JSONArray(modules.map { it.id }))
                    .put("presentation", prefs.overlayConfig.value.presentationMode.key)
                    .put("telemetry", telemetryJson(snap))
                    .put("message", msg)
            }
            "stop", "off", "disable" -> {
                val msg = engine.stopMonitor()
                JSONObject()
                    .put("success", true)
                    .put("monitorEnabled", false)
                    .put("message", msg)
            }
            else -> {
                val snap = metrics.sampleNow()
                val cfg = prefs.overlayConfig.value
                val caps = PrivilegeBridge.getInstance(ctx).refreshState()
                JSONObject()
                    .put("success", true)
                    .put("monitorEnabled", cfg.enabled)
                    .put("runMode", prefs.activeRunMode.value.key)
                    .put("privilegeMode", caps.mode.key)
                    .put("shizukuGranted", caps.shizukuGranted)
                    .put("rootAvailable", caps.rootAvailable)
                    .put("overlayPermission", caps.canDrawOverlays)
                    .put("presentation", cfg.presentationMode.key)
                    .put("layout", cfg.layoutMode.key)
                    .put("targetedModules", JSONArray(cfg.targetedModules.map { it.id }))
                    .put("telemetry", telemetryJson(snap))
                    .put("message", formatTelemetrySummaryBn(snap, caps.shizukuGranted || caps.rootAvailable))
            }
        }
    }

    private suspend fun handleMode(ctx: Context, args: JSONObject): JSONObject {
        val rawMode = args.optString("mode", args.optString("action", "status"))
            .trim()
            .lowercase(Locale.ROOT)
        val gameQuery = args.optString("game_name", args.optString("game", ""))
            .trim()
            .takeIf { it.isNotBlank() }
        val prefs = GamingPreferencesStore.getInstance(ctx)
        val engine = GamingModeEngine.getInstance(ctx)

        parsePresentation(args.optString("presentation", ""))?.let { pres ->
            prefs.updateOverlayConfig { it.copy(presentationMode = pres) }
        }

        return when (rawMode) {
            "gaming", "performance", "high", "on" -> {
                val rep = engine.switchMode(GamingRunMode.GAMING, gameQuery, launchGameAfterBoost = false)
                JSONObject()
                    .put("success", rep.success)
                    .put("mode", rep.mode.key)
                    .put("gamePackage", rep.targetGamePackage ?: "")
                    .put("gameName", rep.targetGameName)
                    .put("actions", JSONArray(rep.actionsDone))
                    .put("message", rep.messageBn)
            }
            "balanced" -> {
                val rep = engine.switchMode(GamingRunMode.BALANCED, gameQuery, launchGameAfterBoost = false)
                JSONObject()
                    .put("success", rep.success)
                    .put("mode", rep.mode.key)
                    .put("gamePackage", rep.targetGamePackage ?: "")
                    .put("gameName", rep.targetGameName)
                    .put("actions", JSONArray(rep.actionsDone))
                    .put("message", rep.messageBn)
            }
            "cooling", "cool" -> {
                val rep = engine.switchMode(GamingRunMode.COOLING, gameQuery, launchGameAfterBoost = false)
                JSONObject()
                    .put("success", rep.success)
                    .put("mode", rep.mode.key)
                    .put("actions", JSONArray(rep.actionsDone))
                    .put("message", rep.messageBn)
            }
            "boost_and_launch", "launch" -> {
                val rep = engine.boostRamAndLaunch(gameQuery)
                JSONObject()
                    .put("success", rep.success)
                    .put("mode", rep.mode.key)
                    .put("gamePackage", rep.targetGamePackage ?: "")
                    .put("gameName", rep.targetGameName)
                    .put("actions", JSONArray(rep.actionsDone))
                    .put("message", rep.messageBn)
            }
            "boost_ram", "ram_boost", "clean_ram" -> {
                val count = engine.boostRamNow()
                JSONObject()
                    .put("success", true)
                    .put("cleanedApps", count)
                    .put("message", "RAM বুস্ট সম্পন্ন: $count টি ব্যাকগ্রাউন্ড অ্যাপ পরিষ্কার করা হয়েছে।")
            }
            "off", "stop", "deactivate" -> {
                val rep = engine.deactivateAll()
                JSONObject()
                    .put("success", rep.success)
                    .put("mode", GamingRunMode.OFF.key)
                    .put("actions", JSONArray(rep.actionsDone))
                    .put("message", rep.messageBn)
            }
            else -> {
                val mode = prefs.activeRunMode.value
                val pkg = prefs.activeGamePackage.value
                val caps = PrivilegeBridge.getInstance(ctx).refreshState()
                JSONObject()
                    .put("success", true)
                    .put("mode", mode.key)
                    .put("gamePackage", pkg ?: "")
                    .put("privilegeMode", caps.mode.key)
                    .put("message", "বর্তমান মোড: ${mode.bnLabel} (${caps.mode.displayName})" + if (!pkg.isNullOrBlank()) " · গেম: $pkg" else "")
            }
        }
    }

    private suspend fun handleFreeze(ctx: Context, args: JSONObject): JSONObject {
        val action = args.optString("action", "status").trim().lowercase(Locale.ROOT)
        val allowPhone = args.optBoolean("allow_phone_freeze", false)
        val freezeManager = AppFreezeManager.getInstance(ctx)
        val repo = GamingRepository.getInstance(ctx)
        val prefs = GamingPreferencesStore.getInstance(ctx)

        return when (action) {
            "freeze", "suspend" -> {
                val queries = parseStringList(args, "packages_or_names", "packages", "apps")
                if (queries.isEmpty()) {
                    return JSONObject().put("success", false).put("message", "কোন অ্যাপগুলো ফ্রিজ করতে হবে তার নাম বা প্যাকেজ দিন।")
                }
                val resolvedPkgs = resolvePackagesOrNames(ctx, queries)
                if (resolvedPkgs.isEmpty()) {
                    return JSONObject().put("success", false).put("message", "প্রদত্ত নামের কোনো ইনস্টল করা অ্যাপ পাওয়া যায়নি।")
                }
                val rep = freezeManager.freezePackages(
                    candidates = resolvedPkgs,
                    includePhoneOverride = allowPhone,
                    activeGamePackage = prefs.activeGamePackage.value
                )
                JSONObject()
                    .put("success", rep.frozenNow.isNotEmpty())
                    .put("frozen", JSONArray(rep.frozenNow))
                    .put("unsupported", JSONArray(rep.unsupported))
                    .put("failed", JSONArray(rep.failed))
                    .put("protectedSkipped", JSONArray(rep.protectedSkipped.entries.map { "${it.key}:${it.value.name}" }))
                    .put("message", rep.message)
            }
            "unfreeze", "unsuspend" -> {
                val queries = parseStringList(args, "packages_or_names", "packages", "apps")
                if (queries.isEmpty()) {
                    val rep = freezeManager.emergencyUnfreezeAll()
                    return JSONObject()
                        .put("success", rep.failed.isEmpty())
                        .put("unfrozen", JSONArray(rep.frozenNow))
                        .put("failed", JSONArray(rep.failed))
                        .put("message", rep.message)
                }
                val resolvedPkgs = resolvePackagesOrNames(ctx, queries)
                val rep = freezeManager.unfreezePackages(resolvedPkgs)
                JSONObject()
                    .put("success", rep.frozenNow.isNotEmpty() || rep.failed.isEmpty())
                    .put("unfrozen", JSONArray(rep.frozenNow))
                    .put("failed", JSONArray(rep.failed))
                    .put("message", rep.message)
            }
            "unfreeze_all", "emergency_unfreeze" -> {
                val rep = freezeManager.emergencyUnfreezeAll()
                JSONObject()
                    .put("success", rep.failed.isEmpty())
                    .put("unfrozen", JSONArray(rep.frozenNow))
                    .put("failed", JSONArray(rep.failed))
                    .put("message", rep.message)
            }
            else -> {
                val frozen = repo.getCurrentlyFrozenApps()
                val caps = PrivilegeBridge.getInstance(ctx).refreshState()
                JSONObject()
                    .put("success", true)
                    .put("canSuspendApps", caps.canSuspendApps)
                    .put("frozenCount", frozen.size)
                    .put("frozenPackages", JSONArray(frozen.map { it.packageName }))
                    .put("message", if (frozen.isEmpty()) "কোনো অ্যাপ বর্তমানে ফ্রিজ করা নেই (Phone/Dialer ও ARKITAK সুরক্ষিত)।" else "${frozen.size}টি অ্যাপ ফ্রিজ আছে: ${frozen.joinToString { it.displayName }}")
            }
        }
    }

    private fun handleOverlayConfig(ctx: Context, args: JSONObject): JSONObject {
        val action = args.optString("action", "status").trim().lowercase(Locale.ROOT)
        val prefs = GamingPreferencesStore.getInstance(ctx)

        return when (action) {
            "open_customizer", "open", "customize", "design" -> {
                ctx.startActivity(
                    Intent(ctx, OverlayConfigActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                JSONObject()
                    .put("success", true)
                    .put("message", "Floating Overlay ডিজাইন ও কাস্টমাইজার স্ক্রিন খোলা হয়েছে। এখান থেকে Minimal/Compact/Expanded, Bubble বা Simple মোড এবং প্রতিটি মডিউল সাজাতে পারবেন।")
            }
            "set_layout" -> {
                val layout = parseLayout(args.optString("layout", ""))
                    ?: return JSONObject().put("success", false).put("message", "Invalid layout. Use: minimal, compact, or expanded.")
                prefs.updateOverlayConfig { it.copy(layoutMode = layout) }
                JSONObject()
                    .put("success", true)
                    .put("layout", layout.key)
                    .put("message", "ওভারলে লেআউট '${layout.label}' এ পরিবর্তন করা হয়েছে।")
            }
            "set_presentation" -> {
                val pres = parsePresentation(args.optString("presentation", ""))
                    ?: return JSONObject().put("success", false).put("message", "Invalid presentation. Use: simple or bubble.")
                prefs.updateOverlayConfig { it.copy(presentationMode = pres) }
                JSONObject()
                    .put("success", true)
                    .put("presentation", pres.key)
                    .put("message", "ওভারলে মোড '${pres.label}' সেট হয়েছে।")
            }
            "set_opacity" -> {
                val op = args.optDouble("opacity", 0.88).toFloat().coerceIn(0.4f, 1.0f)
                prefs.updateOverlayConfig { it.copy(opacity = op) }
                JSONObject()
                    .put("success", true)
                    .put("opacity", op)
                    .put("message", "ওভারলে স্বচ্ছতা (opacity) ${(op * 100).toInt()}% সেট হয়েছে।")
            }
            "reset_default", "reset" -> {
                prefs.resetOverlayToDefault()
                JSONObject()
                    .put("success", true)
                    .put("message", "ওভারলে ডিজাইন ডিফল্ট অবস্থায় রিসেট করা হয়েছে।")
            }
            else -> {
                val cfg = prefs.overlayConfig.value
                JSONObject()
                    .put("success", true)
                    .put("enabled", cfg.enabled)
                    .put("layout", cfg.layoutMode.key)
                    .put("presentation", cfg.presentationMode.key)
                    .put("opacity", cfg.opacity)
                    .put("targetedModules", JSONArray(cfg.targetedModules.map { it.id }))
                    .put("message", "Overlay: ${cfg.layoutMode.label}, মোড: ${cfg.presentationMode.label}, সক্রিয়: ${cfg.enabled}")
            }
        }
    }

    private fun handleGestureLock(ctx: Context, args: JSONObject): JSONObject {
        val action = args.optString("action", "status").trim().lowercase(Locale.ROOT)
        val lockMgr = GameGestureLockManager.getInstance(ctx)
        val prefs = GamingPreferencesStore.getInstance(ctx)

        return when (action) {
            "lock", "on", "enable" -> {
                val (ok, msg) = lockMgr.enableLock()
                JSONObject().put("success", ok).put("locked", ok).put("message", msg)
            }
            "unlock", "off", "disable" -> {
                val msg = lockMgr.disableLock()
                JSONObject().put("success", true).put("locked", false).put("message", msg)
            }
            else -> {
                val locked = prefs.gestureLockActive.value
                JSONObject()
                    .put("success", true)
                    .put("locked", locked)
                    .put("message", if (locked) "Game Gesture Lock এখন চালু আছে।" else "Game Gesture Lock বন্ধ আছে।")
            }
        }
    }

    private suspend fun handleCommandCenter(ctx: Context, args: JSONObject): JSONObject {
        val action = args.optString("action", "list").trim().lowercase(Locale.ROOT)
        val center = CommandExecutionCenter.getInstance(ctx)
        val prefs = GamingPreferencesStore.getInstance(ctx)

        return when (action) {
            "open" -> {
                ctx.startActivity(
                    Intent(ctx, GamingHubActivity::class.java)
                        .putExtra(GamingHubActivity.EXTRA_INITIAL_TAB, 3)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                JSONObject().put("success", true).put("message", "Command Execution Center খোলা হয়েছে।")
            }
            "run", "execute" -> {
                val id = args.optString("command_id", "").trim()
                val entry = GamingCommandCatalog.findById(id)
                    ?: return JSONObject().put("success", false).put("message", "Unknown command_id: '$id'")
                val gamePkg = args.optString("game_package", "").trim().takeIf { it.isNotBlank() }
                    ?: prefs.activeGamePackage.value
                val uid = if (!gamePkg.isNullOrBlank()) {
                    runCatching { ctx.packageManager.getApplicationInfo(gamePkg, 0).uid }.getOrDefault(-1)
                } else -1
                val confirmed = args.optBoolean("confirmed", false)
                val rep = center.executeCommand(entry, ResolveContext(gamePkg, uid, prefs.getTargetRefreshRateHz()), confirmed)
                JSONObject()
                    .put("success", rep.executed)
                    .put("commandId", rep.commandId)
                    .put("verified", rep.verified)
                    .put("requires_confirmation", rep.requiresConfirmation)
                    .put("output", rep.output)
                    .put("message", rep.message)
            }
            "rollback" -> {
                val id = args.optString("command_id", "").trim()
                val entry = GamingCommandCatalog.findById(id)
                    ?: return JSONObject().put("success", false).put("message", "Unknown command_id: '$id'")
                val gamePkg = prefs.activeGamePackage.value
                val rep = center.rollbackCommand(entry, ResolveContext(gamePkg))
                JSONObject().put("success", rep.executed).put("message", rep.message)
            }
            "rollback_all" -> {
                val res = center.rollbackAllCaptured(ResolveContext(prefs.activeGamePackage.value))
                val okCount = res.count { it.executed }
                JSONObject()
                    .put("success", true)
                    .put("restoredCount", okCount)
                    .put("message", "$okCount টি কমান্ড বেসলাইন আগের অবস্থায় ফিরিয়ে আনা হয়েছে।")
            }
            else -> {
                val listJson = JSONArray().apply {
                    GamingCommandCatalog.entries.forEach { e ->
                        val (compat, note) = center.checkCompatibility(e)
                        put(
                            JSONObject()
                                .put("id", e.id)
                                .put("section", e.section.name)
                                .put("title", e.title)
                                .put("risk", e.risk.name)
                                .put("compatible", compat)
                                .put("note", note)
                        )
                    }
                }
                JSONObject()
                    .put("success", true)
                    .put("commands", listJson)
                    .put("message", "মোট ${GamingCommandCatalog.entries.size}টি সিস্টেম অপ্টিমাইজেশন কমান্ড রয়েছে।")
            }
        }
    }

    private suspend fun handleSmartCooling(ctx: Context, args: JSONObject): JSONObject {
        val action = args.optString("action", "cool").trim().lowercase(Locale.ROOT)
        val prefs = GamingPreferencesStore.getInstance(ctx)

        return when (action) {
            "open_diagnostics", "open" -> {
                ctx.startActivity(
                    Intent(ctx, GamingHubActivity::class.java)
                        .putExtra(GamingHubActivity.EXTRA_INITIAL_TAB, 2)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                JSONObject().put("success", true).put("message", "Smart Cooling & Thermal Diagnostics ট্যাব খোলা হয়েছে।")
            }
            "set_cooler" -> {
                val attached = args.optBoolean("cooler_attached", true)
                prefs.setManualCoolerAttached(attached)
                val metrics = MetricsEngine.getInstance(ctx).sampleNow()
                JSONObject()
                    .put("success", true)
                    .put("coolerAttached", attached)
                    .put("coolerNote", metrics.coolerState.thermalNote)
                    .put("message", if (attached) "External physical cooler মোড চিহ্নিত হয়েছে (নোট: USB/Bluetooth কুলার সেন্সর সরাসরি থার্মাল HAL-এ নাও থাকতে পারে)।" else "External cooler মোড বন্ধ চিহ্নিত হয়েছে।")
            }
            "cool", "aggressive_cool" -> {
                val aggressive = action == "aggressive_cool"
                val rep = SmartCoolingEngine.runSmartCoolingPass(ctx, aggressive = aggressive)
                JSONObject()
                    .put("success", true)
                    .put("level", rep.level.name)
                    .put("cpuTempC", rep.cpuTempC)
                    .put("gpuTempC", rep.gpuTempC)
                    .put("batteryTempC", rep.batteryTempC)
                    .put("skinTempC", rep.skinTempC)
                    .put("throttling", rep.isThrottling)
                    .put("actions", JSONArray(rep.actionsTaken))
                    .put("message", rep.adviceBn)
            }
            else -> {
                val metrics = MetricsEngine.getInstance(ctx).sampleNow()
                val snap = ThermalMonitor.snapshot(ctx)
                val level = ThermalMonitor.levelOf(snap)
                val adv = SensorTemperatureAdvisory.fromTemperatures(metrics.thermalCpuC, metrics.thermalSkinC, snap.tempC)
                JSONObject()
                    .put("success", true)
                    .put("level", level.name)
                    .put("cpuTempC", metrics.thermalCpuC)
                    .put("gpuTempC", metrics.thermalGpuC)
                    .put("batteryTempC", snap.tempC)
                    .put("skinTempC", metrics.thermalSkinC)
                    .put("throttling", metrics.isThrottling)
                    .put("advisory", adv.bnLabel)
                    .put("message", SmartCoolingEngine.buildAdviceBn(metrics, snap, ThermalMonitor.heatApps(ctx, 2)))
            }
        }
    }

    internal fun parseModuleIds(args: JSONObject): Set<MetricModuleId> {
        val tokens = parseStringList(args, "modules", "module", "metrics")
        if (tokens.isEmpty()) return emptySet()
        val out = LinkedHashSet<MetricModuleId>()
        for (raw in tokens) {
            val k = raw.trim().lowercase(Locale.ROOT)
            if (k in setOf("all", "full", "full_system", "everything")) return emptySet()
            when {
                k == "fps" -> out += MetricModuleId.FPS
                k in setOf("frame_time", "frametime", "ft") -> out += MetricModuleId.FRAME_TIME
                k in setOf("cpu", "cpu_usage", "cpu%") -> {
                    out += MetricModuleId.CPU_USAGE
                    out += MetricModuleId.CPU_FREQ
                }
                k in setOf("cpu_freq", "mhz") -> out += MetricModuleId.CPU_FREQ
                k in setOf("gpu", "gpu_usage") -> out += MetricModuleId.GPU_USAGE
                k in setOf("ram", "ram_usage", "memory") -> out += MetricModuleId.RAM_USAGE
                k in setOf("temp", "temperature", "temperatures") -> {
                    out += MetricModuleId.TEMPERATURE
                    out += MetricModuleId.THERMAL_STATUS
                }
                k in setOf("thermal", "thermal_status") -> out += MetricModuleId.THERMAL_STATUS
                k in setOf("battery", "battery_level", "watts") -> out += MetricModuleId.BATTERY_LEVEL
                k in setOf("net", "network", "network_speed") -> out += MetricModuleId.NETWORK_SPEED
                k in setOf("ping", "latency") -> out += MetricModuleId.PING
                k in setOf("timer", "session_timer") -> out += MetricModuleId.SESSION_TIMER
                else -> MetricModuleId.entries.firstOrNull { it.id == k }?.let { out += it }
            }
        }
        return out
    }

    private fun parsePresentation(raw: String): OverlayPresentationMode? = when (raw.trim().lowercase(Locale.ROOT)) {
        "bubble", "ghost", "avatar", "panel" -> OverlayPresentationMode.BUBBLE
        "simple", "hud", "floating" -> OverlayPresentationMode.SIMPLE
        else -> null
    }

    private fun parseLayout(raw: String): OverlayLayoutMode? = when (raw.trim().lowercase(Locale.ROOT)) {
        "minimal", "pill" -> OverlayLayoutMode.MINIMAL
        "compact", "bar" -> OverlayLayoutMode.COMPACT
        "expanded", "full" -> OverlayLayoutMode.EXPANDED
        else -> null
    }

    private fun parseStringList(args: JSONObject, vararg keys: String): List<String> {
        for (k in keys) {
            val arr = args.optJSONArray(k)
            if (arr != null) {
                val out = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let { out += it }
                }
                if (out.isNotEmpty()) return out
            }
            val s = args.optString(k, "").trim()
            if (s.isNotEmpty()) {
                return s.split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }
            }
        }
        return emptyList()
    }

    private fun resolvePackagesOrNames(ctx: Context, queries: List<String>): List<String> {
        val pm = ctx.packageManager
        val installed = runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList())
        val resolved = LinkedHashSet<String>()
        for (q in queries) {
            if (q.contains('.') && !q.contains(' ')) {
                resolved += q
                continue
            }
            val qLower = q.lowercase(Locale.ROOT)
            val exact = installed.firstOrNull {
                runCatching { pm.getApplicationLabel(it).toString().equals(qLower, ignoreCase = true) }.getOrDefault(false)
            }
            val partial = exact ?: installed.firstOrNull {
                runCatching { pm.getApplicationLabel(it).toString().lowercase(Locale.ROOT).contains(qLower) }.getOrDefault(false)
            }
            if (partial != null) resolved += partial.packageName
        }
        return resolved.toList()
    }

    private fun telemetryJson(m: com.jarvis.assistant.gaming.data.MetricsState): JSONObject = JSONObject()
        .put("fps", m.fps)
        .put("fpsStatus", m.fpsStatus.name)
        .put("frameTimeMs", m.frameTimeMs)
        .put("cpuPct", m.cpuPercentage ?: -1)
        .put("cpuPeakMhz", m.cpuPeakMhz)
        .put("cpuStatus", m.cpuStatus.name)
        .put("gpuPct", m.gpu.usagePercent ?: -1)
        .put("gpuMhz", m.gpu.currentMhz)
        .put("gpuStatus", m.gpu.status.name)
        .put("ramUsedGb", m.ramUsedGb)
        .put("ramTotalGb", m.ramTotalGb)
        .put("cpuTempC", m.thermalCpuC)
        .put("gpuTempC", m.thermalGpuC)
        .put("batteryTempC", m.batteryTempC)
        .put("skinTempC", m.thermalSkinC)
        .put("thermalStatus", m.thermalStatusLabel)
        .put("throttling", m.isThrottling)
        .put("pingMs", m.pingMs)
        .put("rxKbps", m.networkRxKbps)
        .put("txKbps", m.networkTxKbps)

    private fun formatTelemetrySummaryBn(m: com.jarvis.assistant.gaming.data.MetricsState, hasPriv: Boolean): String = buildString {
        append("লাইভ টেলিমেট্রি: ")
        if (m.fps > 0) append("FPS ${m.fps}, FT ${m.frameTimeMs}ms | ")
        else if (!hasPriv) append("FPS: Shizuku/Root প্রয়োজন | ")
        append("CPU: ${m.cpuPercentage?.let { "$it%" } ?: m.cpuStatus.shortBadge} @ ${m.cpuPeakMhz}MHz | ")
        append("GPU: ${m.gpu.usagePercent?.let { "$it%" } ?: m.gpu.status.shortBadge} | ")
        append("RAM: ${String.format(Locale.US, "%.1f/%.1fGB", m.ramUsedGb, m.ramTotalGb)} | ")
        append("Temp: CPU ${String.format(Locale.US, "%.1f", m.thermalCpuC)}°C, Bat ${String.format(Locale.US, "%.1f", m.batteryTempC)}°C (${m.thermalStatusLabel})")
        if (m.pingMs > 0) append(" | Ping ${m.pingMs}ms")
    }

    private fun decl(
        name: String,
        desc: String,
        props: List<Triple<String, String, String>>,
        required: List<String> = emptyList()
    ): JSONObject {
        val p = JSONObject()
        props.forEach { (k, type, d) ->
            val obj = JSONObject().put("type", type).put("description", d)
            if (type.equals("ARRAY", ignoreCase = true)) {
                obj.put("items", JSONObject().put("type", "STRING"))
            }
            p.put(k, obj)
        }
        val params = JSONObject().put("type", "OBJECT").put("properties", p)
        if (required.isNotEmpty()) params.put("required", JSONArray(required))
        return JSONObject().put("name", name).put("description", desc).put("parameters", params)
    }

    fun declarations(): List<JSONObject> = listOf(
        decl(
            TOOL_MONITOR,
            "Starts, stops, or reads ARKITAK's FrameX live hardware performance monitor and floating HUD overlay (FPS, Frame Time, CPU clusters, GPU, RAM, Temps, Ping, Net). Supports targeted single-metric focus (e.g. ['fps']) or full system monitor.",
            listOf(
                Triple("action", "STRING", "start, stop, or status"),
                Triple("modules", "ARRAY", "Optional list like ['fps'] or ['cpu','gpu'] for focused monitoring; omit or pass ['all'] for full system monitor"),
                Triple("presentation", "STRING", "Optional: 'simple' (normal floating HUD) or 'bubble' (ghost avatar quick control panel)"),
                Triple("layout", "STRING", "Optional: 'minimal', 'compact', or 'expanded'")
            ),
            listOf("action")
        ),
        decl(
            TOOL_MODE,
            "Controls ARKITAK Gaming Mode, Balanced Mode, Smart Cooling, RAM Clean & Boost, Boost & Launch Game, or full Deactivate & Restore.",
            listOf(
                Triple("mode", "STRING", "gaming, balanced, cooling, boost_and_launch, boost_ram, off, or status"),
                Triple("game_name", "STRING", "Optional game app name or package name (e.g., 'BGMI', 'Free Fire', 'PUBG')"),
                Triple("presentation", "STRING", "Optional: 'simple' or 'bubble'")
            ),
            listOf("mode")
        ),
        decl(
            TOOL_FREEZE,
            "Safely freezes/suspends or unfreezes selected background apps via Device Owner/Shizuku/Root. ARKITAK itself is always un-overridably protected; Phone/Dialer stays safe unless allow_phone_freeze=true on explicit owner instruction.",
            listOf(
                Triple("action", "STRING", "freeze, unfreeze, unfreeze_all, or status"),
                Triple("packages_or_names", "ARRAY", "App names or package names to freeze/unfreeze"),
                Triple("allow_phone_freeze", "BOOLEAN", "Default false. Only set true if the owner explicitly instructs freezing the Phone/Dialer app")
            ),
            listOf("action")
        ),
        decl(
            TOOL_OVERLAY,
            "Opens the full-screen Floating Performance Overlay customizer UI or updates overlay layout (minimal/compact/expanded), presentation (simple/bubble), opacity, or reset to default.",
            listOf(
                Triple("action", "STRING", "open_customizer, set_layout, set_presentation, set_opacity, reset_default, or status"),
                Triple("layout", "STRING", "minimal, compact, or expanded"),
                Triple("presentation", "STRING", "simple or bubble"),
                Triple("opacity", "NUMBER", "Float between 0.4 and 1.0")
            ),
            listOf("action")
        ),
        decl(
            TOOL_GESTURE_LOCK,
            "Locks or unlocks system back/home edge gestures during gaming ('game locked kora dao' / 'unlock game'), leaving gameplay area free and preserving 2-second hold unlock.",
            listOf(
                Triple("action", "STRING", "lock, unlock, or status")
            ),
            listOf("action")
        ),
        decl(
            TOOL_COMMAND_CENTER,
            "Manages ARKITAK's allowlisted FrameX Command Execution Center (Safe/Medium/Experimental confirmation-gated system tweaks with baseline capture & rollback).",
            listOf(
                Triple("action", "STRING", "open, list, run, rollback, or rollback_all"),
                Triple("command_id", "STRING", "Allowlisted command ID from catalog"),
                Triple("game_package", "STRING", "Optional target game package"),
                Triple("confirmed", "BOOLEAN", "Must be true ONLY after explicit owner confirmation for experimental commands like thermal_override")
            ),
            listOf("action")
        ),
        decl(
            TOOL_SMART_COOLING,
            "Runs ARKITAK's FrameX-integrated Smart Phone Cooling pass or reads multi-sensor CPU/GPU/Skin/Battery thermal diagnostics (automatically reverts any thermal override and steps down Gaming Mode when hot).",
            listOf(
                Triple("action", "STRING", "cool, aggressive_cool, status, open_diagnostics, or set_cooler"),
                Triple("cooler_attached", "BOOLEAN", "Optional for set_cooler to mark physical external cooler attached")
            ),
            listOf("action")
        )
    )
}
