package com.suhareb.rustyexplorer.core.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class ReleaseInfo(
    val tag: String,
    val version: String,
    val notes: String,
    val apkUrl: String,
    val apkName: String,
    val apkSize: Long,
    /** Lowercase hex SHA-256 from GitHub's asset metadata, when it provides one. */
    val sha256: String?,
    val pageUrl: String,
)

/**
 * Self-update from GitHub Releases: finds the latest release of [repo] ("owner/name"), downloads its APK over HTTPS,
 * checks it is this app, newer, and signed with the same key as the installed copy, then hands it to Android's
 * package installer (the system always asks the user to confirm).
 */
class UpdateManager(private val context: Context) {

    suspend fun fetchLatest(repo: String): Result<ReleaseInfo?> = withContext(Dispatchers.IO) {
        runCatching {
            require(REPO_PATTERN.matches(repo)) { "Enter the repository as owner/name" }
            val conn = open("https://api.github.com/repos/$repo/releases/latest")
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            try {
                when (val code = conn.responseCode) {
                    200 -> parseRelease(conn.inputStream.bufferedReader().use { it.readText() })
                    404 -> null // no published release yet
                    403, 429 -> throw IOException("GitHub's rate limit was reached. Try again later.")
                    else -> throw IOException("GitHub answered with status $code")
                }
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun parseRelease(body: String): ReleaseInfo? {
        val json = JSONObject(body)
        val tag = json.optString("tag_name")
        val assets = json.optJSONArray("assets") ?: return null
        var chosen: JSONObject? = null
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            val name = a.optString("name")
            if (!name.endsWith(".apk", ignoreCase = true)) continue
            if (chosen == null || (chosen.optString("name").contains("debug", true) && !name.contains("debug", true))) chosen = a
        }
        val apk = chosen ?: return null
        val digest = apk.optString("digest", "")
        return ReleaseInfo(
            tag = tag,
            version = tag.removePrefix("v").removePrefix("V"),
            notes = json.optString("body", ""),
            apkUrl = apk.getString("browser_download_url"),
            apkName = apk.optString("name"),
            apkSize = apk.optLong("size", -1L),
            sha256 = digest.removePrefix("sha256:").takeIf { digest.startsWith("sha256:") && it.length == 64 }?.lowercase(),
            pageUrl = json.optString("html_url", ""),
        )
    }

    /** Downloads and verifies the APK. [onProgress] gets (bytesDone, bytesTotal or -1). */
    suspend fun download(info: ReleaseInfo, onProgress: (Long, Long) -> Unit): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val host = URL(info.apkUrl).host
            if (!(host == "github.com" || host.endsWith(".github.com") || host.endsWith(".githubusercontent.com"))) {
                throw IOException("Refusing to download from $host")
            }
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val part = File(dir, "update.apk.part")
            val out = File(dir, "update.apk")
            val conn = open(info.apkUrl)
            try {
                if (conn.responseCode != 200) throw IOException("The download failed (status ${conn.responseCode})")
                val total = conn.contentLengthLong.takeIf { it > 0 } ?: info.apkSize
                val sha = MessageDigest.getInstance("SHA-256")
                var done = 0L
                var lastReport = 0L
                conn.inputStream.use { input ->
                    part.outputStream().use { o ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            o.write(buf, 0, n)
                            sha.update(buf, 0, n)
                            done += n
                            val now = System.currentTimeMillis()
                            if (now - lastReport > 150) {
                                lastReport = now
                                onProgress(done, total)
                            }
                        }
                    }
                }
                onProgress(done, total)
                val actual = sha.digest().joinToString("") { "%02x".format(it) }
                if (info.sha256 != null && actual != info.sha256) {
                    part.delete()
                    throw IOException("The download is corrupted (checksum mismatch)")
                }
            } finally {
                conn.disconnect()
            }
            if (!part.renameTo(out)) throw IOException("Could not store the download")
            try {
                verify(out)
            } catch (e: Exception) {
                out.delete()
                throw e
            }
            out
        }
    }

    /** The APK must be this app, newer than what is installed, and signed with the same key. */
    private fun verify(file: File) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else signaturesFlag()
        val archive = pm.getPackageArchiveInfo(file.path, flags) ?: throw IOException("The downloaded file is not a valid APK")
        if (archive.packageName != context.packageName) throw IOException("The download is a different app (${archive.packageName})")
        val installed = pm.getPackageInfo(context.packageName, flags)
        if (versionCode(archive) <= versionCode(installed)) throw IOException("The download is not newer than the installed version")
        if (signers(archive) != signers(installed)) {
            throw IOException(
                "The update is signed with a different key than the installed app, so Android would refuse it. " +
                    "Install the signed release once (uninstall this build first); updates will work from then on."
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun signaturesFlag() = PackageManager.GET_SIGNATURES

    @Suppress("DEPRECATION")
    private fun versionCode(p: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()

    @Suppress("DEPRECATION")
    private fun signers(p: PackageInfo): Set<String> {
        val sigs = if (Build.VERSION.SDK_INT >= 28) p.signingInfo?.apkContentsSigners else p.signatures
        return sigs.orEmpty().map { hex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray())) }.toSet()
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    fun canInstall(): Boolean = context.packageManager.canRequestPackageInstalls()

    /** Streams the APK into a package-installer session. Android then asks the user to confirm. */
    fun install(file: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(context.packageName)
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            file.inputStream().use { input ->
                session.openWrite("update.apk", 0, file.length()).use { out ->
                    input.copyTo(out)
                    session.fsync(out)
                }
            }
            val intent = Intent(context, InstallResultReceiver::class.java).setAction(InstallResultReceiver.ACTION)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            session.commit(PendingIntent.getBroadcast(context, id, intent, flags).intentSender)
        }
    }

    private fun open(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "RustyExplorer-updater")
        return c
    }

    companion object {
        private val REPO_PATTERN = Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")
    }
}
