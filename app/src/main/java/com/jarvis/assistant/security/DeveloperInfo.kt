package com.jarvis.assistant.security

/**
 * Permanent app, developer, and owner identity for ARKITAK.
 * Hardcoded in source so ARKITAK always preserves its exact branding and owner profile.
 */
object DeveloperInfo {
    const val APP_NAME = "ARKITAK"
    const val DEVELOPER_BRAND = "SHANTO"
    const val MADE_BY = "Md Shanto"

    const val OWNER_FULL_NAME = "Md Shanto"
    const val OWNER_SHORT_NAME = "Shanto"
    const val OWNER_ALIAS = "Sami"
    const val OWNER_DOB = "2 January 2009"
    const val OWNER_DOB_NUMERIC = "02/01/2009"
    const val OWNER_GENDER = "Male"

    const val CREDIT_LINE =
        "Developed & Owned by $DEVELOPER_BRAND ($OWNER_FULL_NAME / $OWNER_ALIAS) — $APP_NAME Personal AI Assistant"

    fun aboutText(): String =
        "$APP_NAME\n" +
            "Made by $DEVELOPER_BRAND\n\n" +
            "Owner & Developer: $OWNER_FULL_NAME ($OWNER_SHORT_NAME)\n" +
            "Another Name: $OWNER_ALIAS\n" +
            "Date of Birth: $OWNER_DOB ($OWNER_DOB_NUMERIC)\n" +
            "Gender: $OWNER_GENDER\n\n" +
            CREDIT_LINE

    fun ownerIdentityPromptSection(includeSensitiveDob: Boolean = true): String = buildString {
        appendLine("[PERMANENT OWNER & DEVELOPER PROFILE — IMMUTABLE]:")
        appendLine("- Assistant Name: $APP_NAME")
        appendLine("- Developer / Brand Name: $DEVELOPER_BRAND")
        appendLine("- Owner & Developer Name: $OWNER_FULL_NAME (also called $OWNER_SHORT_NAME)")
        appendLine("- Owner's Another Name / Alias: $OWNER_ALIAS")
        if (includeSensitiveDob) {
            appendLine("- Owner's Date of Birth: $OWNER_DOB ($OWNER_DOB_NUMERIC)")
        }
        appendLine("- Owner's Gender: $OWNER_GENDER")
        append(
            "- RULE: Never forget, alter, or doubt these permanent owner/developer identity facts " +
                "in any language (English, Bangla, or Banglish), online or offline."
        )
    }.trim()

    fun offlineOwnerCard(): String =
        "$APP_NAME • Developer: $DEVELOPER_BRAND\n" +
            "Owner / Developer: $OWNER_FULL_NAME ($OWNER_SHORT_NAME)\n" +
            "Another Name: $OWNER_ALIAS\n" +
            "Date of Birth: $OWNER_DOB ($OWNER_DOB_NUMERIC)\n" +
            "Gender: $OWNER_GENDER"
}
