package com.youssef.qrmaster

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

class OtaUpdateManager(
    private val context: Context,
    private val onEvent: (JSONObject) -> Unit,
    private val onReloadRequested: () -> Unit
) {

    data class BundleMeta(
        val bundleVersion: Int,
        val versionName: String,
        val nativeVersion: Int
    )

    data class RemoteManifest(
        val bundleVersion: Int,
        val versionName: String,
        val minNativeVersion: Int,
        val bundleUrl: String,
        val bundleSha256: String,
        val apkUrl: String,
        val apkSha256: String
    )

    companion object {
        const val NATIVE_RUNTIME_VERSION = 1
        private const val AUTO_CHECK_COOLDOWN_MS = 15L * 60L * 1000L
        private const val MAX_BUNDLE_ZIP_BYTES = 20L * 1024L * 1024L
        private const val MAX_EXTRACTED_BYTES = 45L * 1024L * 1024L
        private const val MAX_ZIP_ENTRIES = 250
        private const val MAX_APK_BYTES = 120L * 1024L * 1024L

        private val MANIFEST_URLS = listOf(
            "https://github.com/f0uri/qrmaster/releases/latest/download/ota-manifest.json",
            "https://raw.githubusercontent.com/f0uri/qrmaster/main/ota-manifest.json"
        )
    }

    private val prefs = context.getSharedPreferences("qrmaster_ota", Context.MODE_PRIVATE)
    private val otaRoot = File(context.filesDir, "ota")
    private val currentDir = File(otaRoot, "current")
    private val stagedDir = File(otaRoot, "staged")
    private val activeMetaFile = File(otaRoot, "active.json")
    private val stagedMetaFile = File(otaRoot, "staged.json")
    private val apkDir = File(context.filesDir, "ota_apk")

    private val executor = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    @Volatile private var lastAutoCheckAt = 0L
    @Volatile private var pendingApkManifest: RemoteManifest? = null
    @Volatile private var pendingApkInstallFile: File? = null

    private val builtinMeta: BundleMeta by lazy { readBuiltinMeta() }

    @Synchronized
    fun prepareForLaunch() {
        otaRoot.mkdirs()

        // إذا تم تثبيت حزمة أندرويد أحدث من التحديث المحفوظ، نعتمد ملفات الحزمة الجديدة.
        val active = readMetaFile(activeMetaFile)
        if (active != null && (builtinMeta.bundleVersion >= active.bundleVersion || active.nativeVersion > NATIVE_RUNTIME_VERSION)) {
            clearActiveOta()
        }

        val staged = readMetaFile(stagedMetaFile)
        if (staged != null && staged.bundleVersion <= currentEffectiveMeta().bundleVersion) {
            deleteRecursively(stagedDir)
            stagedMetaFile.delete()
        } else if (staged != null && staged.nativeVersion <= NATIVE_RUNTIME_VERSION && File(stagedDir, "index.html").isFile) {
            // ترقية التحديث الجاهز تلقائيًا عند فتح التطبيق دون أي تدخل يدوي.
            promoteStagedToCurrent(staged)
        }

        // فحص سلامة الإقلاع للحماية من أي حزمة تالفة والعودة التلقائية للنسخة المدمجة.
        val currentActive = readMetaFile(activeMetaFile)
        if (currentActive != null && currentDir.isDirectory) {
            val attempts = prefs.getInt("boot_attempts", 0)
            if (attempts >= 3 || !File(currentDir, "index.html").isFile) {
                clearActiveOta()
            } else {
                prefs.edit().putInt("boot_attempts", attempts + 1).apply()
            }
        }
    }

    @Synchronized
    fun markBootHealthy() {
        prefs.edit().putInt("boot_attempts", 0).apply()
    }

    @Synchronized
    fun currentEffectiveMeta(): BundleMeta {
        val active = readMetaFile(activeMetaFile)
        if (active != null &&
            active.bundleVersion > builtinMeta.bundleVersion &&
            active.nativeVersion <= NATIVE_RUNTIME_VERSION &&
            File(currentDir, "index.html").isFile
        ) {
            return active
        }
        return builtinMeta
    }

    @Synchronized
    fun getInfoJson(): String {
        val effective = currentEffectiveMeta()
        val staged = readMetaFile(stagedMetaFile)
        val hasStaged = staged != null &&
            staged.bundleVersion > effective.bundleVersion &&
            File(stagedDir, "index.html").isFile
        return JSONObject().apply {
            put("bundleVersion", effective.bundleVersion)
            put("versionName", effective.versionName)
            put("nativeVersion", NATIVE_RUNTIME_VERSION)
            put("pendingReady", hasStaged)
            if (hasStaged && staged != null) {
                put("pendingVersionName", staged.versionName)
                put("pendingBundleVersion", staged.bundleVersion)
            }
        }.toString()
    }

    fun openAsset(relativePath: String): InputStream? {
        val clean = relativePath.trimStart('/')
        if (clean.isEmpty() || clean.contains("..")) return null

        val active = readMetaFile(activeMetaFile)
        if (active != null &&
            active.bundleVersion > builtinMeta.bundleVersion &&
            active.nativeVersion <= NATIVE_RUNTIME_VERSION &&
            currentDir.isDirectory
        ) {
            val candidate = File(currentDir, clean)
            val rootPath = runCatching { currentDir.canonicalPath }.getOrNull()
            val candidatePath = runCatching { candidate.canonicalPath }.getOrNull()
            if (rootPath != null &&
                candidatePath != null &&
                candidatePath.startsWith(rootPath + File.separator) &&
                candidate.isFile
            ) {
                return runCatching { FileInputStream(candidate) }.getOrNull()
            }
        }

        return runCatching { context.assets.open(clean) }.getOrNull()
    }

    fun checkForUpdates(manual: Boolean) {
        val now = System.currentTimeMillis()
        if (!manual && now - lastAutoCheckAt < AUTO_CHECK_COOLDOWN_MS) {
            return
        }
        if (!busy.compareAndSet(false, true)) {
            return
        }
        if (!manual) {
            lastAutoCheckAt = now
        }

        executor.execute {
            try {
                val current = currentEffectiveMeta()
                emit("checking", manual = manual, currentVersion = current.versionName)

                val staged = readMetaFile(stagedMetaFile)
                if (staged != null && staged.bundleVersion > current.bundleVersion && File(stagedDir, "index.html").isFile) {
                    emit(
                        "ready",
                        manual = manual,
                        versionName = staged.versionName,
                        currentVersion = current.versionName
                    )
                    return@execute
                }

                val manifest = fetchRemoteManifest() ?: throw IOException("Manifest unavailable")
                if (manifest.bundleVersion <= current.bundleVersion) {
                    emit("up_to_date", manual = manual, currentVersion = current.versionName)
                    return@execute
                }

                if (manifest.minNativeVersion <= NATIVE_RUNTIME_VERSION) {
                    downloadAndStageBundle(manifest, manual, current.versionName)
                } else if (isTrustedGithubUrl(manifest.apkUrl)) {
                    pendingApkManifest = manifest
                    emit(
                        "apk_available",
                        manual = manual,
                        versionName = manifest.versionName,
                        currentVersion = current.versionName
                    )
                } else {
                    emit("up_to_date", manual = manual, currentVersion = current.versionName)
                }
            } catch (_: Exception) {
                emit("error", manual = manual, currentVersion = currentEffectiveMeta().versionName)
            } finally {
                busy.set(false)
            }
        }
    }

    @Synchronized
    fun applyPendingOta(): Boolean {
        val staged = readMetaFile(stagedMetaFile) ?: return false
        if (!File(stagedDir, "index.html").isFile) return false
        val promoted = promoteStagedToCurrent(staged)
        if (promoted) {
            onReloadRequested()
        }
        return promoted
    }

    fun downloadAndInstallPendingApk(activity: Activity) {
        val readyFile = pendingApkInstallFile
        if (readyFile != null && readyFile.isFile) {
            launchPackageInstaller(activity, readyFile)
            return
        }

        val manifest = pendingApkManifest ?: return
        if (!busy.compareAndSet(false, true)) return

        executor.execute {
            try {
                apkDir.mkdirs()
                val tmpApk = File(apkDir, "update_tmp.apk")
                val finalApk = File(apkDir, "QRMaster_update.apk")
                deleteRecursively(tmpApk)

                val digest = downloadToFile(
                    url = manifest.apkUrl,
                    target = tmpApk,
                    maxBytes = MAX_APK_BYTES,
                    progressStatus = "apk_downloading",
                    versionName = manifest.versionName
                )

                if (manifest.apkSha256.isNotBlank() && !digest.equals(manifest.apkSha256, ignoreCase = true)) {
                    tmpApk.delete()
                    throw IOException("APK SHA-256 mismatch")
                }

                if (finalApk.exists()) finalApk.delete()
                if (!tmpApk.renameTo(finalApk)) {
                    tmpApk.copyTo(finalApk, overwrite = true)
                    tmpApk.delete()
                }
                pendingApkInstallFile = finalApk
                activity.runOnUiThread {
                    launchPackageInstaller(activity, finalApk)
                }
            } catch (_: Exception) {
                emit("error", manual = true, currentVersion = currentEffectiveMeta().versionName)
            } finally {
                busy.set(false)
            }
        }
    }

    fun resumePendingApkInstallIfPermitted(activity: Activity) {
        val file = pendingApkInstallFile ?: return
        if (!file.isFile) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            return
        }
        launchPackageInstaller(activity, file)
    }

    private fun launchPackageInstaller(activity: Activity, apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${activity.packageName}")
            )
            activity.startActivity(permIntent)
            return
        }
        pendingApkInstallFile = null
        val uri = FileProvider.getUriForFile(
            activity,
            "${activity.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        activity.startActivity(installIntent)
    }

    private fun downloadAndStageBundle(manifest: RemoteManifest, manual: Boolean, currentVer: String) {
        if (!isTrustedGithubUrl(manifest.bundleUrl) || manifest.bundleSha256.length != 64) {
            throw IOException("Untrusted bundle metadata")
        }

        otaRoot.mkdirs()
        val zipFile = File(otaRoot, "bundle_download.zip")
        val tmpStage = File(otaRoot, "staged_tmp")
        deleteRecursively(zipFile)
        deleteRecursively(tmpStage)

        val actualSha = downloadToFile(
            url = manifest.bundleUrl,
            target = zipFile,
            maxBytes = MAX_BUNDLE_ZIP_BYTES,
            progressStatus = "downloading",
            versionName = manifest.versionName
        )

        if (!actualSha.equals(manifest.bundleSha256, ignoreCase = true)) {
            zipFile.delete()
            throw IOException("Bundle SHA-256 mismatch")
        }

        extractVerifiedZip(zipFile, tmpStage)
        zipFile.delete()

        val indexCheck = File(tmpStage, "index.html")
        if (!indexCheck.isFile || indexCheck.length() < 256L) {
            deleteRecursively(tmpStage)
            throw IOException("Extracted bundle missing index.html")
        }

        synchronized(this) {
            deleteRecursively(stagedDir)
            if (!tmpStage.renameTo(stagedDir)) {
                throw IOException("Failed staging bundle")
            }
            val meta = BundleMeta(
                bundleVersion = manifest.bundleVersion,
                versionName = manifest.versionName,
                nativeVersion = manifest.minNativeVersion
            )
            writeMetaFile(stagedMetaFile, meta)
        }

        emit(
            "ready",
            manual = manual,
            versionName = manifest.versionName,
            currentVersion = currentVer
        )
    }

    @Synchronized
    private fun promoteStagedToCurrent(staged: BundleMeta): Boolean {
        if (!stagedDir.isDirectory || !File(stagedDir, "index.html").isFile) return false
        val backupDir = File(otaRoot, "current_bak")
        deleteRecursively(backupDir)

        if (currentDir.exists() && !currentDir.renameTo(backupDir)) {
            deleteRecursively(currentDir)
        }
        if (!stagedDir.renameTo(currentDir)) {
            if (backupDir.exists()) backupDir.renameTo(currentDir)
            return false
        }

        deleteRecursively(backupDir)
        writeMetaFile(activeMetaFile, staged)
        stagedMetaFile.delete()
        prefs.edit().putInt("boot_attempts", 0).apply()
        return true
    }

    @Synchronized
    private fun clearActiveOta() {
        deleteRecursively(currentDir)
        activeMetaFile.delete()
        prefs.edit().putInt("boot_attempts", 0).apply()
    }

    private fun fetchRemoteManifest(): RemoteManifest? {
        for (baseUrl in MANIFEST_URLS) {
            val sep = if (baseUrl.contains("?")) "&" else "?"
            val urlWithBust = "${baseUrl}${sep}t=${System.currentTimeMillis()}"
            val text = runCatching { fetchTextHttps(urlWithBust) }.getOrNull() ?: continue
            val parsed = runCatching { parseManifest(text) }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    private fun parseManifest(raw: String): RemoteManifest? {
        val obj = JSONObject(raw)
        val bundleVersion = obj.optInt("bundleVersion", -1)
        val versionName = obj.optString("versionName", "").trim()
        val minNativeVersion = obj.optInt("minNativeVersion", 1)
        val bundleUrl = obj.optString("bundleUrl", "").trim()
        val bundleSha256 = obj.optString("bundleSha256", "").trim()
        val apkUrl = obj.optString("apkUrl", "").trim()
        val apkSha256 = obj.optString("apkSha256", "").trim()
        if (bundleVersion <= 0 || versionName.isEmpty()) return null
        return RemoteManifest(
            bundleVersion = bundleVersion,
            versionName = versionName,
            minNativeVersion = minNativeVersion,
            bundleUrl = bundleUrl,
            bundleSha256 = bundleSha256,
            apkUrl = apkUrl,
            apkSha256 = apkSha256
        )
    }

    private fun openFollowingHttpsRedirects(initialUrl: String): HttpURLConnection {
        var currentUrl = initialUrl
        for (hop in 0 until 6) {
            val parsed = URL(currentUrl)
            if (!"https".equals(parsed.protocol, ignoreCase = true)) {
                throw IOException("HTTPS required")
            }
            val conn = (parsed.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = "GET"
                connectTimeout = 15000
                readTimeout = 30000
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("User-Agent", "QRMaster-OTA/2.0")
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) throw IOException("Redirect missing Location")
                currentUrl = URL(parsed, location).toString()
                continue
            }
            if (code != HttpURLConnection.HTTP_OK) {
                conn.disconnect()
                throw IOException("HTTP $code")
            }
            return conn
        }
        throw IOException("Too many redirects")
    }

    private fun fetchTextHttps(url: String): String {
        val conn = openFollowingHttpsRedirects(url)
        try {
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    total += read
                    if (total > 512 * 1024) throw IOException("Manifest too large")
                    out.write(buf, 0, read)
                }
                return out.toString(StandardCharsets.UTF_8.name())
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadToFile(
        url: String,
        target: File,
        maxBytes: Long,
        progressStatus: String,
        versionName: String
    ): String {
        val conn = openFollowingHttpsRedirects(url)
        try {
            val contentLength = conn.contentLengthLong
            if (contentLength > maxBytes) throw IOException("Archive exceeds maximum size")
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            var lastReportedPct = -1

            BufferedInputStream(conn.inputStream).use { input ->
                FileOutputStream(target).use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        written += n
                        if (written > maxBytes) throw IOException("Download exceeded maxBytes")
                        digest.update(buf, 0, n)
                        out.write(buf, 0, n)

                        if (contentLength > 0) {
                            val pct = ((written * 100L) / contentLength).toInt().coerceIn(1, 100)
                            if (pct - lastReportedPct >= 8 || pct == 100) {
                                lastReportedPct = pct
                                emit(progressStatus, percent = pct, versionName = versionName)
                            }
                        }
                    }
                    out.flush()
                }
            }

            return digest.digest().joinToString("") { "%02x".format(Locale.US, it) }
        } finally {
            conn.disconnect()
        }
    }

    private fun extractVerifiedZip(zipFile: File, destDir: File) {
        destDir.mkdirs()
        val destCanonical = destDir.canonicalPath
        var entries = 0
        var totalBytes = 0L

        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                entries++
                if (entries > MAX_ZIP_ENTRIES) throw IOException("Too many ZIP entries")

                val name = entry.name.replace('\\', '/').trimStart('/')
                if (name.isEmpty() || name.contains("..")) {
                    throw IOException("Invalid ZIP entry path")
                }

                val outFile = File(destDir, name)
                val outCanonical = outFile.canonicalPath
                if (!outCanonical.startsWith(destCanonical + File.separator)) {
                    throw IOException("Zip-Slip blocked")
                }

                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { out ->
                        val buf = ByteArray(8192)
                        while (true) {
                            val n = zis.read(buf)
                            if (n < 0) break
                            totalBytes += n
                            if (totalBytes > MAX_EXTRACTED_BYTES) {
                                throw IOException("Extracted bundle too large")
                            }
                            out.write(buf, 0, n)
                        }
                    }
                }
                zis.closeEntry()
            }
        }
    }

    private fun isTrustedGithubUrl(rawUrl: String): Boolean {
        return runCatching {
            val u = Uri.parse(rawUrl)
            val host = u.host?.lowercase(Locale.US) ?: return false
            val path = u.path ?: return false
            "https".equals(u.scheme, ignoreCase = true) &&
                (host == "github.com" || host == "raw.githubusercontent.com") &&
                path.startsWith("/f0uri/qrmaster/", ignoreCase = true)
        }.getOrDefault(false)
    }

    private fun readBuiltinMeta(): BundleMeta {
        return runCatching {
            val raw = context.assets.open("ota-builtin.json").bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            val obj = JSONObject(raw)
            BundleMeta(
                bundleVersion = obj.optInt("bundleVersion", 100),
                versionName = obj.optString("versionName", "2.0.0"),
                nativeVersion = obj.optInt("nativeVersion", NATIVE_RUNTIME_VERSION)
            )
        }.getOrDefault(BundleMeta(100, "2.0.0", NATIVE_RUNTIME_VERSION))
    }

    private fun readMetaFile(file: File): BundleMeta? {
        if (!file.isFile) return null
        return runCatching {
            val obj = JSONObject(file.readText(StandardCharsets.UTF_8))
            BundleMeta(
                bundleVersion = obj.getInt("bundleVersion"),
                versionName = obj.getString("versionName"),
                nativeVersion = obj.optInt("nativeVersion", 1)
            )
        }.getOrNull()
    }

    private fun writeMetaFile(file: File, meta: BundleMeta) {
        val obj = JSONObject().apply {
            put("bundleVersion", meta.bundleVersion)
            put("versionName", meta.versionName)
            put("nativeVersion", meta.nativeVersion)
        }
        file.writeText(obj.toString(), StandardCharsets.UTF_8)
    }

    private fun deleteRecursively(target: File) {
        if (!target.exists()) return
        if (target.isDirectory) {
            target.listFiles()?.forEach { deleteRecursively(it) }
        }
        target.delete()
    }

    private fun emit(
        status: String,
        manual: Boolean = false,
        percent: Int = 0,
        versionName: String = "",
        currentVersion: String = ""
    ) {
        val payload = JSONObject().apply {
            put("status", status)
            put("manual", manual)
            if (percent > 0) put("percent", percent)
            if (versionName.isNotEmpty()) put("versionName", versionName)
            if (currentVersion.isNotEmpty()) put("currentVersion", currentVersion)
        }
        onEvent(payload)
    }
}
