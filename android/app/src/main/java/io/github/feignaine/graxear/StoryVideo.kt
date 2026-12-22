package io.github.feignaine.graxear

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import java.io.File
import java.nio.ByteBuffer

/**
 * Makes an Instagram-ready story video: the chosen background video, with the song's audio on top.
 *
 * The video track is copied as it is, so the background is not re-compressed. The song is decoded
 * to PCM and encoded to AAC, which is the only way to mix a song that may be FLAC/MP3/Opus into an
 * MP4. The result is cut at the shorter of the two (and at 60 seconds, Instagram's story limit).
 *
 * The video is used in its own orientation and aspect. Pick a vertical (9:16) video for a story
 * that fills the screen; Instagram crops or fits anything else when it opens the story.
 */
object StoryVideo {
    private const val TAG = "StoryVideo"
    private const val MAX_STORY_MS = 60_000L

    class StoryException(message: String, cause: Throwable? = null) : Exception(message, cause)

    private class Packet(val data: ByteArray, val info: MediaCodec.BufferInfo)

    /**
     * Combines [backgroundUri] (video) and [songUri] (audio) into [output].
     *
     * @param maxDurationMs hard cap; the actual length is the shorter of the song, the background
     *   video and this value.
     * @param onProgress called with 0..1, mainly for the UI's progress bar.
     */
    fun compose(
        context: Context,
        songUri: Uri,
        backgroundUri: Uri,
        output: File,
        maxDurationMs: Long = MAX_STORY_MS,
        onProgress: (Float) -> Unit = {},
    ) {
        val started = System.currentTimeMillis()
        try {
            output.parentFile?.mkdirs()
            if (output.exists()) output.delete()

            // ───── Background video: find its video track and keep it untouched.
            val background = MediaExtractor()
            background.setDataSource(context, backgroundUri, null)
            var videoTrack = -1
            var foundVideoFormat: MediaFormat? = null
            for (i in 0 until background.trackCount) {
                val format = background.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME)
                if (mime != null && mime.startsWith("video/")) {
                    videoTrack = i
                    foundVideoFormat = format
                    break
                }
            }
            if (videoTrack < 0 || foundVideoFormat == null) throw StoryException("The chosen file has no video.")
            val videoFormat = foundVideoFormat
            val videoMime = videoFormat.getString(MediaFormat.KEY_MIME) ?: throw StoryException("The video has no codec.")
            background.selectTrack(videoTrack)

            val width = videoFormat.getInteger(MediaFormat.KEY_WIDTH)
            val height = videoFormat.getInteger(MediaFormat.KEY_HEIGHT)
            val rotation = if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                videoFormat.getInteger(MediaFormat.KEY_ROTATION)
            } else 0
            val videoDuration = if (videoFormat.containsKey(MediaFormat.KEY_DURATION)) {
                videoFormat.getLong(MediaFormat.KEY_DURATION)
            } else 0L

            // ───── Song: its audio track and length.
            val song = MediaExtractor()
            song.setDataSource(context, songUri, null)
            var audioTrack = -1
            var foundAudioFormat: MediaFormat? = null
            for (i in 0 until song.trackCount) {
                val format = song.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME)
                if (mime != null && mime.startsWith("audio/")) {
                    audioTrack = i
                    foundAudioFormat = format
                    break
                }
            }
            if (audioTrack < 0 || foundAudioFormat == null) throw StoryException("The song has no audio.")
            val audioFormat = foundAudioFormat
            song.selectTrack(audioTrack)

            val songDuration = durationOf(context, songUri) ?: if (audioFormat.containsKey(MediaFormat.KEY_DURATION)) {
                audioFormat.getLong(MediaFormat.KEY_DURATION) / 1000
            } else 0L

            val capUs = maxDurationMs * 1000L
            val outDurationUs = minOf(
                videoDuration.takeIf { it > 0 } ?: Long.MAX_VALUE / 4,
                songDuration.takeIf { it > 0 } ?: Long.MAX_VALUE / 4,
                capUs,
            ).coerceAtMost(capUs)
            if (outDurationUs <= 0) throw StoryException("The song or the video has no length.")

            Log.d(TAG, "composing $width x height rotation=$rotation video=${videoDuration / 1000}ms song=${songDuration / 1000}ms out=${outDurationUs / 1000}ms")

            // ───── AAC encoder for the song, and the muxer that carries the copied video + AAC audio.
            val decoder = MediaCodec.createDecoderByType(audioFormat.getString(MediaFormat.KEY_MIME)!!)
            decoder.configure(audioFormat, null, null, 0)
            decoder.start()
            val decoderFormat = decoder.getOutputFormat()
            val sampleRate = decoderFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = decoderFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            val aacFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
                setInteger(MediaFormat.KEY_CHANNEL_COUNT, channels)
            }
            encoder.configure(aacFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setOrientationHint(rotation)
            val videoOutput = muxer.addTrack(videoFormat)
            val audioOutput = muxer.addTrack(encoder.outputFormat)
            muxer.start()

            val videoBuffer = ByteBuffer.allocateDirect(16 shl 20)
            val info = MediaCodec.BufferInfo()

            // Copy the video samples, stopping at the story length. The bytes are already encoded,
            // so this is a remux and does not cost a video re-encode.
            while (true) {
                videoBuffer.clear()
                val size = background.readSampleData(videoBuffer, 0)
                if (size < 0) break
                val pts = background.sampleTime
                if (pts >= outDurationUs) break
                videoBuffer.position(0)
                videoBuffer.limit(size)
                info.size = size
                info.presentationTimeUs = pts
                info.flags = background.sampleFlags
                info.offset = 0
                muxer.writeSampleData(videoOutput, videoBuffer, info)
                onProgress((pts.toFloat() / outDurationUs).coerceIn(0f, 1f) * 0.55f)
                background.advance()
            }

            // ───── Decode the song, encode AAC, collect the packets, then add them to the muxer.
            val packets = encodeSong(song, audioTrack, decoder, encoder, outDurationUs, sampleRate, channels) { fraction ->
                onProgress(0.55f + fraction * 0.45f)
            }

            for (packet in packets) {
                if (packet.info.presentationTimeUs >= outDurationUs) continue
                val buffer = ByteBuffer.allocateDirect(packet.data.size)
                buffer.put(packet.data)
                buffer.position(0)
                buffer.flip()
                muxer.writeSampleData(audioOutput, buffer, packet.info)
            }

            // Drain the encoder's tail after EOS.
            val eosInfo = MediaCodec.BufferInfo()
            var encoderDone = false
            var guard = 0
            while (!encoderDone && guard++ < 1000) {
                val index = encoder.dequeueOutputBuffer(eosInfo, 5000)
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) continue
                if (index >= 0) {
                    val buffer = encoder.getOutputBuffer(index)!!
                    if (eosInfo.size > 0 && (eosInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        buffer.position(0)
                        buffer.limit(eosInfo.size)
                        muxer.writeSampleData(audioOutput, buffer, eosInfo)
                    }
                    encoder.releaseOutputBuffer(index, false)
                    if (eosInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) encoderDone = true
                }
            }

            muxer.stop()
            muxer.release()
            decoder.release()
            encoder.release()
            background.release()
            song.release()

            if (!output.exists() || output.length() < 1024) throw StoryException("The video came out empty.")
            onProgress(1f)
            Log.d(TAG, "done in ${System.currentTimeMillis() - started} ms, ${output.length()} bytes")
        } catch (t: Throwable) {
            runCatching { output.delete() }
            throw if (t is StoryException) t else StoryException("Could not make the story video: ${t.message}", t)
        }
    }

    /** Decodes [track] from [extractor] and encodes AAC. Returns the packets in time order. */
    private fun encodeSong(
        extractor: MediaExtractor,
        track: Int,
        decoder: MediaCodec,
        encoder: MediaCodec,
        outDurationUs: Long,
        sampleRate: Int,
        channels: Int,
        onProgress: (Float) -> Unit,
    ): List<Packet> {
        val packets = ArrayList<Packet>()
        val input = ByteBuffer.allocateDirect(1 shl 20)
        val info = MediaCodec.BufferInfo()
        var inputEof = false
        var decoderEof = false
        var encoderEof = false
        val deadline = System.currentTimeMillis() + 120_000
        val encInfo = MediaCodec.BufferInfo()

        fun drainEncoder() {
            while (!encoderEof) {
                val outIndex = encoder.dequeueOutputBuffer(encInfo, 10_000)
                if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) return
                if (outIndex >= 0) {
                    val buffer = encoder.getOutputBuffer(outIndex)!!
                    if (encInfo.size > 0 && (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        val copy = ByteArray(encInfo.size)
                        buffer.position(0)
                        buffer.get(copy, 0, encInfo.size)
                        packets += Packet(
                            copy,
                            MediaCodec.BufferInfo().apply {
                                set(0, encInfo.size, encInfo.presentationTimeUs, encInfo.flags)
                            },
                        )
                    }
                    encoder.releaseOutputBuffer(outIndex, false)
                    if (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) encoderEof = true
                }
            }
        }

        while (!decoderEof || !encoderEof) {
            if (System.currentTimeMillis() > deadline) throw StoryException("The song took too long to prepare.")

            if (!inputEof) {
                val inIndex = decoder.dequeueInputBuffer(10_000)
                if (inIndex >= 0) {
                    val buffer = decoder.getInputBuffer(inIndex)!!
                    buffer.clear()
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) {
                        decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputEof = true
                    } else {
                        val pts = extractor.sampleTime
                        if (pts < outDurationUs) {
                            decoder.queueInputBuffer(inIndex, 0, size, pts, 0)
                            extractor.advance()
                        } else {
                            decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEof = true
                        }
                    }
                }
            }

            // Decoder output → encoder input.
            var guard = 0
            while (!decoderEof && guard++ < 200) {
                val outIndex = decoder.dequeueOutputBuffer(info, 10_000)
                if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break
                if (outIndex >= 0) {
                    val buffer = decoder.getOutputBuffer(outIndex)!!
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (info.size > 0) {
                        // An AAC encoder's input buffer can be smaller than one decoder packet
                        // (especially 5.1/48 kHz audio), so feed the PCM in pieces that fit.
                        val pcm = ByteArray(info.size)
                        buffer.position(0)
                        buffer.get(pcm)
                        var offset = 0
                        var pts = info.presentationTimeUs
                        val bytesPerFrame = 2 * channels.coerceAtLeast(1)
                        while (offset < pcm.size) {
                            drainEncoder()
                            if (encoderEof) break
                            val inIndex = encoder.dequeueInputBuffer(10_000)
                            if (inIndex < 0) continue
                            val encoderBuffer = encoder.getInputBuffer(inIndex)!!
                            encoderBuffer.clear()
                            val chunk = minOf(pcm.size - offset, encoderBuffer.capacity())
                            encoderBuffer.put(pcm, offset, chunk)
                            encoderBuffer.position(0)
                            encoder.queueInputBuffer(inIndex, 0, chunk, pts, 0)
                            offset += chunk
                            pts += (chunk / bytesPerFrame) * 1_000_000L / sampleRate
                        }
                    }
                    decoder.releaseOutputBuffer(outIndex, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) decoderEof = true
                }
            }

            // Flush the encoder once the song is fully decoded.
            if (inputEof && decoderEof && !encoderEof) {
                val inIndex = encoder.dequeueInputBuffer(10_000)
                if (inIndex >= 0) {
                    val encoderBuffer = encoder.getInputBuffer(inIndex)!!
                    encoderBuffer.clear()
                    encoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                }
            }

            // Encoder output → packet list.
            guard = 0
            while (!encoderEof && guard++ < 200) {
                val outIndex = encoder.dequeueOutputBuffer(info, 10_000)
                if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break
                if (outIndex >= 0) {
                    val buffer = encoder.getOutputBuffer(outIndex)!!
                    if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        val copy = ByteArray(info.size)
                        buffer.position(0)
                        buffer.get(copy, 0, info.size)
                        packets += Packet(
                            copy,
                            MediaCodec.BufferInfo().apply {
                                set(0, info.size, info.presentationTimeUs, info.flags)
                            },
                        )
                    }
                    encoder.releaseOutputBuffer(outIndex, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) encoderEof = true
                }
            }
        }

        return packets.sortedBy { it.info.presentationTimeUs }
    }

    private fun durationOf(context: Context, uri: Uri): Long? = try {
        val retriever = MediaMetadataRetriever()
        retriever.setDataSource(context, uri)
        val seconds = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toDoubleOrNull()
        retriever.release()
        if (seconds == null || seconds <= 0.0) null else (seconds * 1000).toLong()
    } catch (e: Exception) {
        null
    }
}

fun shareVideo(context: Context, uri: Uri, title: String = "Bagikan video") {
    val send = Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    send.clipData = android.content.ClipData.newRawUri(null, uri)
    try {
        context.startActivity(
            Intent.createChooser(send, title)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .apply { clipData = send.clipData }
        )
    } catch (e: Exception) {
        Toast.makeText(context, e.message ?: e.toString(), Toast.LENGTH_SHORT).show()
    }
}

/** Saves [file] to Pictures/Graxify/Story (or Movies/Graxify/Story on older phones). */
fun saveStoryToGallery(context: Context, file: File, name: String): Uri {
    val resolver = context.contentResolver
    if (Build.VERSION.SDK_INT >= 29) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Graxify/Story")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw Exception("Could not create the story file.")
        val out = resolver.openOutputStream(uri) ?: throw Exception("Could not open the story file for writing.")
        out.use { file.inputStream().copyTo(it) }
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return uri
    }
    val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "Graxify/Story")
    dir.mkdirs()
    val destination = File(dir, name)
    file.copyTo(destination, overwrite = true)
    return Uri.fromFile(destination)
}