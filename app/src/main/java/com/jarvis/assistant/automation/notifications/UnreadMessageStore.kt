package com.jarvis.assistant.automation.notifications

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class UnreadMessage(
    val pkg: String,
    val appName: String,
    val sender: String,
    val text: String,
    val whenMs: Long
)

/**
 * Holds the messages currently showing as active (unread/undismissed) notifications from the chat apps
 * ARKITAK is allowed to read. A message disappears from here the moment its notification is cleared --
 * which happens when the user opens that chat -- so this is naturally "what I haven't seen yet".
 *
 * In-memory only: cleared if the notification-listener service restarts. Needs the user to turn on
 * Notification access for ARKITAK once (Settings -> Apps -> Special access -> Notification access).
 */
object UnreadMessageStore {

    val APP_LABELS: Map<String, String> = mapOf(
        "com.whatsapp" to "WhatsApp",
        "com.whatsapp.w4b" to "WhatsApp Business",
        "com.facebook.orca" to "Messenger",
        "com.facebook.katana" to "Facebook",
        "com.facebook.lite" to "Facebook Lite",
        "com.facebook.mlite" to "Messenger Lite",
        "com.instagram.android" to "Instagram",
        "com.twitter.android" to "Twitter",
        "org.telegram.messenger" to "Telegram",
        "org.telegram.messenger.web" to "Telegram"
    )

    /** Spoken app names/aliases -> package name, for the voice tool's `app` argument. */
    val APP_ALIASES: Map<String, String> = mapOf(
        "whatsapp" to "com.whatsapp",
        "messenger" to "com.facebook.orca",
        "facebook" to "com.facebook.katana",
        "fb" to "com.facebook.katana",
        "instagram" to "com.instagram.android",
        "insta" to "com.instagram.android",
        "twitter" to "com.twitter.android",
        "x" to "com.twitter.android",
        "telegram" to "org.telegram.messenger"
    )

    private const val MAX_ENTRIES = 300
    private val lock = Any()

    // key = "<package>|<notification key>"
    private val byKey = LinkedHashMap<String, UnreadMessage>()

    fun put(pkg: String, appName: String, notifKey: String, sender: String, text: String, whenMs: Long) {
        val cleanSender = sender.trim()
        if (cleanSender.isEmpty() && text.isBlank()) return
        synchronized(lock) {
            byKey["$pkg|$notifKey"] = UnreadMessage(pkg, appName, cleanSender, text.trim(), whenMs)
            while (byKey.size > MAX_ENTRIES) {
                val oldest = byKey.entries.minByOrNull { it.value.whenMs }?.key ?: break
                byKey.remove(oldest)
            }
        }
    }

    fun remove(pkg: String, notifKey: String) {
        synchronized(lock) { byKey.remove("$pkg|$notifKey") }
    }

    /**
     * [appFilter]: a package name, or null/blank for every known app.
     * [contactFilter]: matched against the sender name -- a short first name like "Monjul" matches a
     * sender shown as "Monjul Ahmed Roni"; null/blank matches everyone.
     */
    fun query(appFilter: String?, contactFilter: String?): List<UnreadMessage> = synchronized(lock) {
        byKey.values
            .filter { m -> appFilter.isNullOrBlank() || m.pkg.equals(appFilter, ignoreCase = true) }
            .filter { m -> matchesName(m.sender, contactFilter) }
            .sortedBy { it.whenMs }
    }

    private fun matchesName(sender: String, query: String?): Boolean {
        if (query.isNullOrBlank()) return true
        val q = query.trim().lowercase(Locale.getDefault())
        val s = sender.lowercase(Locale.getDefault())
        if (s.contains(q)) return true
        return s.split(Regex("\\s+")).any { it.startsWith(q) }
    }

    fun formatTime(whenMs: Long): String =
        SimpleDateFormat("dd MMM, hh:mm a", Locale.US).format(Date(whenMs))
}
