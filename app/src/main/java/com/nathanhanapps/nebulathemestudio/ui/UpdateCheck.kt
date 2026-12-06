package com.nathanhanapps.nebulathemestudio.ui

import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray

/**
 * The app's only network access: when the user taps "Check for updates", ask GitHub for the repository's releases
 * and find the newest Nebula Theme Studio one. The repository also holds Theme Porter (`v1.x`, `app-release.apk`)
 * and nebulaColorize releases, so only releases carrying a `NebulaThemeStudio-*.apk` count. Blocking: call off the
 * main thread.
 */
object UpdateCheck {
    private const val API = "https://api.github.com/repos/nathanatgit/ThemePorter/releases?per_page=30"
    private const val ASSET_PREFIX = "NebulaThemeStudio-"

    sealed interface Result {
        /** [latest] is not newer than the installed version. */
        data class UpToDate(val latest: String) : Result
        data class Available(val version: String, val url: String) : Result
        data class Failed(val reason: String) : Result
    }

    fun check(installed: String): Result = try {
        val conn = (URL(API).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 10_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "NebulaThemeStudio")
        }
        try {
            if (conn.responseCode != 200) {
                Result.Failed("HTTP ${conn.responseCode}")
            } else {
                newest(JSONArray(conn.inputStream.bufferedReader().use { it.readText() }))
                    ?.let { (tag, url) ->
                        val version = tag.removePrefix("v")
                        if (compare(version, installed) > 0) Result.Available(version, url) else Result.UpToDate(version)
                    }
                    ?: Result.Failed("no release")
            }
        } finally {
            conn.disconnect()
        }
    } catch (e: Exception) {
        Result.Failed(e.javaClass.simpleName)
    }

    /** Tag and page of the highest-versioned published Studio release. */
    private fun newest(releases: JSONArray): Pair<String, String>? {
        var best: Pair<String, String>? = null
        for (i in 0 until releases.length()) {
            val r = releases.getJSONObject(i)
            if (r.optBoolean("draft") || r.optBoolean("prerelease")) continue
            val assets = r.optJSONArray("assets") ?: continue
            val studio = (0 until assets.length()).any { assets.getJSONObject(it).optString("name").startsWith(ASSET_PREFIX) }
            if (!studio) continue
            val tag = r.optString("tag_name")
            if (best == null || compare(tag.removePrefix("v"), best.first.removePrefix("v")) > 0) {
                best = tag to r.optString("html_url")
            }
        }
        return best
    }

    /** Numeric comparison of dotted versions ("1.10.0" > "1.9.2"); non-numeric parts count as 0. */
    fun compare(a: String, b: String): Int {
        val x = a.split('.', '-').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.', '-').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 }.compareTo(y.getOrElse(i) { 0 })
            if (d != 0) return d
        }
        return 0
    }
}
