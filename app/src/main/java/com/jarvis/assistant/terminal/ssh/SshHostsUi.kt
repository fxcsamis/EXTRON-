package com.jarvis.assistant.terminal.ssh

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.text.InputType
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.jarvis.assistant.ui.popup.HudPopup

/**
 * Shared Settings & Terminal dialog UI for managing encrypted remote SSH host profiles.
 * Prefers SSH private key auth (including on-device 2048-bit RSA keypair generation & public-key copy)
 * with optional password auth fallback.
 */
object SshHostsUi {

    fun showManagerDialog(
        context: Context,
        onUpdated: () -> Unit = {}
    ) {
        val store = SshHostStore.getInstance(context)
        val hosts = store.listHosts()
        val items = if (hosts.isEmpty()) {
            arrayOf("+ Add SSH Host", "Close")
        } else {
            (hosts.map { it.shortLabel() } + listOf("+ Add SSH Host")).toTypedArray()
        }

        AlertDialog.Builder(context)
            .setTitle("Remote SSH Hosts (${hosts.size})")
            .setItems(items) { _, which ->
                if (hosts.isEmpty()) {
                    if (which == 0) showEditHostDialog(context, null, onUpdated)
                } else if (which == hosts.size) {
                    showEditHostDialog(context, null, onUpdated)
                } else {
                    showHostActionsDialog(context, hosts[which], onUpdated)
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showHostActionsDialog(
        context: Context,
        profile: SshHostProfile,
        onUpdated: () -> Unit
    ) {
        val actions = buildList {
            add("Edit host")
            if (profile.publicKeyOpenSsh.isNotBlank()) add("Copy public key (ssh-rsa)")
            if (profile.knownHostFingerprint.isNotBlank()) add("Clear pinned host fingerprint")
            add("Delete host")
        }.toTypedArray()

        val fpLine = profile.knownHostFingerprint.ifBlank { "Not yet pinned (TOFU=${profile.trustOnFirstUse})" }
        AlertDialog.Builder(context)
            .setTitle(profile.alias)
            .setItems(actions) { _, idx ->
                when (actions[idx]) {
                    "Edit host" -> showEditHostDialog(context, profile, onUpdated)
                    "Copy public key (ssh-rsa)" -> {
                        copyToClipboard(context, "ARKITAK SSH Public Key", profile.publicKeyOpenSsh)
                        HudPopup.toast(context, "Public key copied for ~/.ssh/authorized_keys")
                    }
                    "Clear pinned host fingerprint" -> {
                        SshHostStore.getInstance(context).saveHost(profile.copy(knownHostFingerprint = ""))
                        onUpdated()
                        HudPopup.toast(context, "Cleared pinned fingerprint ($fpLine)")
                    }
                    "Delete host" -> {
                        SshHostStore.getInstance(context).deleteHost(profile.alias)
                        onUpdated()
                        HudPopup.toast(context, "Removed SSH host '${profile.alias}'")
                    }
                }
            }
            .setNegativeButton("Back") { _, _ -> showManagerDialog(context, onUpdated) }
            .show()
    }

    fun showEditHostDialog(
        context: Context,
        existing: SshHostProfile?,
        onUpdated: () -> Unit = {}
    ) {
        val dp = { v: Int -> (v * context.resources.displayMetrics.density).toInt() }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(6))
        }

        fun field(hint: String, initial: String = "", inputType: Int = InputType.TYPE_CLASS_TEXT): EditText =
            EditText(context).apply {
                this.hint = hint
                setText(initial)
                this.inputType = inputType
                root.addView(this)
            }

        val etAlias = field("Alias (e.g. homelab)", existing?.alias.orEmpty())
        val etHost = field("Hostname or IP (e.g. 192.168.1.50)", existing?.hostname.orEmpty())
        val etPort = field("Port (default 22)", (existing?.port ?: 22).toString(), InputType.TYPE_CLASS_NUMBER)
        val etUser = field("Username (e.g. ubuntu)", existing?.username.orEmpty())

        val authGroup = RadioGroup(context).apply {
            orientation = RadioGroup.HORIZONTAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val rbKey = RadioButton(context).apply { text = "SSH Key (Recommended)"; id = View.generateViewId() }
        val rbPass = RadioButton(context).apply { text = "Password"; id = View.generateViewId() }
        authGroup.addView(rbKey)
        authGroup.addView(rbPass)
        root.addView(authGroup)

        val etPrivateKey = EditText(context).apply {
            hint = "PEM / OpenSSH Private Key (-----BEGIN ...-----)"
            setText(existing?.privateKeyPem.orEmpty())
            minLines = 3
            maxLines = 6
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        val etPassphrase = EditText(context).apply {
            hint = "Key passphrase (optional)"
            setText(existing?.passphrase.orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val etPublicKeyPreview = TextView(context).apply {
            textSize = 11f
            setTextColor(Color.GRAY)
            text = existing?.publicKeyOpenSsh?.takeIf { it.isNotBlank() }
                ?.let { "Public key: ${it.take(58)}..." }
                ?: "Tap 'Generate Keypair' to create a 2048-bit RSA key & copy its public key."
        }
        var generatedPublicKey = existing?.publicKeyOpenSsh.orEmpty()

        val btnGenerateKey = TextView(context).apply {
            text = "Generate 2048-bit RSA Keypair & Copy Public Key"
            setTextColor(0xFF1E88E5.toInt())
            textSize = 13f
            setPadding(0, dp(8), 0, dp(8))
            setOnClickListener {
                val kp = SshKeyGenerator.generateRsaKeyPair("arkitak-${etAlias.text.toString().trim().ifEmpty { "android" }}")
                etPrivateKey.setText(kp.privateKeyPem)
                generatedPublicKey = kp.publicKeyOpenSsh
                etPublicKeyPreview.text = "Generated key (${kp.sha256Fingerprint}) — public key copied!"
                copyToClipboard(context, "ARKITAK SSH Public Key", kp.publicKeyOpenSsh)
                HudPopup.toast(context, "Generated RSA keypair & copied public key", long = true)
            }
        }

        val keyContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(btnGenerateKey)
            addView(etPublicKeyPreview)
            addView(etPrivateKey)
            addView(etPassphrase)
        }
        root.addView(keyContainer)

        val etPassword = EditText(context).apply {
            hint = "SSH Password"
            setText(existing?.password.orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        root.addView(etPassword)

        val etFingerprint = field(
            "Known Host SHA256 Fingerprint (optional; TOFU pins automatically)",
            existing?.knownHostFingerprint.orEmpty()
        )
        val cbTofu = CheckBox(context).apply {
            text = "Trust and pin host fingerprint on first connect (TOFU)"
            isChecked = existing?.trustOnFirstUse ?: true
            root.addView(this)
        }

        fun syncAuthVisibility(isKey: Boolean) {
            keyContainer.visibility = if (isKey) View.VISIBLE else View.GONE
            etPassword.visibility = if (isKey) View.GONE else View.VISIBLE
        }

        val startWithKey = (existing?.authType ?: SshAuthType.KEY) == SshAuthType.KEY
        authGroup.check(if (startWithKey) rbKey.id else rbPass.id)
        syncAuthVisibility(startWithKey)
        authGroup.setOnCheckedChangeListener { _, checkedId ->
            syncAuthVisibility(checkedId == rbKey.id)
        }

        val scroll = ScrollView(context).apply { addView(root) }
        AlertDialog.Builder(context)
            .setTitle(if (existing == null) "Add Remote SSH Host" else "Edit ${existing.alias}")
            .setView(scroll)
            .setPositiveButton("Save") { _, _ ->
                val isKey = authGroup.checkedRadioButtonId == rbKey.id
                val profile = SshHostProfile(
                    alias = etAlias.text.toString().trim(),
                    hostname = etHost.text.toString().trim(),
                    port = etPort.text.toString().trim().toIntOrNull() ?: 22,
                    username = etUser.text.toString().trim(),
                    authType = if (isKey) SshAuthType.KEY else SshAuthType.PASSWORD,
                    privateKeyPem = etPrivateKey.text.toString(),
                    passphrase = etPassphrase.text.toString(),
                    password = etPassword.text.toString(),
                    publicKeyOpenSsh = generatedPublicKey,
                    knownHostFingerprint = etFingerprint.text.toString().trim(),
                    trustOnFirstUse = cbTofu.isChecked
                )
                when (val res = SshHostStore.getInstance(context).saveHost(profile)) {
                    is SshCommandSanitizer.ValidationResult.Ok -> {
                        onUpdated()
                        HudPopup.toast(context, "Saved encrypted SSH host '${profile.alias}'")
                    }
                    is SshCommandSanitizer.ValidationResult.Error -> {
                        HudPopup.toast(context, "SSH host invalid: ${res.reason}", long = true)
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun copyToClipboard(context: Context, label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }
}
