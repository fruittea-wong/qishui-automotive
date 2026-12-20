package org.qishuicar;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.view.KeyEvent;

/**
 * Receives standard Android ACTION_MEDIA_BUTTON broadcasts from car head units,
 * steering-wheel controls, and Bluetooth headsets.
 */
public final class MediaButtonReceiver extends BroadcastReceiver {
    @Override @SuppressWarnings("deprecation")
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_MEDIA_BUTTON.equals(intent.getAction())) return;
        KeyEvent event = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
        if (event == null || event.getAction() != KeyEvent.ACTION_DOWN || event.getRepeatCount() > 0) return;
        String action = mapKey(event.getKeyCode());
        if (action == null) {
            AppLog.i("media", "unhandled button key=" + event.getKeyCode());
            return;
        }
        AppLog.i("media", "button key=" + event.getKeyCode() + " action=" + action);
        Intent cmd = new Intent(context, CarPlayback.class).setAction(action);
        boolean startsPlayback = "toggle".equals(action) || "play".equals(action)
                || "next".equals(action) || "previous".equals(action);
        try {
            if (Build.VERSION.SDK_INT >= 26 && startsPlayback) {
                cmd.putExtra("fgs", true);
                context.startForegroundService(cmd);
            } else {
                context.startService(cmd);
            }
        } catch (RuntimeException blocked) {
            AppLog.w("media", "button dispatch err=" + blocked.getClass().getSimpleName());
        }
    }

    static String mapKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_MEDIA_NEXT: return "next";
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS: return "previous";
            case KeyEvent.KEYCODE_MEDIA_PLAY: return "play";
            case KeyEvent.KEYCODE_MEDIA_PAUSE: return "pause";
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_HEADSETHOOK: return "toggle";
            case KeyEvent.KEYCODE_MEDIA_STOP: return "stop";
            default: return null;
        }
    }
}
