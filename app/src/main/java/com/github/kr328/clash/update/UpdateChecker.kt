package com.github.kr328.clash.update

import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

data class UpdateInfo(
    val version: String,
    val assetName: String,
    val downloadUrl: String,
    val size: Long,
    val body: String,
)

object UpdateChecker {
    private const val RELEASE_API_URL =
        "https://api.github.com/repos/alvinxhc/ClashMetaForAndroid/releases/tags/auto-build"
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
        val max = maxOf(r.size, c.size)
        for (i in 0 until max) {
            val rv = r.getOrElse(i) { 0 }
            val cv = c.getOrElse(i) { 0 }
            if (rv != cv) return rv > cv
        }
        return false
    }

    private fun parseVersion(value: String): List<Int>? {
        val found = Regex("(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?").find(value) ?: return null
        return listOfNotNull(
            found.groupValues.getOrNull(1)?.toIntOrNull(),
            found.groupValues.getOrNull(2)?.toIntOrNull(),
            found.groupValues.getOrNull(3)?.toIntOrNull()
        )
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
            RELEASE_API_URL,
            mapOf(
                "Accept" to "application/vnd.github+json",
                "User-Agent" to USER_AGENT
            )
        )
        try {
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(text)
            val body = json.optString("body", "")
            val assets = json.optJSONArray("assets") ?: throw IOException("Release has no assets")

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
                throw IOException("No matching APK asset in release")
            }

            val name = selected.optString("name")
            val version = Regex("^cmfa-(\\d+(?:\\.\\d+)*)-ssid-")
                .find(name)?.groupValues?.get(1)
                ?: Regex("版本[：:]\\s*v?([0-9.]+)")
                    .find(body)?.groupValues?.get(1)
                ?: throw IOException("Cannot determine version from $name")

            val url = selected.optString("browser_download_url")
            if (url.isBlank()) {
                throw IOException("Missing download url")
            }

            return UpdateInfo(
                version = version,
                assetName = name,
                downloadUrl = url,
                size = selected.optLong("size", -1L),
                body = body
            )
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
