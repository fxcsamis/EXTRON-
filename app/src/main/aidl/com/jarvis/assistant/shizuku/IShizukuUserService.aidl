// Tiny AIDL interface for the Shizuku user service: it runs with shell (or root) rights in its own
// process, so a plain ProcessBuilder inside it can execute any command - no reflection needed.
package com.jarvis.assistant.shizuku;

interface IShizukuUserService {
    // Runs "sh -c <command>" and waits up to timeoutMs. Returns {exitCode, combined stdout+stderr}
    // packed as "<exitCode>\n<output>" so a single String crosses the AIDL boundary.
    String runCommand(String command, long timeoutMs);

    // Lets Shizuku destroy this helper process when the app no longer needs it.
    void destroy();
}
