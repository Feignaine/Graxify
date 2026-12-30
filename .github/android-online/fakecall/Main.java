package io.github.feignaine.fakecall;

import android.app.Activity;
import android.appwidget.AppWidgetHost;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Intent;
import android.media.browse.MediaBrowser;
import android.media.session.MediaController;
import android.net.Uri;
import android.service.notification.NotificationListenerService;
import android.util.Log;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
 *  or shows Graxify's widget like a home screen does ("widget"; needs "appwidget grantbind" first),
 *  or reads and plays Graxify's library like Android Auto does ("car", "car-play", "car-say"; results in the log under CAR). */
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
        if ("car".equals(what)) { openCar(); return; }
        if ("car-play".equals(what)) { controls().playFromMediaId(songs.get(intent.getStringExtra("text")), null); return; }
        if ("car-say".equals(what)) { controls().playFromSearch(intent.getStringExtra("text"), null); return; }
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

    /** Apps with notification access may control media; the test turns it on for this one. */
    public static class Listener extends NotificationListenerService { }

    private MediaBrowser car;
    private final Map<String, String> songs = new HashMap<>();
    private final ArrayDeque<String> pages = new ArrayDeque<>();

    private MediaController.TransportControls controls() {
        return new MediaController(this, car.getSessionToken()).getTransportControls();
    }

    private void openCar() {
        car = new MediaBrowser(this, new ComponentName("io.github.feignaine.graxear", "io.github.feignaine.graxear.PlaybackService"),
            new MediaBrowser.ConnectionCallback() {
                @Override public void onConnected() { pages.add(car.getRoot()); nextPage(); }
                @Override public void onConnectionFailed() { Log.i("CAR", "refused"); }
            }, null);
        car.connect();
    }

    private void nextPage() {
        String page = pages.poll();
        if (page == null) { Log.i("CAR", "done"); return; }
        car.subscribe(page, new MediaBrowser.SubscriptionCallback() {
            private boolean seen;
            @Override public void onChildrenLoaded(String id, List<MediaBrowser.MediaItem> items) {
                if (seen) return;
                seen = true;
                StringBuilder names = new StringBuilder();
                Uri picture = null;
                for (MediaBrowser.MediaItem item : items) {
                    String title = String.valueOf(item.getDescription().getTitle());
                    names.append(title).append("; ");
                    if (picture == null) picture = item.getDescription().getIconUri();
                    if (item.isPlayable() && (item.getMediaId().startsWith("car|album:") || !songs.containsKey(title))) songs.put(title, item.getMediaId());
                    if (item.isBrowsable() && !item.getMediaId().startsWith("radio-")) pages.add(item.getMediaId());
                }
                Log.i("CAR", "page=" + id + " items=" + names);
                final Uri open = picture;
                if (open != null) new Thread(() -> {
                    try (InputStream in = getContentResolver().openInputStream(open)) {
                        Log.i("CAR", "picture of " + id + ": " + in.readAllBytes().length + " bytes from " + open.getScheme());
                    } catch (Exception e) { Log.i("CAR", "no picture for " + id + ": " + e); }
                }).start();
                nextPage();
            }
            @Override public void onError(String id) { Log.i("CAR", "error page=" + id); nextPage(); }
        });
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
