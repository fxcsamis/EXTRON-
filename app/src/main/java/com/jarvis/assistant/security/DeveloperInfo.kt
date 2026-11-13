package com.jarvis.assistant.security

/**
 * App identity and credits shown in the About dialog.
 * The credit line to the original project is required by its license (TAMCL v1.0) - keep it.
 */
object DeveloperInfo {
    const val APP_NAME = "ARKITAK"
    const val MADE_BY = "Shanto"
    const val CREDIT_LINE = "Based on the open-source JARVIS project by Tech GPTx (https://github.com/techgptx/Playlist) - License: TAMCL v1.0"

    fun aboutText(): String =
        "$APP_NAME\nMade by $MADE_BY\n\n$CREDIT_LINE"
}
