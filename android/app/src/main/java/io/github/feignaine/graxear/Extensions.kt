package io.github.feignaine.graxear

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * A community lyrics source, described by a JSON file (docs/extensions/API.md). It holds no code: only an address to
 * ask and where the lyrics are in the reply. Graxify contacts nothing but the hosts listed in it.
 */
data class LyricsExtension(
    val id: String,
    val name: String,
    val version: String,
    val author: String,
    val description: String,
    val hosts: List<String>,
    val url: String,
    val paths: List<String>,
    val enabled: Boolean = true,
) {
    /** The address with the song filled in. Only the four known placeholders exist. */
    fun address(title: String, artist: String, album: String, seconds: Long): String {
        val values = mapOf("title" to title, "artist" to artist, "album" to album, "duration" to seconds.toString())
        return Placeholder.replace(url) { enc(values.getValue(it.groupValues[1])).replace("+", "%20") }
    }

    /** All texts the reply has at [paths], in order. Without paths the reply itself is the lyrics. */
    fun texts(reply: String): List<String> {
        if (paths.isEmpty()) return listOf(reply).filter { it.isNotBlank() }
        val root: Any = if (reply.trimStart().startsWith("[")) JSONArray(reply) else JSONObject(reply)
        return paths.mapNotNull { path ->
            var node: Any? = root
            for (part in path.split('.')) {
                node = when (val at = node) {
                    is JSONObject -> at.opt(part)
                    is JSONArray -> part.toIntOrNull()?.let { at.opt(it) }
                    else -> null
                }
            }
            (node as? String)?.takeIf { it.isNotBlank() }
        }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("version", version).put("author", author).put("description", description)
        .put("capabilities", JSONArray(listOf("lyrics"))).put("hosts", JSONArray(hosts))
        .put("lyrics", JSONObject().put("url", url).put("paths", JSONArray(paths)))

    companion object {
        const val MAX_MANIFEST = 64 * 1024
        private val Placeholder = Regex("""\{(title|artist|album|duration)\}""")
        private val Id = Regex("""[a-z0-9][a-z0-9._-]{1,63}""")
        private val Host = Regex("""(?=.{1,253}$)([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,}""")
        private val PrivateHost = Regex(""".*\.(local|localhost|internal|lan|home|arpa)""")
        private val Address = Regex("""https://([a-z0-9.-]+)/[^\s\\]*""")

        /** Throws when anything is missing or not allowed; the message names the field. */
        fun parse(raw: String): LyricsExtension {
            require(raw.length <= MAX_MANIFEST) { "The file is too large" }
            val data = JSONObject(raw.trimStart('\uFEFF'))
            fun text(name: String, max: Int) = data.optString(name).trim().take(max)
            val id = text("id", 100).lowercase()
            require(Id.matches(id)) { "id" }
            val name = text("name", 80)
            require(name.isNotEmpty()) { "name" }
            val version = text("version", 40)
            require(version.isNotEmpty()) { "version" }
            require(strings(data.optJSONArray("capabilities")) == listOf("lyrics")) { "capabilities" }
            val hosts = strings(data.optJSONArray("hosts")).map { it.trim().lowercase() }.distinct()
            require(hosts.isNotEmpty() && hosts.size <= 10 && hosts.all { Host.matches(it) && !PrivateHost.matches(it) }) { "hosts" }
            val lyrics = requireNotNull(data.optJSONObject("lyrics")) { "lyrics" }
            val url = lyrics.optString("url").trim()
            val host = Address.matchEntire(url)?.groupValues?.get(1)
            require(host != null && host in hosts) { "lyrics.url" }
            require(Placeholder.replace(url, "").none { it == '{' || it == '}' }) { "lyrics.url" }
            val paths = strings(lyrics.optJSONArray("paths"))
            require(paths.size <= 10 && paths.all { it.isNotBlank() }) { "lyrics.paths" }
            return LyricsExtension(id, name, version, text("author", 80), text("description", 300), hosts, url, paths)
        }

        private fun strings(list: JSONArray?): List<String> =
            if (list == null) emptyList() else (0 until list.length()).map { list.optString(it) }
    }
}

class ExtensionRegistry(context: Context) {
    private val file = File(context.filesDir, "extensions.json")

    fun list(): List<LyricsExtension> = try {
        val saved = JSONArray(file.readText())
        (0 until saved.length()).mapNotNull { index ->
            try {
                val item = saved.getJSONObject(index)
                LyricsExtension.parse(item.getJSONObject("manifest").toString()).copy(enabled = item.optBoolean("enabled"))
            } catch (e: Exception) {
                null
            }
        }
    } catch (e: Exception) {
        emptyList()
    }

    fun install(extension: LyricsExtension) = save(list().filterNot { it.id == extension.id } + extension)
    fun enable(id: String, enabled: Boolean) = save(list().map { if (it.id == id) it.copy(enabled = enabled) else it })
    fun remove(id: String) = save(list().filterNot { it.id == id })

    private fun save(items: List<LyricsExtension>) = file.writeSafely(
        JSONArray(items.map { JSONObject().put("enabled", it.enabled).put("manifest", it.toJson()) }).toString(),
    )

    /** Asks every enabled extension; timed lyrics win, else the first plain ones. A broken extension is passed over. */
    fun findLyrics(query: LyricsQuery): String? {
        if (query.title.isBlank()) return null
        var plain: String? = null
        for (extension in list().filter { it.enabled }) {
            try {
                val reply = fetch(extension.address(query.title, query.artist, query.album, query.durationMs / 1000)) ?: continue
                for (text in extension.texts(reply)) {
                    val lyrics = Lrc.parse(text) ?: continue
                    if (lyrics.synced) return text
                    if (plain == null) plain = text
                }
            } catch (e: Exception) {
                // the next extension may still have them
            }
        }
        return plain
    }

    /** Redirects are not followed: they could lead to a host the user never agreed to. */
    private fun fetch(url: String): String? {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("User-Agent", "Graxify/${BuildConfig.VERSION_NAME} (Android; +$ProjectUrl)")
            if (connection.responseCode != 200) return null
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            connection.inputStream.use { input ->
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    out.write(buffer, 0, count)
                    if (out.size() > 1024 * 1024) throw IOException("The reply is too large")
                }
            }
            return out.toString("UTF-8")
        } finally {
            connection.disconnect()
        }
    }
}

/** Settings → Lyrics: the installed lyrics extensions, and adding one after its permissions were shown. */
@Composable
fun ExtensionSettings(state: AppState) {
    val context = LocalContext.current
    val registry = remember(context) { ExtensionRegistry(context) }
    var items by remember { mutableStateOf(registry.list()) }
    var asking by remember { mutableStateOf<LyricsExtension?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            val bytes = context.contentResolver.openInputStream(uri)!!.use { input ->
                val buffer = ByteArray(LyricsExtension.MAX_MANIFEST + 1)
                var size = 0
                while (size < buffer.size) {
                    val count = input.read(buffer, size, buffer.size - size)
                    if (count < 0) break
                    size += count
                }
                buffer.copyOf(size)
            }
            asking = LyricsExtension.parse(bytes.toString(Charsets.UTF_8))
        } catch (e: Exception) {
            state.toast(state.t("extInvalid").format(e.message ?: ""))
        }
    }
    SettingRow(tr("extTitle"), tr("extHint"), trailing = {
        OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }) { Text(tr("extAdd"), color = GxText) }
    })
    for (extension in items) {
        SettingRow(extension.name, extension.version + " · " + extension.hosts.joinToString(", "), trailing = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { registry.remove(extension.id); items = registry.list() }) { Text(tr("extRemove"), color = GxMuted) }
                Switch(
                    checked = extension.enabled,
                    onCheckedChange = { registry.enable(extension.id, it); items = registry.list() },
                    colors = SwitchDefaults.colors(checkedTrackColor = GxLime, checkedThumbColor = GxOnLime),
                )
            }
        })
    }
    asking?.let { extension ->
        AlertDialog(
            onDismissRequest = { asking = null },
            title = { Text(trf("extAsk", extension.name)) },
            text = {
                Text(
                    listOf(extension.description, extension.author, trf("extAskText", extension.hosts.joinToString("\n")))
                        .filter { it.isNotEmpty() }.joinToString("\n\n"),
                )
            },
            confirmButton = {
                TextButton(onClick = { registry.install(extension); items = registry.list(); asking = null }) { Text(tr("extAdd")) }
            },
            dismissButton = { TextButton(onClick = { asking = null }) { Text(tr("cancel")) } },
        )
    }
}
