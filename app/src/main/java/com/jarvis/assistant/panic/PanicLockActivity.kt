package com.jarvis.assistant.panic

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Lock-screen-capable Activity displayed when Panic Mode is ARMED.
 *
 * Uses [setShowWhenLocked] and [setTurnScreenOn] (API 27+, with legacy flags fallback on API 26)
 * so the owner PIN / Voice Disarm / Emergency Call screen appears even above Android's Keyguard.
 * Never intercepts Emergency Dialer or Phone UI.
 */
class PanicLockActivity : ComponentActivity() {

    private var screenView: PanicScreenView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!PanicController.isArmed()) {
            finish()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val view = PanicScreenView(this) {
            finishAndRemoveTaskSafely()
        }
        screenView = view
        setContentView(view.root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Intentionally suppressed while Panic Mode is ARMED.
            }
        })

        lifecycleScope.launch {
            PanicController.armedFlow.collectLatest { armed ->
                if (!armed) {
                    finishAndRemoveTaskSafely()
                }
            }
        }

        lifecycleScope.launch {
            PanicController.emergencyActiveFlow.collectLatest { emergency ->
                if (emergency) {
                    finishAndRemoveTaskSafely()
                }
            }
        }

        if (com.jarvis.assistant.admin.DeviceOwnerManager.suppressionMode(this) ==
            com.jarvis.assistant.admin.PanicSuppressionMode.LOCK_TASK &&
            !PanicController.isEmergencyWindowActive()
        ) {
            com.jarvis.assistant.admin.DeviceOwnerManager.enterLockTaskIfDeviceOwner(this)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!PanicController.isArmed()) {
            finishAndRemoveTaskSafely()
            return
        }
        if (com.jarvis.assistant.admin.DeviceOwnerManager.suppressionMode(this) ==
            com.jarvis.assistant.admin.PanicSuppressionMode.LOCK_TASK &&
            !PanicController.isEmergencyWindowActive()
        ) {
            com.jarvis.assistant.admin.DeviceOwnerManager.enterLockTaskIfDeviceOwner(this)
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (PanicController.isArmed() && !PanicController.isEmergencyWindowActive()) {
            launch(this)
        }
    }

    override fun onDestroy() {
        com.jarvis.assistant.admin.DeviceOwnerManager.exitLockTaskSafely(this)
        screenView?.release()
        screenView = null
        super.onDestroy()
    }

    private fun finishAndRemoveTaskSafely() {
        com.jarvis.assistant.admin.DeviceOwnerManager.exitLockTaskSafely(this)
        try {
            if (!isFinishing) finish()
        } catch (_: Throwable) {}
    }

    companion object {
        fun launch(ctx: Context) {
            if (!PanicController.isArmed() || PanicController.isEmergencyWindowActive()) return
            try {
                val i = Intent(ctx.applicationContext, PanicLockActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP
                    )
                }
                ctx.applicationContext.startActivity(i)
            } catch (_: Throwable) {}
        }
    }
}
