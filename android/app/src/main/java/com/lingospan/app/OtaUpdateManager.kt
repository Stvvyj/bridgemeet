package com.lingospan.app

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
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
    private val installing = AtomicBoolean(false)
    @Volatile private var webUpdateReady = false
    @Volatile private var foregroundPromptShown = false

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

    /**
     * Silent, forced updates.
     *  - Web layer: downloaded in the background, applied on the next cold start or when the app
     *    comes back after a while in the background (never while recording or processing).
     *  - APK layer: downloaded and SHA-256 verified in the background, then installed through
     *    PackageInstaller. Once LingoSpan is its own installer of record (Android 12+), the install
     *    needs no user action and runs while the app is in the background. Until then (first
     *    switch, or Android 11 and older) the system asks for one confirmation in the foreground.
     *  Only a check the user starts from Settings shows any message.
     */
    fun checkForUpdates(userInitiated: Boolean) {
        if (!checking.compareAndSet(false, true)) {
            if (userInitiated) toast("正在檢查更新中，請稍候...")
            return
        }

        executor.execute {
            try {
                cleanupInstalledApk()
                val manifestText = fetchText(BuildConfig.OTA_MANIFEST_URL + "?t=" + System.currentTimeMillis())
                val json = JSONObject(manifestText)

                val webVersion = json.optString("webVersion", "").trim()
                val webUrl = json.optString("webUrl", "").trim()
                val webSha256 = json.optString("webSha256", "").trim().lowercase()

                val apkVersionCode = json.optInt("apkVersionCode", 0)
                val apkVersionName = json.optString("apkVersionName", "").trim()
                val apkUrl = json.optString("apkUrl", "").trim()
                val apkSha256 = json.optString("apkSha256", "").trim().lowercase()

                // Layer 2: native APK
                var apkPending = false
                if (apkVersionCode > BuildConfig.VERSION_CODE && apkUrl.startsWith("https://")) {
                    apkPending = true
                    if (userInitiated) toast("發現新版 APK v${apkVersionName.ifBlank { "$apkVersionCode" }}，正在背景下載…")
                    val apk = ensureApkDownloaded(apkUrl, apkSha256, apkVersionCode)
                    if (apk != null) {
                        activity.runOnUiThread { onApkReady(userInitiated) }
                    } else if (userInitiated) {
                        toast("APK 下載或校驗失敗，請稍後再試")
                    }
                }

                // Layer 1: web hot update (still useful while an APK update is pending)
                val currentWebSha = prefs.getString(KEY_WEB_SHA256, "").orEmpty().lowercase()
                val needsWebUpdate = webUrl.startsWith("https://") && webSha256.length == 64 && webSha256 != currentWebSha
                var webUpdated = false
                if (needsWebUpdate) {
                    webUpdated = downloadAndVerifyWebOta(webUrl, webSha256, webVersion)
                    if (webUpdated) webUpdateReady = true
                }

                if (userInitiated) {
                    activity.runOnUiThread {
                        when {
                            webUpdated && !isRecordingProvider() -> {
                                toast("已更新至 v$webVersion，重新載入中…")
                                webUpdateReady = false
                                onReloadWebRequested()
                            }
                            webUpdated -> toast("已下載 v$webVersion，錄音結束後自動套用")
                            !apkPending -> toast("目前已是最新版本（APK v${BuildConfig.VERSION_NAME} / Web ${getWebVersionLabel()}）")
                        }
                    }
                }
            } catch (err: Throwable) {
                if (userInitiated) toast("檢查更新失敗：${err.message ?: "請檢查網路連線"}")
            } finally {
                checking.set(false)
            }
        }
    }

    /** The app went to the background and the page is idle: a silent APK install can run now. */
    fun onAppBackgrounded(busy: Boolean) {
        if (busy || isRecordingProvider()) return
        if (canInstallSilently() && readyApkFile() != null) installReadyApk()
    }

    /** The app is back in the foreground after [backgroundMs]: apply a downloaded web update. */
    fun onAppForegrounded(backgroundMs: Long, busy: Boolean) {
        if (busy || isRecordingProvider()) return
        if (webUpdateReady && backgroundMs >= 2 * 60 * 1000L) {
            webUpdateReady = false
            onReloadWebRequested()
        }
    }

    private fun onApkReady(userInitiated: Boolean) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (canInstallSilently()) {
            // Installs on its own the next time the app goes to the background.
            if (userInitiated && !isRecordingProvider()) installReadyApk()
            return
        }
        // First switch (or Android 11 and older): the system needs one confirmation, so install
        // while the app is in front and idle, once per launch.
        if (isRecordingProvider() || (!userInitiated && foregroundPromptShown)) return
        foregroundPromptShown = true
        installReadyApk()
    }

    private fun canInstallSilently(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && isSelfInstaller()

    private fun isSelfInstaller(): Boolean = try {
        val pm = activity.packageManager
        val installer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            pm.getInstallSourceInfo(activity.packageName).installingPackageName
        } else {
            @Suppress("DEPRECATION")
            pm.getInstallerPackageName(activity.packageName)
        }
        installer == activity.packageName
    } catch (_: Throwable) {
        false
    }

    private fun readyApkFile(): File? {
        val code = prefs.getInt(KEY_APK_READY_CODE, 0)
        val f = File(otaDir, APK_FILE_NAME)
        return if (code > BuildConfig.VERSION_CODE && f.exists() && f.length() > 0) f else null
    }

    private fun cleanupInstalledApk() {
        val code = prefs.getInt(KEY_APK_READY_CODE, 0)
        if (code != 0 && code <= BuildConfig.VERSION_CODE) {
            File(otaDir, APK_FILE_NAME).delete()
            prefs.edit().remove(KEY_APK_READY_CODE).remove(KEY_APK_READY_SHA).apply()
        }
    }

    /** Downloads the APK once and keeps it until installed; returns null if download or checksum fails. */
    private fun ensureApkDownloaded(apkUrl: String, expectedSha256: String, versionCode: Int): File? {
        if (expectedSha256.length != 64) return null
        val target = File(otaDir, APK_FILE_NAME)
        if (prefs.getInt(KEY_APK_READY_CODE, 0) == versionCode &&
            prefs.getString(KEY_APK_READY_SHA, "") == expectedSha256 && target.exists()
        ) {
            return target
        }
        val tmp = File(otaDir, "$APK_FILE_NAME.part")
        val digest = MessageDigest.getInstance("SHA-256")
        val conn = openConnectionWithRedirects(apkUrl)
        try {
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(16384)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        digest.update(buf, 0, read)
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
        val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actualSha.equals(expectedSha256, ignoreCase = true)) {
            tmp.delete()
            return null
        }
        target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        prefs.edit().putInt(KEY_APK_READY_CODE, versionCode).putString(KEY_APK_READY_SHA, expectedSha256).apply()
        return target
    }

    private fun installReadyApk() {
        val apk = readyApkFile() ?: return
        if (!installing.compareAndSet(false, true)) return
        executor.execute {
            try {
                val installer = activity.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(activity.packageName)
                    setInstallReason(PackageManager.INSTALL_REASON_USER)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                    }
                }
                val sessionId = installer.createSession(params)
                installer.openSession(sessionId).use { session ->
                    FileInputStream(apk).use { input ->
                        session.openWrite("base.apk", 0, apk.length()).use { out ->
                            input.copyTo(out)
                            session.fsync(out)
                        }
                    }
                    val statusIntent = Intent(activity, ApkInstallReceiver::class.java)
                        .setAction(ApkInstallReceiver.ACTION_INSTALL_STATUS)
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
                    val pending = PendingIntent.getBroadcast(activity, sessionId, statusIntent, flags)
                    session.commit(pending.intentSender)
                }
            } catch (_: Throwable) {
                // Try again on the next check.
            } finally {
                installing.set(false)
            }
        }
    }

    private fun toast(msg: String) {
        activity.runOnUiThread {
            if (!activity.isFinishing && !activity.isDestroyed) Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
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
        private const val KEY_APK_READY_CODE = "ota_apk_ready_code"
        private const val KEY_APK_READY_SHA = "ota_apk_ready_sha"
        private const val APK_FILE_NAME = "lingospan-update.apk"
    }
}
