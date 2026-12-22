package io.github.feignaine.graxear

import android.app.Activity
import android.content.ContentValues
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File

/**
 * Debug-only harness: runs the story composer against two content URIs so the pipeline can be
 * tested on a device without clicking through the player and the file picker.
 * Not included in release builds (see src/debug/AndroidManifest.xml).
 */
class StoryVideoTestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val song = intent.getStringExtra("song") ?: return finish()
        val video = intent.getStringExtra("video") ?: return finish()
        val output = File(cacheDir, "test-output.mp4")
        Log.i("StoryTest", "start song=$song video=$video out=${output.absolutePath}")
        Thread {
            try {
                StoryVideo.compose(
                    context = applicationContext,
                    songUri = Uri.parse(song),
                    backgroundUri = Uri.parse(video),
                    output = output,
                    maxDurationMs = 60_000L,
                ) { p -> Log.i("StoryTest", "progress ${(p * 100).toInt()}%") }

                // Publish to the Pictures folder the app uses in production.
                val saved = saveStoryToGallery(applicationContext, output, "story-test.mp4")
                Log.i("StoryTest", "OK bytes=${output.length()} uri=$saved")
            } catch (t: Throwable) {
                Log.e("StoryTest", "FAIL ${t.message}", t)
            }
            finish()
        }.start()
    }
}