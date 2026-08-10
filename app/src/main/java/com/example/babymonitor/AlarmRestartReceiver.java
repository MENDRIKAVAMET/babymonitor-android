package com.example.babymonitor;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import androidx.core.content.ContextCompat;

// Recu dans le PROCESSUS GARDIEN (:guardian). Pendant la diffusion d'une alarme
// exacte, l'app beneficie d'une exemption temporaire autorisant le demarrage
// d'un service en avant-plan (Android 12+) : c'est par ici que passent les
// relances quand le demarrage direct est bloque.
public class AlarmRestartReceiver extends BroadcastReceiver {

    private static final String TAG = "BabyMonitor";

    @Override
    public void onReceive(Context context, Intent intent) {
        Intent target = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                ? intent.getParcelableExtra("target", Intent.class)
                : intent.getParcelableExtra("target");
        if (target == null) return;
        try {
            ContextCompat.startForegroundService(context, target);
            Log.i(TAG, "Relance via alarme OK");
        } catch (Exception e) {
            Log.w(TAG, "Relance via alarme impossible : " + e.getMessage());
        }
    }
}
