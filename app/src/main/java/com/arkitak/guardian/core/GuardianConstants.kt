package com.arkitak.guardian.core

/**
 * Central constants for ARKITAK GUARDIAN (Digital Wellness & Strike Mode Subsystem).
 * Incorporates adapted AmniShield patterns (GPL-3.0) unified with Arkitak Assistant.
 */
object GuardianConstants {
    const val NOTIFICATION_CHANNEL_GUARDIAN = "arkitak_guardian_alerts"
    const val NOTIFICATION_CHANNEL_VPN = "arkitak_guardian_dns_vpn"
    const val NOTIFICATION_CHANNEL_FOCUS = "arkitak_guardian_focus"

    const val NOTIF_ID_STRIKE_80 = 6101
    const val NOTIF_ID_STRIKE_90 = 6102
    const val NOTIF_ID_STRIKE_100 = 6103
    const val NOTIF_ID_FOCUS_STATUS = 6104
    const val NOTIF_ID_DNS_VPN = 6105
    const val NOTIF_ID_ANTI_TAMPER = 6106

    const val DEFAULT_STRIKE_LIMIT_MINUTES = 300 // 5 hours default daily threshold
    const val DEFAULT_STRIKE_PER_APP_ADDICTION_MINUTES = 90 // 1.5h single-app daily addiction trigger
    const val DEFAULT_STRIKE_PER_APP_LAUNCH_ADDICTION = 35 // 35 launches/day + >=30m usage compulsive trigger
    const val DEFAULT_STRIKE_ADDICTION_LOCK_HOURS = 12 // 12h unbypassable lock for physical & mental health
    const val STRIKE_WARN_80_PERCENT = 80
    const val STRIKE_WARN_90_PERCENT = 90
    const val STRIKE_ENFORCE_100_PERCENT = 100

    const val FOCUS_PROFILE_POMODORO_25 = "POMODORO_25"
    const val FOCUS_PROFILE_DEEP_WORK_50 = "DEEP_WORK_50"
    const val FOCUS_PROFILE_DEEP_FOCUS_90 = "DEEP_FOCUS_90"
    const val FOCUS_PROFILE_CLASS = "CLASS"
    const val FOCUS_PROFILE_OFFICE = "OFFICE"
    const val FOCUS_PROFILE_STUDY = "STUDY"
    const val FOCUS_PROFILE_CUSTOM = "CUSTOM"

    const val RESPONSE_HOME_FEED_REDIRECT = 0
    const val RESPONSE_BACK = 1
    const val RESPONSE_PAUSE_MINDFUL = 2
    const val RESPONSE_HARD_BLOCK = 3

    const val ACTION_REFRESH_GUARDIAN = "com.arkitak.guardian.ACTION_REFRESH"
    const val ACTION_FOCUS_START = "com.arkitak.guardian.ACTION_FOCUS_START"
    const val ACTION_FOCUS_END = "com.arkitak.guardian.ACTION_FOCUS_END"
    const val ACTION_STRIKE_CHECK = "com.arkitak.guardian.ACTION_STRIKE_CHECK"
    const val EXTRA_DESTINATION = "guardian_destination"
    const val EXTRA_RULE_ID = "guardian_rule_id"
}
