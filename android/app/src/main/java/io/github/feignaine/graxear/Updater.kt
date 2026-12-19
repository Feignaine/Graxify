package io.github.feignaine.graxear

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

const val SiteUrl = "https://graxify.my.id"

/** A newer Graxify on GitHub: its version, the Android app file and the checksum published with it. */
class UpdateInfo(val version: String, val apkUrl: String?, val shaUrl: String?, val notes: String)

/**
 * Tells the user when a new Graxify is out (checked at most twice a day), and installs it from the app: the new APK is
 * downloaded, checked against the published SHA-256, and handed to Android's installer. The website works too.
 */
class Updater(private val app: AppState, private val scope: CoroutineScope) {
    var available by mutableStateOf<UpdateInfo?>(null)
        private set
    /** Shown as a dialog; hidden with "Later" until the next start or the next version. */
    var showing by mutableStateOf(false)
    /** 0..1 while the new version downloads. */
    var progress by mutableStateOf<Float?>(null)
        private set
    var checking by mutableStateOf(false)
        private set

    private val prefs get() = app.store.prefs

    fun check(force: Boolean) {
        if (checking) return
        val now = System.currentTimeMillis()
        if (!force && now - prefs.getLong("updateCheckedAt", 0L) < 12 * 3600_000L) {
            // Known from the last look: still offered without asking GitHub again.
            prefs.getString("updateKnown", null)?.let { offer(parse(JSONObject(it)), force = false) }
            return
        }
        checking = true
        scope.launch {
            val found = try {
                withContext(Dispatchers.IO) { latest() }
            } catch (e: Exception) {
                null
            }
            checking = false
            if (found == null) {
                if (force) app.toast(app.t("upFailed"))
                return@launch
            }
            prefs.edit().putLong("updateCheckedAt", now).putString("updateKnown", found.toString()).apply()
            val info = parse(found)
            if (!offer(info, force) && force) app.toast(app.t("upNone").format(BuildConfig.VERSION_NAME))
        }
    }

    /** True when [info] is newer than this app. */
    private fun offer(info: UpdateInfo, force: Boolean): Boolean {
        if (!isNewer(info.version, BuildConfig.VERSION_NAME)) {
            available = null
            return false
        }
        available = info
        if (force || prefs.getString("updateLater", "") != info.version) showing = true
        return true
    }

    fun later() {
        showing = false
        available?.let { prefs.edit().putString("updateLater", it.version).apply() }
    }

    fun openSite() {
        showing = false
        app.context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$SiteUrl/#download")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun install() {
        val info = available ?: return
        val url = info.apkUrl ?: return openSite()
        if (progress != null) return
        progress = 0f
        scope.launch {
            val file = try {
                withContext(Dispatchers.IO) { download(url, info.shaUrl) }
            } catch (e: Exception) {
                null
            }
            progress = null
            if (file == null) {
                app.toast(app.t("upDownloadFailed"))
                return@launch
            }
            showing = false
            try {
                val uri = FileProvider.getUriForFile(app.context, app.context.packageName + ".share", file)
                app.context.startActivity(
                    Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e: Exception) {
                openSite()
            }
        }
    }

    private fun download(url: String, shaUrl: String?): File {
        val folder = File(app.context.cacheDir, "updates").apply { mkdirs() }
        folder.listFiles()?.forEach { it.delete() }
        val file = File(folder, "Graxify-update.apk")
        val digest = MessageDigest.getInstance("SHA-256")
        val connection = open(url)
        try {
            val total = connection.contentLengthLong
            connection.inputStream.use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var done = 0L
                    var shown = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        done += n
                        if (total > 0 && done - shown > 256 * 1024) {
                            shown = done
                            val part = done.toFloat() / total
                            scope.launch { progress = part }
                        }
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
        // Only the file GitHub published for this version is installed.
        if (shaUrl != null) {
            val expected = text(shaUrl).trim().split(Regex("\\s+")).firstOrNull()?.lowercase() ?: ""
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (expected.length == 64 && expected != actual) {
                file.delete()
                throw IOException("The download does not match its checksum.")
            }
        }
        return file
    }

    companion object {
        private const val LatestRelease = "https://api.github.com/repos/Feignaine/Graxify/releases/latest"

        private fun open(url: String): HttpURLConnection {
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.connectTimeout = 15000
            connection.readTimeout = 30000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", "Graxify/${BuildConfig.VERSION_NAME} (Android)")
            if (connection.responseCode !in 200..299) {
                connection.disconnect()
                throw IOException("HTTP " + connection.responseCode)
            }
            return connection
        }

        private fun text(url: String): String {
            val connection = open(url)
            try {
                return connection.inputStream.bufferedReader().use { it.readText() }
            } finally {
                connection.disconnect()
            }
        }

        fun latest(): JSONObject = JSONObject(text(LatestRelease))

        fun parse(release: JSONObject): UpdateInfo {
            val version = release.optString("tag_name").removePrefix("v")
            var apk: String? = null
            var sha: String? = null
            val assets = release.optJSONArray("assets")
            if (assets != null) for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name")
                val link = asset.optString("browser_download_url").ifEmpty { null }
                if (name.endsWith("-android.apk")) apk = link
                if (name.endsWith("-android.apk.sha256")) sha = link
            }
            return UpdateInfo(version, apk, sha, release.optString("body"))
        }

        /** "1.10.0" is newer than "1.9.2": compared number by number. */
        fun isNewer(candidate: String, current: String): Boolean {
            val a = candidate.split('.', '-').map { it.toIntOrNull() ?: 0 }
            val b = current.split('.', '-').map { it.toIntOrNull() ?: 0 }
            for (i in 0 until maxOf(a.size, b.size)) {
                val x = a.getOrElse(i) { 0 }
                val y = b.getOrElse(i) { 0 }
                if (x != y) return x > y
            }
            return false
        }
    }
}

@Composable
fun UpdateDialog(state: AppState) {
    val updater = state.updater
    val info = updater.available ?: return
    if (!updater.showing) return
    val progress = updater.progress
    AlertDialog(
        onDismissRequest = { if (progress == null) updater.later() },
        title = { Text(trf("upTitle", info.version)) },
        text = {
            Column {
                Text(trf("upText", BuildConfig.VERSION_NAME), fontSize = 14.sp)
                if (progress != null) {
                    Text(tr("upDownloading"), fontSize = 13.sp, color = GxMuted, modifier = Modifier.padding(top = 14.dp, bottom = 6.dp))
                    LinearProgressIndicator(progress = { progress }, color = GxLime, modifier = Modifier.fillMaxWidth())
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { updater.install() },
                enabled = progress == null,
                colors = ButtonDefaults.buttonColors(containerColor = GxLime, contentColor = GxOnLime),
            ) { Text(tr("upNow")) }
        },
        dismissButton = {
            Column {
                TextButton(onClick = { updater.openSite() }, enabled = progress == null) { Text(tr("upSite"), color = GxText) }
                TextButton(onClick = { updater.later() }, enabled = progress == null) { Text(tr("upLater"), color = GxMuted) }
            }
        },
        containerColor = GxPanel,
        titleContentColor = GxText,
        textContentColor = GxText,
    )
}

object UpdateTexts {
    val en = mapOf(
        "upTitle" to "Graxify %s is out",
        "upText" to "You have %s. Update now to get the new version: it installs over this one and keeps everything you have.",
        "upNow" to "Update now", "upSite" to "Open website", "upLater" to "Later",
        "upDownloading" to "Downloading…", "upDownloadFailed" to "The update could not be downloaded. Try again, or get it from the website.",
        "upFailed" to "Could not check for updates. Check your internet connection.",
        "upNone" to "Graxify %s is the newest version.", "upCheck" to "Check for updates",
        "upAvailable" to "Version %s is available",
    )
    val id = mapOf(
        "upTitle" to "Graxify %s sudah keluar",
        "upText" to "Kamu memakai %s. Update sekarang untuk versi baru: dipasang di atas versi ini, semua datamu tetap ada.",
        "upNow" to "Update sekarang", "upSite" to "Buka situs", "upLater" to "Nanti",
        "upDownloading" to "Mengunduh…", "upDownloadFailed" to "Update gagal diunduh. Coba lagi, atau unduh dari situs.",
        "upFailed" to "Tidak bisa memeriksa update. Periksa koneksi internetmu.",
        "upNone" to "Graxify %s sudah versi terbaru.", "upCheck" to "Cek update",
        "upAvailable" to "Versi %s tersedia",
    )
}
