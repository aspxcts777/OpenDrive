package com.opendrive.update

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed interface GitHubUpdateState {
    data object Idle : GitHubUpdateState
    data object Checking : GitHubUpdateState
    data class UpToDate(
        val currentVersion: String,
        val latestVersion: String,
        val releaseUrl: String
    ) : GitHubUpdateState

    data class UpdateAvailable(
        val currentVersion: String,
        val latestVersion: String,
        val releaseTitle: String,
        val releaseUrl: String,
        val apkDownloadUrl: String?,
        val releaseNotes: String
    ) : GitHubUpdateState

    data class Error(val message: String) : GitHubUpdateState
}

object GitHubUpdateChecker {
    private const val REPO_OWNER = "aspxcts777"
    private const val REPO_NAME = "opendrive"
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"
    private const val LATEST_TAG_API = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/tags?per_page=1"
    const val RELEASES_PAGE_URL = "https://github.com/$REPO_OWNER/$REPO_NAME/releases"

    suspend fun checkForUpdates(currentVersion: String): GitHubUpdateState = withContext(Dispatchers.IO) {
        runCatching {
            val releaseResp = httpGet(LATEST_RELEASE_API)
            if (releaseResp.code == 200) {
                parseLatestReleaseResponse(currentVersion, releaseResp.body)
            } else if (releaseResp.code == 404) {
                val tagResp = httpGet(LATEST_TAG_API)
                if (tagResp.code == 200) {
                    parseTagsResponse(currentVersion, tagResp.body)
                } else {
                    GitHubUpdateState.Error("GitHub returned HTTP ${tagResp.code}")
                }
            } else {
                GitHubUpdateState.Error("GitHub update check failed (HTTP ${releaseResp.code})")
            }
        }.getOrElse { err ->
            GitHubUpdateState.Error(err.message ?: "Unable to reach GitHub")
        }
    }

    @Suppress("UNCHECKED_CAST")
    internal fun parseLatestReleaseResponse(currentVersion: String, jsonBody: String): GitHubUpdateState {
        val obj = JsonParser(jsonBody).parse() as? Map<String, Any?>
            ?: return GitHubUpdateState.Error("Invalid GitHub release payload")
        val tagName = (obj["tag_name"] as? String).orEmpty()
            .ifBlank { (obj["name"] as? String).orEmpty() }
        val latestVersion = normalizeVersion(tagName)
        if (latestVersion.isBlank()) {
            return GitHubUpdateState.Error("Latest GitHub release had no version tag")
        }
        val releaseUrl = ((obj["html_url"] as? String) ?: RELEASES_PAGE_URL).ifBlank { RELEASES_PAGE_URL }
        val releaseTitle = ((obj["name"] as? String) ?: "OpenDrive $latestVersion").ifBlank { "OpenDrive $latestVersion" }
        val notes = (obj["body"] as? String).orEmpty().trim()

        var apkUrl: String? = null
        val assets = obj["assets"] as? List<Any?>
        if (assets != null) {
            for (item in assets) {
                val asset = item as? Map<String, Any?> ?: continue
                val name = (asset["name"] as? String).orEmpty()
                val dl = (asset["browser_download_url"] as? String).orEmpty()
                if (dl.isNotBlank() && name.endsWith(".apk", ignoreCase = true)) {
                    apkUrl = dl
                    if (name.contains("release", ignoreCase = true)) break
                }
            }
        }

        return if (isNewerVersion(latestVersion, currentVersion)) {
            GitHubUpdateState.UpdateAvailable(
                currentVersion = normalizeVersion(currentVersion),
                latestVersion = latestVersion,
                releaseTitle = releaseTitle,
                releaseUrl = releaseUrl,
                apkDownloadUrl = apkUrl,
                releaseNotes = notes
            )
        } else {
            GitHubUpdateState.UpToDate(
                currentVersion = normalizeVersion(currentVersion),
                latestVersion = latestVersion,
                releaseUrl = releaseUrl
            )
        }
    }

    @Suppress("UNCHECKED_CAST")
    internal fun parseTagsResponse(currentVersion: String, jsonBody: String): GitHubUpdateState {
        val arr = JsonParser(jsonBody).parse() as? List<Any?>
            ?: return GitHubUpdateState.Error("Invalid GitHub tags payload")
        if (arr.isEmpty()) {
            return GitHubUpdateState.UpToDate(
                currentVersion = normalizeVersion(currentVersion),
                latestVersion = normalizeVersion(currentVersion),
                releaseUrl = RELEASES_PAGE_URL
            )
        }
        val first = arr[0] as? Map<String, Any?>
        val tagName = (first?.get("name") as? String).orEmpty()
        val latest = normalizeVersion(tagName)
        if (latest.isBlank()) {
            return GitHubUpdateState.Error("No valid GitHub version tags found")
        }
        return if (isNewerVersion(latest, currentVersion)) {
            GitHubUpdateState.UpdateAvailable(
                currentVersion = normalizeVersion(currentVersion),
                latestVersion = latest,
                releaseTitle = "OpenDrive v$latest",
                releaseUrl = RELEASES_PAGE_URL,
                apkDownloadUrl = null,
                releaseNotes = ""
            )
        } else {
            GitHubUpdateState.UpToDate(
                currentVersion = normalizeVersion(currentVersion),
                latestVersion = latest,
                releaseUrl = RELEASES_PAGE_URL
            )
        }
    }

    fun normalizeVersion(raw: String): String =
        raw.trim().removePrefix("v").removePrefix("V").substringBefore("-").substringBefore("+")

    fun isNewerVersion(candidateRaw: String, currentRaw: String): Boolean {
        val a = parseVersionParts(candidateRaw)
        val b = parseVersionParts(currentRaw)
        val len = maxOf(a.size, b.size)
        for (i in 0 until len) {
            val av = a.getOrElse(i) { 0 }
            val bv = b.getOrElse(i) { 0 }
            if (av != bv) return av > bv
        }
        return false
    }

    private fun parseVersionParts(raw: String): List<Int> {
        val clean = normalizeVersion(raw)
        if (clean.isBlank()) return emptyList()
        return clean.split('.').map { part ->
            part.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }
    }

    private data class HttpResponse(val code: Int, val body: String)

    private fun httpGet(urlStr: String): HttpResponse {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 8_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "OpenDrive-Android")
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { BufferedReader(InputStreamReader(it)).readText() }.orEmpty()
            HttpResponse(code, text)
        } finally {
            conn.disconnect()
        }
    }

    /** Lightweight pure-Kotlin JSON parser so unit tests run cleanly without Android org.json stubs. */
    private class JsonParser(private val src: String) {
        private var pos = 0

        fun parse(): Any? {
            skipWhitespace()
            return if (pos < src.length) parseValue() else null
        }

        private fun parseValue(): Any? {
            skipWhitespace()
            if (pos >= src.length) error("Unexpected EOF")
            return when (src[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> { pos += 4; true }
                'f' -> { pos += 5; false }
                'n' -> { pos += 4; null }
                else -> parseNumber()
            }
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            val map = linkedMapOf<String, Any?>()
            skipWhitespace()
            if (pos < src.length && src[pos] == '}') {
                pos++
                return map
            }
            while (pos < src.length) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                if (pos < src.length && src[pos] == ':') pos++
                val value = parseValue()
                map[key] = value
                skipWhitespace()
                if (pos < src.length && src[pos] == ',') {
                    pos++
                } else {
                    if (pos < src.length && src[pos] == '}') pos++
                    break
                }
            }
            return map
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            val list = mutableListOf<Any?>()
            skipWhitespace()
            if (pos < src.length && src[pos] == ']') {
                pos++
                return list
            }
            while (pos < src.length) {
                list += parseValue()
                skipWhitespace()
                if (pos < src.length && src[pos] == ',') {
                    pos++
                } else {
                    if (pos < src.length && src[pos] == ']') pos++
                    break
                }
            }
            return list
        }

        private fun parseString(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < src.length) {
                val c = src[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> if (pos < src.length) {
                        val esc = src[pos++]
                        when (esc) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> if (pos + 4 <= src.length) {
                                sb.append(src.substring(pos, pos + 4).toInt(16).toChar())
                                pos += 4
                            }
                            else -> sb.append(esc)
                        }
                    }
                    else -> sb.append(c)
                }
            }
            return sb.toString()
        }

        private fun parseNumber(): Number {
            val start = pos
            while (pos < src.length && src[pos] in "0123456789.-+eE") pos++
            val token = src.substring(start, pos)
            return if (token.contains('.') || token.contains('e', true)) {
                token.toDoubleOrNull() ?: 0.0
            } else {
                token.toLongOrNull() ?: 0L
            }
        }

        private fun skipWhitespace() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }
    }
}
