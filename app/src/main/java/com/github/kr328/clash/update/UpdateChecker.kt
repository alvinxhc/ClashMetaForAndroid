package com.github.kr328.clash.update

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

data class UpdateInfo(
    val version: String,
    val assetName: String,
    val downloadUrl: String,
    val size: Long,
    val body: String,
    val publishedAt: Long,
)

object UpdateChecker {
    private const val RELEASES_API_URL =
        "https://api.github.com/repos/alvinxhc/ClashMetaForAndroid/releases?per_page=30"
    private const val USER_AGENT = "CMFA-SSID-Updater"

    fun currentVersion(context: Context): String {
        return try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0"
        } catch (e: Exception) {
            "0"
        }
    }

    fun isNewer(remote: String, current: String): Boolean {
        val r = parseVersion(remote) ?: return false
        val c = parseVersion(current) ?: return false
        return compareVersions(r, c) > 0
    }

    fun shouldUpdate(
        remoteVersion: String,
        currentVersion: String,
        remotePublishedAt: Long,
        installedAt: Long
    ): Boolean {
        val r = parseVersion(remoteVersion) ?: return false
        val c = parseVersion(currentVersion) ?: return false
        val cmp = compareVersions(r, c)
        if (cmp != 0) return cmp > 0
        // Same version: allow fork rebuilds published after this app was installed.
        return remotePublishedAt > 0 && installedAt > 0 && remotePublishedAt > installedAt + 60_000L
    }

    private fun compareVersions(a: List<Int>, b: List<Int>): Int {
        val max = maxOf(a.size, b.size)
        for (i in 0 until max) {
            val av = a.getOrElse(i) { 0 }
            val bv = b.getOrElse(i) { 0 }
            if (av != bv) return av.compareTo(bv)
        }
        return 0
    }

    private fun parseVersion(value: String): List<Int>? {
        val found = Regex("\\d+(?:\\.\\d+)*").find(value) ?: return null
        return found.value.split('.').mapNotNull { it.toIntOrNull() }
    }

    private fun parseTime(value: String): Long {
        if (value.isBlank()) return 0L
        return runCatching {
            val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            format.timeZone = TimeZone.getTimeZone("UTC")
            format.parse(value)?.time ?: 0L
        }.getOrDefault(0L)
    }

    private fun preferredAbis(): List<String> {
        val result = mutableListOf<String>()
        val supported = Build.SUPPORTED_ABIS?.toList().orEmpty()
        for (abi in supported) {
            if (abi == "arm64-v8a" || abi == "armeabi-v7a" || abi == "x86_64" || abi == "x86") {
                result.add(abi)
            }
        }
        result.add("universal")
        return result
    }

    fun fetchLatest(@Suppress("UNUSED_PARAMETER") context: Context): UpdateInfo {
        val conn = openConnection(
            RELEASES_API_URL,
            mapOf(
                "Accept" to "application/vnd.github+json",
                "User-Agent" to USER_AGENT
            )
        )
        try {
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val releases = JSONArray(text)
            var lastError: String? = null

            for (r in 0 until releases.length()) {
                val release = releases.optJSONObject(r) ?: continue
                val tag = release.optString("tag_name")
                if (!tag.startsWith("auto-build")) continue

                val assets = release.optJSONArray("assets") ?: continue
                var selected: JSONObject? = null
                for (abi in preferredAbis()) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.optJSONObject(i) ?: continue
                        val name = asset.optString("name")
                        if (name.endsWith("-ssid-$abi.apk")) {
                            selected = asset
                            break
                        }
                    }
                    if (selected != null) break
                }
                if (selected == null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.optJSONObject(i) ?: continue
                        val name = asset.optString("name")
                        if (name.contains("-ssid-") && name.endsWith(".apk")) {
                            selected = asset
                            break
                        }
                    }
                }
                if (selected == null) {
                    lastError = "No APK asset in release $tag"
                    continue
                }

                val name = selected.optString("name")
                val body = release.optString("body", "")
                val version = Regex("^cmfa-(\\d+(?:\\.\\d+)*)-ssid-")
                    .find(name)?.groupValues?.get(1)
                    ?: Regex("版本[：:]\\s*v?([0-9.]+)")
                        .find(body)?.groupValues?.get(1)
                if (version == null) {
                    lastError = "Cannot determine version from $name"
                    continue
                }

                val url = selected.optString("browser_download_url")
                if (url.isBlank()) {
                    lastError = "Missing download url"
                    continue
                }

                return UpdateInfo(
                    version = version,
                    assetName = name,
                    downloadUrl = url,
                    size = selected.optLong("size", -1L),
                    body = body,
                    publishedAt = parseTime(release.optString("created_at"))
                )
            }
            throw IOException(lastError ?: "No matching SSID release found")
        } finally {
            conn.disconnect()
        }
    }

    private fun openConnection(url: String, headers: Map<String, String>): HttpURLConnection {
        var currentUrl = url
        var redirects = 0
        while (redirects < 5) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 30000
                instanceFollowRedirects = false
                headers.forEach { (key, value) -> setRequestProperty(key, value) }
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) throw IOException("Redirect without location")
                currentUrl = URL(URL(currentUrl), location).toString()
                redirects++
                continue
            }
            if (code !in 200..299) {
                val err = runCatching {
                    conn.errorStream?.bufferedReader()?.use { it.readText() }
                }.getOrNull()
                conn.disconnect()
                throw IOException("HTTP $code" + (err?.take(200)?.let { ": $it" } ?: ""))
            }
            return conn
        }
        throw IOException("Too many redirects")
    }

    fun download(
        context: Context,
        info: UpdateInfo,
        onProgress: (percent: Int, downloaded: Long, total: Long) -> Unit
    ): File {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val target = File(dir, info.assetName)
        if (target.exists() && info.size > 0 && target.length() == info.size) {
            return target
        }

        val tmp = File(dir, info.assetName + ".part")
        if (tmp.exists()) tmp.delete()

        val conn = openConnection(
            info.downloadUrl,
            mapOf(
                "User-Agent" to USER_AGENT,
                "Accept" to "application/octet-stream"
            )
        )
        try {
            val total = if (info.size > 0) info.size else conn.contentLengthLong
            conn.inputStream.use { input ->
                tmp.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var downloaded = 0L
                    var lastPercent = -1
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        val percent = if (total > 0) ((downloaded * 100) / total).toInt() else -1
                        if (percent != lastPercent) {
                            lastPercent = percent
                            onProgress(percent, downloaded, total)
                        }
                    }
                }
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            return target
        } finally {
            conn.disconnect()
            if (tmp.exists() && !target.exists()) {
                tmp.delete()
            }
        }
    }
}
