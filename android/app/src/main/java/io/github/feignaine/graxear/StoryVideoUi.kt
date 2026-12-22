package io.github.feignaine.graxear

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** The "Story video" dialog: pick a background video, make the MP4, save it and share it. */
@Composable
fun StoryVideoDialog(
    song: Song,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var videoUri by remember { mutableStateOf<Uri?>(null) }
    var videoName by remember { mutableStateOf("") }
    var videoDurationMs by remember { mutableLongStateOf(0L) }
    var exporting by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var error by remember { mutableStateOf<String?>(null) }
    var doneUri by remember { mutableStateOf<Uri?>(null) }
    val errorText = tr("storyError")

    val pickVideo = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                videoUri = uri
                videoName = displayName(context, uri)
                videoDurationMs = duration(context, uri) ?: 0L
            }
        }
    }

    val local = song.local
    val canCreate = local && videoUri != null && !exporting && doneUri == null

    AlertDialog(
        onDismissRequest = { if (!exporting) onDismiss() },
        title = { Text(tr("storyVideo")) },
        text = {
            Column(Modifier.fillMaxWidth()) {
                Text(tr("storyVideoHint"), color = GxMuted, fontSize = 13.sp)
                Spacer(Modifier.height(14.dp))
                if (!local) {
                    Text(tr("storyNeedLocal"), color = Color(0xFFFFB4A2), fontSize = 13.sp)
                    Spacer(Modifier.height(8.dp))
                }
                if (videoUri == null) {
                    Button(
                        onClick = { pickVideo.launch(arrayOf("video/*")) },
                        enabled = local,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(tr("chooseBackground")) }
                } else {
                    Text(trf("backgroundChosen", videoName), color = GxText, fontSize = 13.sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (videoDurationMs > 0) {
                        Text(trf("storyDuration", formatTime(videoDurationMs.coerceAtMost(60_000L))),
                            color = GxMuted, fontSize = 12.sp)
                    }
                    Spacer(Modifier.height(8.dp))
                    TextButton(
                        onClick = {
                            videoUri = null
                            videoName = ""
                            videoDurationMs = 0
                        },
                        enabled = !exporting,
                    ) { Text(tr("changeBackground")) }
                }
                Spacer(Modifier.height(12.dp))
                if (exporting) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Spacer(Modifier.height(6.dp))
                    Text(trf("storyExporting", (progress * 100).toInt()), color = GxMuted, fontSize = 12.sp)
                }
                error?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, color = Color(0xFFFFB4A2), fontSize = 12.sp)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = canCreate,
                onClick = {
                    exporting = true
                    error = null
                    scope.launch {
                        try {
                            val outDuration = minOf(
                                song.durationMs,
                                if (videoDurationMs > 0) videoDurationMs else Long.MAX_VALUE,
                                60_000L,
                            )
                            if (outDuration <= 0) throw Exception("The song or video has no length.")
                            val folder = File(context.cacheDir, "story").apply { mkdirs() }
                            val output = File(folder, "story-${System.currentTimeMillis()}.mp4")
                            StoryVideo.compose(
                                context = context,
                                songUri = song.uri,
                                backgroundUri = videoUri!!,
                                output = output,
                                maxDurationMs = outDuration,
                            ) { value -> progress = value }
                            val saved = try {
                                saveStoryToGallery(
                                    context,
                                    output,
                                    "Graxify-Story-${System.currentTimeMillis()}.mp4",
                                )
                            } catch (e: Exception) {
                                // Older phones without the write permission: keep it in the app's
                                // cache and share that, instead of losing the finished video.
                                val folder = File(context.cacheDir, "story").apply { mkdirs() }
                                val copy = File(folder, output.name)
                                output.copyTo(copy, overwrite = true)
                                FileProvider.getUriForFile(context, context.packageName + ".share", copy)
                            }
                            doneUri = saved
                            exporting = false
                        } catch (e: Exception) {
                            exporting = false
                            error = e.message ?: errorText
                        }
                    }
                },
            ) { Text(tr("storyCreate")) }
        },
        dismissButton = {
            TextButton(onClick = { if (!exporting) onDismiss() }, enabled = !exporting) { Text(tr("cancel")) }
        },
    )

    val result = doneUri
    if (result != null) {
        AlertDialog(
            onDismissRequest = {
                doneUri = null
                onDismiss()
            },
            title = { Text(tr("storySaved")) },
            text = { Text(tr("storySavedHint")) },
            confirmButton = {
                TextButton(onClick = {
                    shareVideo(context, result)
                    doneUri = null
                    onDismiss()
                }) { Text(tr("storyShare")) }
            },
            dismissButton = {
                TextButton(onClick = { doneUri = null }) { Text(tr("storyClose")) }
            },
        )
    }
}

private suspend fun displayName(context: Context, uri: Uri): String = withContext(Dispatchers.IO) {
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) ?: uri.lastPathSegment ?: ""
                else uri.lastPathSegment ?: ""
            } ?: uri.lastPathSegment ?: ""
    }.getOrDefault(uri.lastPathSegment ?: "video")
}

private suspend fun duration(context: Context, uri: Uri): Long? = withContext(Dispatchers.IO) {
    runCatching {
        val retriever = MediaMetadataRetriever()
        retriever.setDataSource(context, uri)
        val value = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        retriever.release()
        value
    }.getOrNull()
}