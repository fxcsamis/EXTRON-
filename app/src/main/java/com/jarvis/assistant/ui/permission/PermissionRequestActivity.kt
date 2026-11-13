package com.jarvis.assistant.ui.permission

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/**
 * Invisible helper: the assistant (a background service) cannot show Android's Allow/Deny dialogs itself, so it opens
 * this transparent screen, which asks for the given runtime permissions and closes. The person always decides.
 */
class PermissionRequestActivity : ComponentActivity() {

    private val launcher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { finish() }
    private val adminLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { finish() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Android closes the device-admin screen at once if it is started with FLAG_ACTIVITY_NEW_TASK ("nothing happens"),
        // so it is started from here, from a real activity, for a result.
        if (intent.getBooleanExtra(EXTRA_DEVICE_ADMIN, false)) {
            try {
                adminLauncher.launch(
                    com.jarvis.assistant.admin.ArkitakDeviceAdminReceiver.requestIntent(
                        this, "Lets ARKITAK lock the screen when you ask it to. It cannot see or change your PIN, pattern or password."
                    )
                )
            } catch (_: Exception) {
                finish()
            }
            return
        }
        val perms = intent.getStringArrayExtra(EXTRA_PERMISSIONS)?.distinct().orEmpty()
        if (perms.isEmpty()) {
            finish()
            return
        }
        launcher.launch(perms.toTypedArray())
    }

    companion object {
        const val EXTRA_PERMISSIONS = "permissions"
        const val EXTRA_DEVICE_ADMIN = "device_admin"
    }
}
