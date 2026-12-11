package com.shilapi.xcertplay.transport;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.util.Log;
import android.view.KeyEvent;
import android.widget.Toast;
import com.shilapi.xcertplay.media.H52Runtime;
import com.shilapi.xcertplay.orchestration.CarPlayController;
import java.util.HashMap;
import java.util.Map;

public final class Ss11Controls {
    private static final int DEFAULT_SCALE = 10;
    private static final String SCALE = "display_scale_tenths";
    private static final String FULL_PANEL = "ss11_display_scale_full_panel";
    private static final Map<Activity, BroadcastReceiver> RECEIVERS =
            new HashMap<Activity, BroadcastReceiver>();

    private Ss11Controls() {}

    /**
     * The reference capture for this head unit is a 1920x720 (8:3) surface at 160 dpi with no
     * status or navigation bar, so the projection has to use the whole panel and map touch over
     * the same bounds. Anything below 10 leaves letterboxing around the stream.
     */
    public static synchronized int displayScale(SharedPreferences preferences) {
        if (!preferences.getBoolean(FULL_PANEL, false)) {
            preferences.edit().putInt(SCALE, DEFAULT_SCALE).putBoolean(FULL_PANEL, true).apply();
            return DEFAULT_SCALE;
        }
        int scale = preferences.getInt(SCALE, DEFAULT_SCALE);
        return scale > 0 && scale <= 10 ? scale : DEFAULT_SCALE;
    }

    public static void onResume(final Activity activity, final CarPlayController controller) {
        if (!H52Runtime.isSs11() || controller == null || RECEIVERS.containsKey(activity)) return;
        activity.setVolumeControlStream(AudioManager.STREAM_MUSIC);
        AudioManager audio = (AudioManager) activity.getSystemService(Context.AUDIO_SERVICE);
        if (audio != null && audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0) {
            Toast.makeText(activity, "车机媒体音量为 0，可用音量键调高。", Toast.LENGTH_LONG).show();
        }

        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                KeyEvent event = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                if (event == null || event.getAction() != KeyEvent.ACTION_DOWN || event.getRepeatCount() != 0) return;
                final int button;
                if (event.getKeyCode() == KeyEvent.KEYCODE_MEDIA_NEXT) {
                    button = 4;
                } else if (event.getKeyCode() == KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
                    button = 5;
                } else {
                    return;
                }
                if (controller.sendMediaButton(button)) {
                    Log.i("DiPlay-SS11", "Forwarded media key " + KeyEvent.keyCodeToString(event.getKeyCode()));
                    if (isOrderedBroadcast()) abortBroadcast();
                }
            }
        };
        IntentFilter filter = new IntentFilter(Intent.ACTION_MEDIA_BUTTON);
        filter.setPriority(100);
        activity.registerReceiver(receiver, filter, "android.permission.INJECT_EVENTS", null);
        RECEIVERS.put(activity, receiver);
    }

    public static void onPause(Activity activity) {
        BroadcastReceiver receiver = RECEIVERS.remove(activity);
        if (receiver != null) activity.unregisterReceiver(receiver);
    }
}
