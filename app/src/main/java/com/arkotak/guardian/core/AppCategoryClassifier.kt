/*
 * Adapted from AmniShield PackageWand (https://github.com/alhaq-studio/amnishield-android)
 * Copyright (C) Alhaq Studio / AmniShield Contributors
 * Licensed under the GNU General Public License v3.0 (GPL-3.0).
 * Modifications for ARKOTAK GUARDIAN integrated in com.arkotak.guardian.
 */
package com.arkotak.guardian.core

import com.arkotak.guardian.data.GuardianAppCategory
import java.util.Locale

object AppCategoryClassifier {

    private val ESSENTIAL_PACKAGES = setOf(
        "com.android.dialer",
        "com.google.android.dialer",
        "com.samsung.android.dialer",
        "com.android.phone",
        "com.android.server.telecom",
        "com.android.emergency",
        "com.google.android.apps.safetyhub",
        "com.android.settings",
        "com.android.deskclock",
        "com.google.android.deskclock",
        "com.sec.android.app.clockpackage",
        "com.android.camera",
        "com.android.camera2",
        "com.google.android.GoogleCamera",
        "com.google.android.apps.maps",
        "com.android.contacts",
        "com.google.android.contacts",
        "com.android.mms",
        "com.google.android.apps.messaging",
        "com.samsung.android.messaging"
    )

    private val COMMUNICATION_PACKAGES = setOf(
        "com.whatsapp",
        "com.whatsapp.w4b",
        "org.telegram.messenger",
        "org.thunderdog.challegram",
        "org.thoughtcrime.securesms",
        "com.discord",
        "com.slack",
        "com.microsoft.teams",
        "us.zoom.videomeetings",
        "com.google.android.apps.tachyon",
        "com.facebook.orca",
        "com.facebook.mlite",
        "jp.naver.line.android",
        "com.viber.voip"
    )

    private val PRODUCTIVITY_PACKAGES = setOf(
        "com.google.android.apps.docs",
        "com.google.android.apps.docs.editors.docs",
        "com.google.android.apps.docs.editors.sheets",
        "notion.id",
        "com.ichi2.anki",
        "com.duolingo",
        "org.coursera.android",
        "org.khanacademy.android",
        "com.google.android.apps.classroom",
        "com.openai.chatgpt",
        "com.anthropic.claude",
        "md.obsidian",
        "com.termux",
        "com.todoist",
        "com.ticktick.task",
        "com.google.android.calendar",
        "com.microsoft.office.word",
        "com.adobe.reader"
    )

    private val SOCIAL_PACKAGES = setOf(
        "com.instagram.android",
        "com.instagram.lite",
        "com.myinsta.android",
        "com.facebook.katana",
        "com.facebook.lite",
        "com.twitter.android",
        "com.reddit.frontpage",
        "com.snapchat.android",
        "com.pinterest",
        "com.instagram.barcelona", // Threads
        "com.tumblr",
        "com.linkedin.android"
    )

    private val ENTERTAINMENT_PACKAGES = setOf(
        "com.zhiliaoapp.musically",
        "com.zhiliaoapp.musically.go",
        "com.ss.android.ugc.trill",
        "com.ss.android.ugc.aweme",
        "com.google.android.youtube",
        "app.revanced.android.youtube",
        "com.netflix.mediaclient",
        "tv.twitch.android.app",
        "com.amazon.avod.thirdpartyclient",
        "com.disney.disneyplus",
        "com.spotify.music",
        "com.google.android.apps.youtube.music",
        "video.like"
    )

    private val GAMING_PACKAGES = setOf(
        "com.tencent.ig",
        "com.pubg.imobile",
        "com.pubg.krmobile",
        "com.dts.freefireth",
        "com.dts.freefiremax",
        "com.mobile.legends",
        "com.roblox.client",
        "com.mojang.minecraftpe",
        "com.activision.callofduty.shooter",
        "com.supercell.clashofclans",
        "com.supercell.brawlstars",
        "com.miHoYo.GenshinImpact",
        "com.kiloo.subwaysurf",
        "com.innersloth.spacemafia"
    )

    fun classify(packageName: String, appLabel: String = ""): GuardianAppCategory {
        val pkg = packageName.trim()
        val lower = pkg.lowercase(Locale.ROOT)
        val label = appLabel.lowercase(Locale.ROOT)
        return when {
            pkg in ESSENTIAL_PACKAGES ||
                lower.contains("dialer") ||
                lower.contains("emergency") ||
                lower.contains("telecom") ||
                lower.contains("deskclock") ||
                lower.contains("calculator") ||
                lower.contains("settings") -> GuardianAppCategory.ESSENTIAL

            pkg in COMMUNICATION_PACKAGES ||
                lower.contains("whatsapp") ||
                lower.contains("telegram") ||
                lower.contains("signal") ||
                lower.contains("messenger") -> GuardianAppCategory.COMMUNICATION

            pkg in PRODUCTIVITY_PACKAGES ||
                lower.contains("docs") ||
                lower.contains("notion") ||
                lower.contains("anki") ||
                lower.contains("classroom") ||
                lower.contains("calendar") ||
                lower.contains("termux") ||
                label.contains("study") ||
                label.contains("notes") -> GuardianAppCategory.PRODUCTIVITY

            pkg in GAMING_PACKAGES ||
                lower.contains("pubg") ||
                lower.contains("freefire") ||
                lower.contains("roblox") ||
                lower.contains("minecraft") ||
                lower.contains("supercell") ||
                lower.contains("game") ||
                label.contains("gaming") -> GuardianAppCategory.GAMING

            pkg in ENTERTAINMENT_PACKAGES ||
                lower.contains("tiktok") ||
                lower.contains("musically") ||
                lower.contains("youtube") ||
                lower.contains("netflix") ||
                lower.contains("twitch") -> GuardianAppCategory.ENTERTAINMENT

            pkg in SOCIAL_PACKAGES ||
                lower.contains("instagram") ||
                lower.contains("facebook") ||
                lower.contains("snapchat") ||
                lower.contains("reddit") ||
                lower.contains("twitter") -> GuardianAppCategory.SOCIAL_MEDIA

            else -> GuardianAppCategory.PRODUCTIVITY
        }
    }

    fun knownAliases(): List<Pair<List<String>, List<Pair<String, String>>>> = listOf(
        listOf("youtube music", "yt music") to listOf("com.google.android.apps.youtube.music" to "YouTube Music"),
        listOf("youtube", "ইউটিউব", "yt") to listOf("com.google.android.youtube" to "YouTube", "app.revanced.android.youtube" to "YouTube ReVanced"),
        listOf("tiktok", "tik tok", "টিকটক", "টেকটক", "টিক টক") to listOf("com.zhiliaoapp.musically" to "TikTok", "com.ss.android.ugc.trill" to "TikTok", "com.zhiliaoapp.musically.go" to "TikTok Lite"),
        listOf("instagram", "insta", "ig", "ইনস্টাগ্রাম") to listOf("com.instagram.android" to "Instagram", "com.instagram.lite" to "Instagram Lite"),
        listOf("facebook", "fb", "ফেসবুক") to listOf("com.facebook.katana" to "Facebook", "com.facebook.lite" to "Facebook Lite"),
        listOf("messenger", "মেসেঞ্জার") to listOf("com.facebook.orca" to "Messenger", "com.facebook.mlite" to "Messenger Lite"),
        listOf("whatsapp", "হোয়াটসঅ্যাপ", "ওয়াটসঅ্যাপ") to listOf("com.whatsapp" to "WhatsApp", "com.whatsapp.w4b" to "WhatsApp Business"),
        listOf("telegram", "টেলিগ্রাম") to listOf("org.telegram.messenger" to "Telegram", "org.thunderdog.challegram" to "Telegram X"),
        listOf("snapchat", "স্ন্যাপচ্যাট") to listOf("com.snapchat.android" to "Snapchat"),
        listOf("twitter", "টুইটার", "x") to listOf("com.twitter.android" to "X (Twitter)"),
        listOf("reddit", "রেডিট") to listOf("com.reddit.frontpage" to "Reddit"),
        listOf("free fire", "freefire", "ফ্রি ফায়ার") to listOf("com.dts.freefireth" to "Free Fire", "com.dts.freefiremax" to "Free Fire MAX"),
        listOf("pubg", "bgmi", "পাবজি") to listOf("com.tencent.ig" to "PUBG Mobile", "com.pubg.imobile" to "BGMI"),
        listOf("chrome", "ক্রোম") to listOf("com.android.chrome" to "Chrome")
    )
}
