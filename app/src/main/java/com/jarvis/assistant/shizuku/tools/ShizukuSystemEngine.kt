package com.jarvis.assistant.shizuku.tools

import android.content.Context
import com.jarvis.assistant.shizuku.tools.ShizukuShellSupport.guardedExec
import com.jarvis.assistant.shizuku.tools.ShizukuShellSupport.q
import com.jarvis.assistant.shizuku.tools.ShizukuShellSupport.resolvePackage
import com.jarvis.assistant.shizuku.tools.ShizukuShellSupport.validPackageName
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Category 1: Advanced Android System Control (20 capabilities).
 * Supports Activity/Package/Window/Display/Power Managers, Device Idle/Doze, Battery Saver,
 * App Standby Buckets, App Hibernation, Background Execution, System Services, System Properties,
 * Framework Info, Binder Service Discovery, System API Discovery, Configuration, Device State,
 * Multi-user Environment, and Work Profile analysis.
 */
object ShizukuSystemEngine {

    private val STANDBY_BUCKETS = setOf("active", "working_set", "frequent", "rare", "restricted")

    fun handle(ctx: Context, args: JSONObject, env: ShellEnv = LiveShellEnv): JSONObject {
        val action = args.optString("action", "").lowercase(Locale.ROOT).trim()
        val target = args.optString("package", "").ifBlank { args.optString("target", "") }.trim()
        val op = args.optString("operation", "inspect").lowercase(Locale.ROOT).trim()
        val value = args.optString("value", "").trim()
        val confirmed = args.optBoolean("confirmed", false)

        return when (action) {
            "activity_manager" -> activityManager(ctx, op, target, value, confirmed, env)
            "package_manager" -> packageManager(ctx, op, target, value, confirmed, env)
            "window_manager" -> guardedExec(env, "dumpsys window displays; dumpsys window windows | grep -E 'Window #|mCurrentFocus|mFocusedApp' | head -n 40", "Window Manager Analysis")
            "display_manager" -> guardedExec(env, "dumpsys display | grep -E 'DisplayDeviceInfo|mBaseDisplayInfo|mState|DisplayMode|brightness' | head -n 55", "Display Manager Analysis")
            "power_manager" -> guardedExec(env, "dumpsys power | grep -E 'mWakefulness|mIsPowered|mBatteryLevel|mLowPower|mDeviceIdleMode|Wake Locks:|Suspend Blockers:' -A 6 | head -n 65", "Power Manager Analysis")
            "device_idle" -> deviceIdle(ctx, op, target, confirmed, env)
            "battery_saver" -> batterySaver(op, value, confirmed, env)
            "doze_analysis" -> guardedExec(env, "dumpsys deviceidle | grep -E 'mState=|mLightState=|mScreenOn=|mCharging=|Whitelist|mNextAlarm|mIdle' | head -n 65", "Doze Mode Analysis")
            "app_standby" -> appStandby(ctx, op, target, value, confirmed, env)
            "app_hibernation" -> appHibernation(ctx, op, target, value, confirmed, env)
            "background_execution" -> backgroundExecution(ctx, op, target, value, confirmed, env)
            "system_service_inspect" -> {
                val svc = args.optString("service", "").ifBlank { value }.ifBlank { target }
                if (svc.isEmpty()) guardedExec(env, "service list | head -n 90", "System Service List")
                else guardedExec(env, "dumpsys ${q(svc)} | head -n 120", "System Service '$svc'")
            }
            "system_properties" -> {
                val filter = value.ifBlank { target }
                val cmd = if (filter.isEmpty()) "getprop | head -n 120" else "getprop | grep -i ${q(filter)} | head -n 90"
                guardedExec(env, cmd, "System Properties Analysis")
            }
            "framework_info" -> frameworkInfo(env)
            "binder_services" -> binderServices(op, args.optString("service", "").ifBlank { value.ifBlank { target } }, env)
            "system_apis" -> {
                val filter = value.ifBlank { target }
                val cmd = if (filter.isEmpty()) "cmd -l || service list | head -n 80"
                else "cmd -l | grep -i ${q(filter)} || service list | grep -i ${q(filter)}"
                guardedExec(env, cmd, "System API / Shell Subcommand Discovery")
            }
            "system_configuration" -> guardedExec(
                env,
                "wm size; wm density; settings get system font_scale; settings get global animator_duration_scale; dumpsys configuration | head -n 35",
                "System Configuration Inspection"
            )
            "device_state" -> guardedExec(
                env,
                "cmd device_state print-states 2>&1; cmd device_state print-state 2>&1; dumpsys sensorservice | grep -iE 'hinge|fold|lid|posture' | head -n 15",
                "Device State Management"
            )
            "multi_user" -> guardedExec(env, "pm list users; dumpsys user | grep -E 'UserInfo|current user|mUser' | head -n 35", "Multi-User Environment Analysis")
            "work_profile" -> workProfile(env)
            else -> ShizukuShellSupport.fail(
                "Unknown system_control action '$action'. Valid: activity_manager, package_manager, window_manager, display_manager, " +
                    "power_manager, device_idle, battery_saver, doze_analysis, app_standby, app_hibernation, background_execution, " +
                    "system_service_inspect, system_properties, framework_info, binder_services, system_apis, system_configuration, " +
                    "device_state, multi_user, work_profile."
            )
        }
    }

    private fun activityManager(ctx: Context, op: String, target: String, value: String, confirmed: Boolean, env: ShellEnv): JSONObject {
        return when (op) {
            "top", "focused" -> guardedExec(env, "dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity|ResumedActivity' | head -n 10", "Top Activity")
            "tasks", "recents" -> guardedExec(env, "dumpsys activity recents | grep -E 'Recent #|baseIntent=|affinity=' | head -n 45", "Activity Tasks")
            "processes" -> guardedExec(env, "dumpsys activity processes | grep -E 'Proc #|oom:|lastActivity' | head -n 60", "Activity Processes")
            "force_stop" -> {
                val (pkg, err) = resolvePackage(ctx, target)
                if (pkg == null) return ShizukuShellSupport.fail(err ?: "Specify package to force-stop.")
                if (pkg == ctx.packageName) return ShizukuShellSupport.fail("Refusing to force-stop ARKITAK itself.")
                guardedExec(env, "am force-stop ${q(pkg)}", "Force-stop $pkg", mutating = true, confirmed = confirmed)
            }
            "kill_bg" -> {
                val (pkg, err) = resolvePackage(ctx, target)
                if (pkg == null) return ShizukuShellSupport.fail(err ?: "Specify package.")
                guardedExec(env, "am kill ${q(pkg)}", "Kill background $pkg", mutating = true, confirmed = confirmed)
            }
            "broadcast" -> {
                val intentAct = value.ifBlank { target }
                if (intentAct.isBlank()) return ShizukuShellSupport.fail("Specify broadcast action in 'value'.")
                guardedExec(env, "am broadcast -a ${q(intentAct)}", "Send broadcast $intentAct", mutating = true, confirmed = confirmed)
            }
            else -> guardedExec(env, "dumpsys activity activities | head -n 75", "Activity Manager Summary")
        }
    }

    private fun packageManager(ctx: Context, op: String, target: String, value: String, confirmed: Boolean, env: ShellEnv): JSONObject {
        return when (op) {
            "list" -> {
                val f = value.ifBlank { target }
                val cmd = if (f.isBlank()) "pm list packages -f | head -n 120" else "pm list packages -f | grep -i ${q(f)} | head -n 90"
                guardedExec(env, cmd, "Package List")
            }
            "features" -> guardedExec(env, "pm list features | head -n 100", "System Features")
            "libraries" -> guardedExec(env, "pm list libraries | head -n 80", "Shared Libraries")
            "enable" -> {
                val (pkg, err) = resolvePackage(ctx, target)
                if (pkg == null) return ShizukuShellSupport.fail(err ?: "Specify package.")
                guardedExec(env, "pm enable ${q(pkg)}", "Enable package $pkg", mutating = true, confirmed = confirmed)
            }
            "disable" -> {
                val (pkg, err) = resolvePackage(ctx, target)
                if (pkg == null) return ShizukuShellSupport.fail(err ?: "Specify package.")
                if (pkg == ctx.packageName) return ShizukuShellSupport.fail("Refusing to disable ARKITAK.")
                guardedExec(env, "pm disable-user --user 0 ${q(pkg)}", "Disable package $pkg", mutating = true, confirmed = confirmed)
            }
            "suspend" -> {
                val (pkg, err) = resolvePackage(ctx, target)
                if (pkg == null) return ShizukuShellSupport.fail(err ?: "Specify package.")
                if (pkg == ctx.packageName) return ShizukuShellSupport.fail("Refusing to suspend ARKITAK.")
                guardedExec(env, "pm suspend --user 0 ${q(pkg)}", "Suspend package $pkg", mutating = true, confirmed = confirmed)
            }
            "unsuspend" -> {
                val (pkg, err) = resolvePackage(ctx, target)
                if (pkg == null) return ShizukuShellSupport.fail(err ?: "Specify package.")
                guardedExec(env, "pm unsuspend --user 0 ${q(pkg)}", "Unsuspend package $pkg", mutating = true, confirmed = true)
            }
            "hide" -> {
                val (pkg, err) = resolvePackage(ctx, target)
                if (pkg == null) return ShizukuShellSupport.fail(err ?: "Specify package.")
                if (pkg == ctx.packageName) return ShizukuShellSupport.fail("Refusing to hide ARKITAK.")
                guardedExec(env, "pm hide --user 0 ${q(pkg)}", "Hide package $pkg", mutating = true, confirmed = confirmed)
            }
            "unhide" -> {
                val (pkg, err) = resolvePackage(ctx, target)
                if (pkg == null) return ShizukuShellSupport.fail(err ?: "Specify package.")
                guardedExec(env, "pm unhide --user 0 ${q(pkg)}", "Unhide package $pkg", mutating = true, confirmed = true)
            }
            "install_split" -> {
                val paths = value.split(',', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }
                if (paths.isEmpty()) return ShizukuShellSupport.fail("Provide comma-separated split APK paths in 'value'.")
                if (!confirmed) return ShizukuShellSupport.confirmationRequired("Install ${paths.size} split APKs onto device?")
                val res = com.jarvis.assistant.shizuku.SystemAccessService.getInstance().installSplitApks(paths)
                if (res.success) ShizukuShellSupport.ok(res.message).put("output", res.output)
                else ShizukuShellSupport.fail(res.message).put("output", res.output)
            }
            else -> {
                if (target.isNotBlank()) {
                    val (pkg, _) = resolvePackage(ctx, target)
                    val p = pkg ?: if (validPackageName(target)) target else ""
                    if (p.isNotEmpty()) return guardedExec(env, "dumpsys package ${q(p)} | head -n 90", "Package Details ($p)")
                }
                guardedExec(env, "pm list packages -3 | head -n 90", "Installed Third-Party Packages")
            }
        }
    }

    private fun deviceIdle(ctx: Context, op: String, target: String, confirmed: Boolean, env: ShellEnv): JSONObject {
        return when (op) {
            "whitelist_add" -> {
                val (pkg, err) = resolvePackage(ctx, target)
                if (pkg == null) return ShizukuShellSupport.fail(err ?: "Specify package.")
                guardedExec(env, "cmd deviceidle whitelist +${q(pkg)}", "Add $pkg to Doze whitelist", mutating = true, confirmed = confirmed)
            }
            "whitelist_remove" -> {
                val (pkg, err) = resolvePackage(ctx, target)
                if (pkg == null) return ShizukuShellSupport.fail(err ?: "Specify package.")
                guardedExec(env, "cmd deviceidle whitelist -${q(pkg)}", "Remove $pkg from Doze whitelist", mutating = true, confirmed = confirmed)
            }
            "force_idle" -> guardedExec(env, "cmd deviceidle force-idle", "Force Deep Doze", mutating = true, confirmed = confirmed)
            "unforce" -> guardedExec(env, "cmd deviceidle unforce", "Exit forced Doze", mutating = true, confirmed = confirmed)
            else -> guardedExec(env, "cmd deviceidle whitelist; dumpsys deviceidle | grep -E 'mState=|mLightState='", "Device Idle Status")
        }
    }

    private fun batterySaver(op: String, value: String, confirmed: Boolean, env: ShellEnv): JSONObject {
        return when (op) {
            "on", "enable" -> guardedExec(env, "cmd power set-mode 1 || settings put global low_power 1", "Enable Battery Saver", mutating = true, confirmed = confirmed)
            "off", "disable" -> guardedExec(env, "cmd power set-mode 0 || settings put global low_power 0", "Disable Battery Saver", mutating = true, confirmed = confirmed)
            "threshold" -> {
                val pct = value.toIntOrNull()?.coerceIn(0, 75) ?: return ShizukuShellSupport.fail("Provide threshold percentage 0..75 in 'value'.")
                guardedExec(env, "settings put global low_power_trigger_level $pct", "Set Battery Saver auto-trigger to $pct%", mutating = true, confirmed = confirmed)
            }
            else -> guardedExec(env, "settings get global low_power; settings get global low_power_trigger_level; dumpsys power | grep -iE 'LowPower|BatterySaver' | head -n 15", "Battery Saver Config")
        }
    }

    private fun appStandby(ctx: Context, op: String, target: String, value: String, confirmed: Boolean, env: ShellEnv): JSONObject {
        val (pkg, err) = resolvePackage(ctx, target)
        return when (op) {
            "set" -> {
                if (pkg == null) return ShizukuShellSupport.fail(err ?: "Specify package.")
                val b = value.lowercase(Locale.ROOT)
                if (b !in STANDBY_BUCKETS) return ShizukuShellSupport.fail("Invalid standby bucket '$b'. Valid: ${STANDBY_BUCKETS.joinToString()}.")
                guardedExec(env, "am set-standby-bucket ${q(pkg)} $b", "Set standby bucket $b for $pkg", mutating = true, confirmed = confirmed, minSdk = 28)
            }
            else -> {
                val cmd = if (pkg != null) "am get-standby-bucket ${q(pkg)}" else "dumpsys usagestats | grep -i 'standby' | head -n 50"
                guardedExec(env, cmd, "App Standby Buckets", minSdk = 28)
            }
        }
    }

    private fun appHibernation(ctx: Context, op: String, target: String, value: String, confirmed: Boolean, env: ShellEnv): JSONObject {
        val (pkg, err) = resolvePackage(ctx, target)
        return when (op) {
            "set" -> {
                if (pkg == null) return ShizukuShellSupport.fail(err ?: "Specify package.")
                val state = if (value.lowercase(Locale.ROOT) in setOf("true", "on", "1", "yes")) "true" else "false"
                guardedExec(env, "cmd app_hibernation set-state ${q(pkg)} $state", "Set hibernation=$state for $pkg", mutating = true, confirmed = confirmed, minSdk = 31)
            }
            else -> {
                val cmd = if (pkg != null) "cmd app_hibernation get-state ${q(pkg)}" else "dumpsys app_hibernation | head -n 60"
                guardedExec(env, cmd, "App Hibernation Status", minSdk = 31)
            }
        }
    }

    private fun backgroundExecution(ctx: Context, op: String, target: String, value: String, confirmed: Boolean, env: ShellEnv): JSONObject {
        val (pkg, err) = resolvePackage(ctx, target)
        if (pkg == null) return guardedExec(env, "dumpsys activity services | grep -E 'ServiceRecord|app=' | head -n 55; dumpsys jobscheduler | grep -E 'JOB #|Ready' | head -n 30", "Background Execution Summary")
        return when (op) {
            "restrict" -> guardedExec(env, "cmd appops set ${q(pkg)} RUN_ANY_IN_BACKGROUND ignore && cmd appops set ${q(pkg)} RUN_IN_BACKGROUND ignore", "Restrict background execution for $pkg", mutating = true, confirmed = confirmed)
            "allow" -> guardedExec(env, "cmd appops set ${q(pkg)} RUN_ANY_IN_BACKGROUND allow && cmd appops set ${q(pkg)} RUN_IN_BACKGROUND allow", "Allow background execution for $pkg", mutating = true, confirmed = confirmed)
            else -> guardedExec(env, "cmd appops get ${q(pkg)} RUN_IN_BACKGROUND; cmd appops get ${q(pkg)} RUN_ANY_IN_BACKGROUND; dumpsys activity services ${q(pkg)} | head -n 30", "Background Execution for $pkg")
        }
    }

    private fun frameworkInfo(env: ShellEnv): JSONObject {
        val r = guardedExec(
            env,
            "getprop ro.build.version.release; getprop ro.build.version.sdk; getprop ro.build.version.security_patch; getprop ro.build.fingerprint; getprop ro.product.cpu.abilist; getprop ro.treble.enabled; getprop ro.boot.vbmeta.device_state; uname -a",
            "Android Framework & OS Architecture"
        )
        return r
    }

    private fun binderServices(op: String, filter: String, env: ShellEnv): JSONObject {
        if (op == "ping" && filter.isNotBlank()) {
            val res = com.jarvis.assistant.shizuku.SystemAccessService.getInstance().checkSystemService(filter)
            return if (res.success) ShizukuShellSupport.ok(res.message).put("output", res.output)
            else ShizukuShellSupport.fail(res.message).put("output", res.output)
        }
        val cmd = if (filter.isEmpty()) "service list" else "service list | grep -i ${q(filter)}"
        val res = guardedExec(env, cmd, "Binder Service Discovery")
        if (res.optBoolean("success", false)) {
            val lines = res.optString("output").lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            res.put("service_count", lines.size)
            res.put("services", JSONArray(lines.take(80)))
        }
        return res
    }

    private fun workProfile(env: ShellEnv): JSONObject {
        val r = guardedExec(env, "pm list users; dumpsys device_policy | head -n 50", "Work Profile & Device Policy Analysis")
        if (r.optBoolean("success", false)) {
            val out = r.optString("output")
            val hasManaged = out.contains("MANAGED_PROFILE", true) || out.contains("Work profile", true)
            r.put("work_profile_detected", hasManaged)
        }
        return r
    }
}
