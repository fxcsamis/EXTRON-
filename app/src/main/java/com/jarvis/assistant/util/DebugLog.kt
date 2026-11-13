package com.jarvis.assistant.util

/** Small in-memory event log used by the Test Mode screen to time prompts, tool calls and failures. */
object DebugLog {

    data class Event(
        val atMs: Long,
        val kind: String,
        val text: String,
        val ok: Boolean? = null
    )

    private val lock = Any()
    private val events = ArrayList<Event>()

    fun add(kind: String, text: String, ok: Boolean? = null) {
        synchronized(lock) {
            events.add(Event(System.currentTimeMillis(), kind, text.take(300), ok))
            if (events.size > 600) events.removeAt(0)
        }
    }

    fun since(startMs: Long): List<Event> = synchronized(lock) { events.filter { it.atMs >= startMs } }
}
