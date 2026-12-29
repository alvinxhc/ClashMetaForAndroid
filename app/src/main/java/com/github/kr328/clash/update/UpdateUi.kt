package com.github.kr328.clash.update

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import com.github.kr328.clash.design.R as DesignR
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume

object UpdateUi {
    private const val PREFS_NAME = "app_update"
    private const val KEY_LAST_AUTO_CHECK = "last_auto_check"
    private const val AUTO_CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L

    private val mutex = Mutex()

    @Volatile
    private var pendingApk: File? = null

    suspend fun autoCheck(activity: Activity) {
        val prefs = activity.getSharedPreferences(PREFS_NAME, Activity.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(KEY_LAST_AUTO_CHECK, 0L) < AUTO_CHECK_INTERVAL_MS) {
            return
        }
        if (!mutex.tryLock()) {
            return
        }
        try {
            if (isActivityGone(activity)) return
            prefs.edit().putLong(KEY_LAST_AUTO_CHECK, now).apply()
            checkAndPrompt(activity, manual = false)
        } finally {
            mutex.unlock()
        }
    }

    suspend fun checkNow(activity: Activity) {
        mutex.withLock {
            if (isActivityGone(activity)) return
            checkAndPrompt(activity, manual = true)
        }
    }

    fun resumePendingInstall(activity: Activity) {
        val apk = pendingApk ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            return
        }
        pendingApk = null
        launchInstaller(activity, apk)
    }

    private suspend fun checkAndPrompt(activity: Activity, manual: Boolean) {
        val current = UpdateChecker.currentVersion(activity)
        val installedAt = try {
            activity.packageManager.getPackageInfo(activity.packageName, 0).lastUpdateTime
        } catch (e: Exception) {
            0L
        }
        val result = withContext(Dispatchers.IO) {
            runCatching { UpdateChecker.fetchLatest(activity) }
        }
        val info = result.getOrNull()
        if (result.isFailure) {
            if (manual) {
                toast(
                    activity,
                    activity.getString(
                        DesignR.string.update_check_failed,
                        result.exceptionOrNull()?.message ?: "Unknown"
                    )
                )
            }
            return
        }
        if (info == null || !UpdateChecker.shouldUpdate(info.version, current, info.publishedAt, installedAt)) {
            if (manual) {
                toast(activity, activity.getString(DesignR.string.update_up_to_date, current))
            }
            return
        }
        if (isActivityGone(activity)) return

        val accepted = promptUpdate(activity, current, info)
        if (!accepted) return
        downloadAndInstall(activity, info)
    }

    private suspend fun promptUpdate(
        activity: Activity,
        current: String,
        info: UpdateInfo
    ): Boolean {
        return suspendCancellableCoroutine { cont ->
            var answered = false
            fun complete(value: Boolean) {
                if (!answered) {
                    answered = true
                    if (cont.isActive) cont.resume(value)
                }
            }

            val message = buildString {
                append(activity.getString(DesignR.string.format_update_found, current, info.version))
                val notes = info.body.trim()
                if (notes.isNotEmpty()) {
                    append("\n\n")
                    append(notes.take(1200))
                }
            }

            val dialog = MaterialAlertDialogBuilder(activity)
                .setTitle(activity.getString(DesignR.string.update_found_title, info.version))
                .setMessage(message)
                .setPositiveButton(DesignR.string.update_download_install) { _, _ ->
                    complete(true)
                }
                .setNegativeButton(DesignR.string.update_later) { _, _ ->
                    complete(false)
                }
                .setOnCancelListener { complete(false) }
                .setOnDismissListener { complete(false) }
                .show()

            cont.invokeOnCancellation { runCatching { dialog.dismiss() } }
        }
    }

    private suspend fun downloadAndInstall(activity: Activity, info: UpdateInfo) {
        val density = activity.resources.displayMetrics.density
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (20 * density).toInt()
            setPadding(padding, padding, padding, padding)
        }
        val progressBar = ProgressBar(
            activity,
            null,
            android.R.attr.progressBarStyleHorizontal
        ).apply {
            isIndeterminate = true
            max = 100
        }
        val status = TextView(activity).apply {
            text = activity.getString(DesignR.string.update_downloading_starting)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * density).toInt()
            }
        }
        container.addView(progressBar)
        container.addView(status)

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(DesignR.string.update_downloading_title, info.version))
            .setView(container)
            .setCancelable(false)
            .create()
        dialog.show()

        val file = try {
            withContext(Dispatchers.IO) {
                UpdateChecker.download(activity, info) { percent, downloaded, total ->
                    activity.runOnUiThread {
                        if (isActivityGone(activity) || !dialog.isShowing) return@runOnUiThread
                        if (percent >= 0) {
                            progressBar.isIndeterminate = false
                            progressBar.progress = percent
                            status.text = activity.getString(
                                DesignR.string.update_downloading_progress,
                                percent,
                                formatBytes(downloaded),
                                if (total > 0) formatBytes(total) else "?"
                            )
                        } else {
                            progressBar.isIndeterminate = true
                            status.text = formatBytes(downloaded)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            runCatching { dialog.dismiss() }
            toast(
                activity,
                activity.getString(
                    DesignR.string.update_download_failed,
                    e.message ?: "Unknown"
                )
            )
            return
        }

        runCatching { dialog.dismiss() }

        if (file == null || !file.exists()) {
            toast(activity, activity.getString(DesignR.string.update_apk_missing))
            return
        }

        installApk(activity, file)
    }

    private fun installApk(activity: Activity, apk: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            pendingApk = apk
            showInstallPermissionDialog(activity)
            return
        }
        launchInstaller(activity, apk)
    }

    private fun showInstallPermissionDialog(activity: Activity) {
        if (isActivityGone(activity)) return
        MaterialAlertDialogBuilder(activity)
            .setTitle(DesignR.string.update_install_title)
            .setMessage(DesignR.string.update_install_message)
            .setPositiveButton(DesignR.string.update_go_settings) { _, _ ->
                runCatching {
                    activity.startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:${activity.packageName}")
                        )
                    )
                }
            }
            .setNegativeButton(DesignR.string.update_later) { _, _ ->
                pendingApk = null
            }
            .setOnCancelListener {
                pendingApk = null
            }
            .show()
    }

    private fun launchInstaller(activity: Activity, apk: File) {
        try {
            val uri = FileProvider.getUriForFile(
                activity,
                "${activity.packageName}.fileprovider",
                apk
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        } catch (e: Exception) {
            toast(
                activity,
                activity.getString(
                    DesignR.string.update_install_failed,
                    e.message ?: "Unknown"
                )
            )
        }
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        return String.format(Locale.US, "%.1f MB", mb)
    }

    private fun isActivityGone(activity: Activity): Boolean {
        return activity.isFinishing || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed)
    }

    private fun toast(activity: Activity, message: String) {
        if (!isActivityGone(activity)) {
            Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
        }
    }
}
