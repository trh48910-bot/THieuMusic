package com.monoplay.app;

import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Starts a random song when Bluetooth audio connects, even if the app was closed. */
public class BtReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (!"android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED".equals(intent.getAction())) return;
        if (intent.getIntExtra(BluetoothProfile.EXTRA_STATE, 0) != BluetoothProfile.STATE_CONNECTED) return;
        if (!Settings.prefs(context).getBoolean("bt_auto", true)) return;
        try {
            context.startForegroundService(new Intent(context, PlaybackService.class)
                    .setAction(PlaybackService.ACTION_RANDOM));
        } catch (Exception e) {
            android.util.Log.w("HieuMusic", "Bluetooth autoplay blocked", e);
        }
    }
}
