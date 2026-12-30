package io.github.feignaine.fakecall;

import android.app.Activity;
import android.appwidget.AppWidgetHost;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;

/** Test helper: takes the sound like a call in Discord or WhatsApp ("call", "call-transient") or like a video app ("video"),
 *  or shows Graxify's widget like a home screen does ("widget"; needs "appwidget grantbind" first). */
public class Main extends Activity {
    private AudioManager audio;
    private AudioFocusRequest focus;
    private AudioTrack track;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        audio = getSystemService(AudioManager.class);
        handle(getIntent());
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handle(intent);
    }

    private void handle(Intent intent) {
        String what = intent.getStringExtra("do");
        if ("widget".equals(what)) { showWidget(); return; }
        stop();
        if (what == null || what.equals("end")) return;
        boolean call = what.startsWith("call");
        AudioAttributes attributes = new AudioAttributes.Builder()
            .setUsage(call ? AudioAttributes.USAGE_VOICE_COMMUNICATION : AudioAttributes.USAGE_MEDIA)
            .setContentType(call ? AudioAttributes.CONTENT_TYPE_SPEECH : AudioAttributes.CONTENT_TYPE_MOVIE).build();
        focus = new AudioFocusRequest.Builder(what.equals("call-transient") ? AudioManager.AUDIOFOCUS_GAIN_TRANSIENT : AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attributes).setOnAudioFocusChangeListener(change -> { }).build();
        audio.requestAudioFocus(focus);
        if (call) audio.setMode(AudioManager.MODE_IN_COMMUNICATION);
        // Silence on a loop: Android ends the call mode of an app that plays and records nothing.
        short[] silence = new short[16000];
        track = new AudioTrack.Builder().setAudioAttributes(attributes)
            .setAudioFormat(new AudioFormat.Builder().setSampleRate(16000).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(silence.length * 2).build();
        track.write(silence, 0, silence.length);
        track.setLoopPoints(0, silence.length, -1);
        track.play();
    }

    private void showWidget() {
        AppWidgetManager manager = AppWidgetManager.getInstance(this);
        AppWidgetHost host = new AppWidgetHost(getApplicationContext(), 1);
        int id = host.allocateAppWidgetId();
        String app = "io.github.feignaine.graxear";
        if (!manager.bindAppWidgetIdIfAllowed(id, new ComponentName(app, app + ".NowPlayingWidget"))) throw new IllegalStateException("not allowed to bind");
        host.startListening();
        View view = host.createView(getApplicationContext(), id, manager.getAppWidgetInfo(id));
        float dp = getResources().getDisplayMetrics().density;
        FrameLayout page = new FrameLayout(this);
        page.addView(view, new FrameLayout.LayoutParams((int) (340 * dp), (int) (90 * dp), Gravity.CENTER));
        setContentView(page);
    }

    private void stop() {
        if (track != null) { track.stop(); track.release(); track = null; }
        if (focus != null) { audio.abandonAudioFocusRequest(focus); focus = null; }
        audio.setMode(AudioManager.MODE_NORMAL);
    }
}
