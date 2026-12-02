/*
 * Adapted from AmniShield PreloadedPacks & KeywordPacks (https://github.com/alhaq-studio/amnishield-android)
 * Copyright (C) Alhaq Studio / AmniShield Contributors
 * Licensed under the GNU General Public License v3.0 (GPL-3.0).
 * Modifications for ARKITAK GUARDIAN integrated in com.arkitak.guardian.
 */
package com.arkitak.guardian.data

import android.content.Context

data class GuardianPreloadedPack(
    val id: String,
    val title: String,
    val description: String,
    val category: String,
    val items: List<String>,
    val assetPath: String? = null
)

object PreloadedPacks {

    val adultKeywords: Set<String> = setOf(
        "porn", "pornography", "nsfw", "xxx", "hentai", "onlyfans",
        "erotic", "nude", "nudity", "camgirl", "striptease", "stripper",
        "milf", "sexting", "topless", "masturbate", "masturbation",
        "incest", "blowjob", "escort", "prostitute", "bdsm",
        "xvideos", "pornhub", "xnxx", "xhamster"
    )

    val gamblingKeywords: Set<String> = setOf(
        "1xbet", "bet365", "melbet", "mostbet", "casino", "slot machine",
        "sportsbook", "online betting", "pokerstars", "roobet", "draftkings"
    )

    val websitePacks: List<GuardianPreloadedPack> = listOf(
        GuardianPreloadedPack(
            id = "web_adult",
            title = "Adult & Explicit Protection",
            description = "Curated explicit domains and bundled adult blocklists",
            category = "adult",
            items = listOf(
                "pornhub.com", "xvideos.com", "xnxx.com", "xhamster.com",
                "onlyfans.com", "chaturbate.com", "redtube.com", "youporn.com",
                "spankbang.com", "tube8.com", "beeg.com", "brazzers.com",
                "eporner.com", "livejasmin.com", "xvideos2.com", "youjizz.com",
                "bongacams.com", "hentaihaven.xxx", "hqporner.com"
            ),
            assetPath = "blocklists/adult_domains.gz"
        ),
        GuardianPreloadedPack(
            id = "web_gambling",
            title = "Gambling & Betting Sites",
            description = "Online casinos, sportsbooks, and crypto betting portals",
            category = "gambling",
            items = listOf(
                "stake.com", "bet365.com", "bwin.com", "pokerstars.com",
                "roobet.com", "draftkings.com", "fanduel.com", "888casino.com",
                "betfair.com", "1xbet.com", "22bet.com", "unibet.com",
                "betway.com", "williamhill.com", "paddypower.com", "melbet.com"
            ),
            assetPath = "blocklists/gambling_domains.gz"
        ),
        GuardianPreloadedPack(
            id = "web_social",
            title = "Popular Social Networks",
            description = "Major social media web portals",
            category = "social",
            items = listOf(
                "facebook.com", "instagram.com", "tiktok.com", "twitter.com",
                "x.com", "reddit.com", "snapchat.com", "pinterest.com",
                "threads.net", "tumblr.com", "linkedin.com", "badoo.com"
            )
        ),
        GuardianPreloadedPack(
            id = "web_streaming",
            title = "Video Binge & Streaming",
            description = "Video streaming and live-stream portals",
            category = "streaming",
            items = listOf(
                "netflix.com", "hulu.com", "twitch.tv", "disneyplus.com",
                "primevideo.com", "hbomax.com", "vimeo.com", "dailymotion.com",
                "youtube.com", "kick.com"
            )
        ),
        GuardianPreloadedPack(
            id = "web_gaming",
            title = "Online Gaming Portals",
            description = "Browser gaming hubs and storefronts",
            category = "gaming",
            items = listOf(
                "roblox.com", "steamcommunity.com", "steampowered.com", "epicgames.com",
                "poki.com", "crazygames.com", "miniclip.com", "armorgames.com"
            )
        )
    )

    val keywordPacks: List<GuardianPreloadedPack> = listOf(
        GuardianPreloadedPack(
            id = "kw_adult",
            title = "Adult & Explicit Search Filter",
            description = "Blocks explicit terms across search bars and browsers",
            category = "adult",
            items = adultKeywords.toList()
        ),
        GuardianPreloadedPack(
            id = "kw_gambling",
            title = "Gambling & Betting Filter",
            description = "Blocks casino and betting search queries",
            category = "gambling",
            items = gamblingKeywords.toList()
        )
    )

    @Volatile
    private var cachedBundledAdultDomains: Set<String>? = null

    fun loadBundledAdultDomains(context: Context): Set<String> {
        cachedBundledAdultDomains?.let { return it }
        val collected = LinkedHashSet<String>()
        websitePacks.firstOrNull { it.id == "web_adult" }?.items?.forEach {
            collected.add(it.lowercase())
        }
        listOf("blocklists/adult_domains.txt", "blocklists/haram_domains.txt").forEach { path ->
            runCatching {
                context.assets.open(path).bufferedReader().useLines { lines ->
                    lines.map { it.trim().lowercase() }
                        .filter { it.isNotBlank() && !it.startsWith("#") && it.contains(".") }
                        .forEach { collected.add(it) }
                }
            }
        }
        cachedBundledAdultDomains = collected
        return collected
    }
}
