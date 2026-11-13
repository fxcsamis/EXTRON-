package com.jarvis.assistant.terminal

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** Guards the exact JSON shape TerminalAgent expects back from the planner model. */
class TerminalAgentJsonTest {

    @Test
    fun parsesRunAction() {
        val j = JSONObject("""{"action":"run","command":"pkg install -y nmap","note":"install nmap"}""")
        assertEquals("run", j.optString("action"))
        assertEquals("pkg install -y nmap", j.optString("command"))
    }

    @Test
    fun parsesDoneAndBlocked() {
        val done = JSONObject("""{"action":"done","note":"server is running on port 8000"}""")
        assertEquals("done", done.optString("action"))
        val blocked = JSONObject("""{"action":"blocked","note":"node is not installed and pkg install failed"}""")
        assertEquals("blocked", blocked.optString("action"))
    }

    @Test
    fun stripsMarkdownFenceBeforeParsing() {
        val raw = "```json\n{\"action\":\"run\",\"command\":\"ls\",\"note\":\"list files\"}\n```"
        val cleaned = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```")
        val j = JSONObject(cleaned.trim())
        assertEquals("run", j.optString("action"))
        assertEquals("ls", j.optString("command"))
    }
}
