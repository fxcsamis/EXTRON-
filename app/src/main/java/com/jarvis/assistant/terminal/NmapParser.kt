package com.jarvis.assistant.terminal

/** Reads the host list out of `nmap -sn` output. */
object NmapParser {

    data class Device(val ip: String, val name: String?)

    private val WITH_NAME = Regex("""^Nmap scan report for (\S+) \((\d{1,3}(?:\.\d{1,3}){3})\)\s*$""")
    private val IP_ONLY = Regex("""^Nmap scan report for (\d{1,3}(?:\.\d{1,3}){3})\s*$""")

    fun parse(lines: List<String>): List<Device> {
        val result = ArrayList<Device>()
        for (raw in lines) {
            val line = raw.trim()
            val named = WITH_NAME.matchEntire(line)
            if (named != null) {
                result.add(Device(named.groupValues[2], named.groupValues[1]))
                continue
            }
            val bare = IP_ONLY.matchEntire(line)
            if (bare != null) result.add(Device(bare.groupValues[1], null))
        }
        return result
    }
}
