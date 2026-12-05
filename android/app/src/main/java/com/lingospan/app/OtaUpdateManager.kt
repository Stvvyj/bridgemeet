package com.lingospan.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class OtaUpdateManager(
    private val activity: Activity,
    private val isRecordingProvider: () -> Boolean,
    private val onReloadWebRequested: () -> Unit
) {
    private val executor = Executors.newSingleThreadExecutor()
    private val checking = AtomicBoolean(false)
    private val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val otaDir: File
        get() = File(activity.filesDir, "ota").apply { mkdirs() }

    private val activeOtaHtmlFile: File
        get() = File(otaDir, "index.html")

    fun openActiveWebHtmlStream(): InputStream {
        val otaFile = activeOtaHtmlFile
        // Discard web OTA files fetched under a different APK build: after an APK upgrade the
        // bundled index.html is newer and must win until the next manifest check.
        if (otaFile.exists() && prefs.getInt(KEY_WEB_APK_CODE, -1) != BuildConfig.VERSION_CODE) {
            otaFile.delete()
            prefs.edit().remove(KEY_WEB_SHA256).remove(KEY_WEB_VERSION).remove(KEY_WEB_APK_CODE).apply()
        }
        if (otaFile.exists() && otaFile.length() > 16384L) {
            return BufferedInputStream(FileInputStream(otaFile))
        }
        return activity.assets.open("www/index.html")
    }

    fun getWebVersionLabel(): String {
        val savedVer = prefs.getString(KEY_WEB_VERSION, null)
        return if (!savedVer.isNullOrBlank() && activeOtaHtmlFile.exists()) {
            "$savedVer (OTA)"
        } else {
            "${BuildConfig.VERSION_NAME} (內建)"
        }
    }

    fun checkForUpdates(userInitiated: Boolean) {
        if (!checking.compareAndSet(false, true)) {
            if (userInitiated) {
                activity.runOnUiThread {
                    Toast.makeText(activity, "正在檢查更新中，請稍候...", Toast.LENGTH_SHORT).show()
                }
            }
            return
        }

        executor.execute {
            try {
                val manifestText = fetchText(BuildConfig.OTA_MANIFEST_URL + "?t=" + System.currentTimeMillis())
                val json = JSONObject(manifestText)

                val webVersion = json.optString("webVersion", "").trim()
                val webUrl = json.optString("webUrl", "").trim()
                val webSha256 = json.optString("webSha256", "").trim().lowercase()

                val apkVersionCode = json.optInt("apkVersionCode", 0)
                val apkVersionName = json.optString("apkVersionName", "").trim()
                val apkUrl = json.optString("apkUrl", "").trim()
                val apkSha256 = json.optString("apkSha256", "").trim().lowercase()
                val releaseNotes = json.optString("releaseNotes", "").trim()

                // Layer 2: Check Native APK Upgrade first
                if (apkVersionCode > BuildConfig.VERSION_CODE && apkUrl.startsWith("https://")) {
                    activity.runOnUiThread {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            promptApkUpgrade(apkVersionName.ifBlank { "v$apkVersionCode" }, apkUrl, apkSha256, releaseNotes)
                        }
                    }
                    return@execute
                }

                // Layer 1: Check Web OTA Hot-Update (zero reinstall)
                val currentWebSha = prefs.getString(KEY_WEB_SHA256, "").orEmpty().lowercase()
                val currentWebVer = prefs.getString(KEY_WEB_VERSION, "").orEmpty()
                val needsWebUpdate = webUrl.startsWith("https://") && (
                    (webSha256.isNotEmpty() && webSha256 != currentWebSha) ||
                    (webSha256.isEmpty() && webVersion.isNotEmpty() && webVersion != currentWebVer)
                )

                if (needsWebUpdate) {
                    val updated = downloadAndVerifyWebOta(webUrl, webSha256, webVersion)
                    if (updated) {
                        activity.runOnUiThread {
                            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                            if (isRecordingProvider()) {
                                Toast.makeText(
                                    activity,
                                    "已於背景下載新版網頁功能 v$webVersion，將於下次開啟自動套用（不中斷錄音）",
                                    Toast.LENGTH_LONG
                                ).show()
                            } else {
                                AlertDialog.Builder(activity)
                                    .setTitle("✨ 已就緒：LingoSpan v$webVersion")
                                    .setMessage(
                                        buildString {
                                            append("已完成網頁核心 OTA 熱更新（免重新安裝 APK，您的 API Key 與歷史紀錄皆完整保留）。")
                                            if (releaseNotes.isNotEmpty()) {
                                                append("\n\n更新內容：\n")
                                                append(releaseNotes)
                                            }
                                            append("\n\n是否立即重新載入套用？")
                                        }
                                    )
                                    .setPositiveButton("立即套用") { _, _ -> onReloadWebRequested() }
                                    .setNegativeButton("下次再說", null)
                                    .show()
                            }
                        }
                        return@execute
                    }
                }

                if (userInitiated) {
                    activity.runOnUiThread {
                        Toast.makeText(
                            activity,
                            "目前已是最新版本（APK v${BuildConfig.VERSION_NAME} / Web ${getWebVersionLabel()}）",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } catch (err: Throwable) {
                if (userInitiated) {
                    activity.runOnUiThread {
                        Toast.makeText(activity, "檢查更新失敗：${err.message ?: "請檢查網路連線"}", Toast.LENGTH_LONG).show()
                    }
                }
            } finally {
                checking.set(false)
            }
        }
    }

    private fun downloadAndVerifyWebOta(url: String, expectedSha256: String, version: String): Boolean {
        val tmpFile = File(otaDir, "index.html.tmp")
        val bytes = fetchBytes(url + (if (url.contains("?")) "&" else "?") + "v=" + System.currentTimeMillis())
        if (bytes.size < 16384) return false

        val actualSha = sha256Hex(bytes)
        if (expectedSha256.length != 64 || !actualSha.equals(expectedSha256, ignoreCase = true)) {
            return false
        }

        val textSample = String(bytes, Charsets.UTF_8)
        if (!textSample.contains("lingospan-app-script") || !textSample.contains("</html>")) {
            return false
        }

        FileOutputStream(tmpFile).use { it.write(bytes) }
        val target = activeOtaHtmlFile
        if (target.exists()) target.delete()
        if (!tmpFile.renameTo(target)) {
            tmpFile.copyTo(target, overwrite = true)
            tmpFile.delete()
        }

        prefs.edit()
            .putString(KEY_WEB_SHA256, actualSha)
            .putString(KEY_WEB_VERSION, version.ifBlank { BuildConfig.VERSION_NAME })
            .putInt(KEY_WEB_APK_CODE, BuildConfig.VERSION_CODE)
            .apply()
        return true
    }

    private fun promptApkUpgrade(versionName: String, apkUrl: String, apkSha256: String, notes: String) {
        if (isRecordingProvider()) {
            Toast.makeText(activity, "偵測到新版 APK v$versionName，請於錄音結束後至「設定」進行升級", Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(activity)
            .setTitle("📲 發現新版本 APK v$versionName")
            .setMessage(
                buildString {
                    append("偵測到 Android App 殼層新版本（目前為 v${BuildConfig.VERSION_NAME}）。")
                    if (notes.isNotEmpty()) {
                        append("\n\n更新項目：\n")
                        append(notes)
                    }
                    append("\n\n點擊「立即更新」將自動下載並呼叫系統安裝程式（所有紀錄與加密金鑰皆會保留）。")
                }
            )
            .setPositiveButton("立即下載更新") { _, _ -> downloadAndInstallApk(apkUrl, apkSha256) }
            .setNegativeButton("稍後", null)
            .show()
    }

    private fun downloadAndInstallApk(apkUrl: String, expectedSha256: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(activity)
                .setTitle("需要開啟「安裝未知應用程式」權限")
                .setMessage("為了讓 LingoSpan 自動完成 APK 更新，請在接下來的系統畫面開啟「允許來自此來源的應用程式」，開啟後再點一次檢查更新。")
                .setPositiveButton("前往開啟") { _, _ ->
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}")
                    )
                    activity.startActivity(intent)
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }

        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = 100
            progress = 0
        }
        val statusText = TextView(activity).apply {
            text = "正在下載新版 APK..."
            setPadding(0, 0, 0, 16)
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 40, 56, 24)
            addView(statusText)
            addView(progressBar)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("下載 LingoSpan 更新")
            .setView(container)
            .setCancelable(false)
            .create()
        dialog.show()

        executor.execute {
            try {
                val apkDir = File(activity.cacheDir, "ota").apply { mkdirs() }
                val apkFile = File(apkDir, "lingospan-update.apk")
                val conn = openConnectionWithRedirects(apkUrl)
                val totalLen = conn.contentLengthLong
                val digest = MessageDigest.getInstance("SHA-256")
                var downloaded = 0L

                conn.inputStream.use { input ->
                    FileOutputStream(apkFile).use { out ->
                        val buf = ByteArray(16384)
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            out.write(buf, 0, read)
                            digest.update(buf, 0, read)
                            downloaded += read
                            if (totalLen > 0) {
                                val pct = ((downloaded * 100L) / totalLen).toInt().coerceIn(0, 100)
                                activity.runOnUiThread {
                                    progressBar.progress = pct
                                    statusText.text = "下載中... $pct%"
                                }
                            }
                        }
                    }
                }
                conn.disconnect()

                val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                if (expectedSha256.length != 64 || !actualSha.equals(expectedSha256, ignoreCase = true)) {
                    apkFile.delete()
                    throw IllegalStateException("APK SHA-256 校驗失敗，已中止安裝以保護安全")
                }

                val apkUri = FileProvider.getUriForFile(
                    activity,
                    "${BuildConfig.APPLICATION_ID}.fileprovider",
                    apkFile
                )
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(apkUri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }

                activity.runOnUiThread {
                    if (dialog.isShowing) dialog.dismiss()
                    activity.startActivity(installIntent)
                }
            } catch (err: Throwable) {
                activity.runOnUiThread {
                    if (dialog.isShowing) dialog.dismiss()
                    Toast.makeText(activity, "APK 下載失敗：${err.message ?: err}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun openConnectionWithRedirects(rawUrl: String): HttpURLConnection {
        var current = rawUrl
        var redirects = 0
        while (redirects < 6) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 30000
                instanceFollowRedirects = false
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("User-Agent", "LingoSpan-Android/${BuildConfig.VERSION_NAME}")
            }
            val code = conn.responseCode
            if (code in 301..308) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IllegalStateException("HTTP $code without Location")
                current = URL(URL(current), loc).toString()
                redirects++
            } else if (code in 200..299) {
                return conn
            } else {
                conn.disconnect()
                throw IllegalStateException("HTTP $code")
            }
        }
        throw IllegalStateException("Too many redirects")
    }

    private fun fetchText(url: String): String = String(fetchBytes(url), Charsets.UTF_8)

    private fun fetchBytes(url: String): ByteArray {
        val conn = openConnectionWithRedirects(url)
        try {
            return conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    private fun sha256Hex(data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val PREFS_NAME = "lingospan_ota_prefs"
        private const val KEY_WEB_SHA256 = "ota_web_sha256"
        private const val KEY_WEB_VERSION = "ota_web_version"
        private const val KEY_WEB_APK_CODE = "ota_web_apk_code"
    }
}
