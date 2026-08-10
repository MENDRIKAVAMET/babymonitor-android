package com.example.babymonitor;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import androidx.core.content.ContextCompat;

// Demarre un service en avant-plan depuis n'importe quel contexte (service,
// receiver...). Sur Android 12+, le demarrage d'un service en avant-plan depuis
// l'arriere-plan est restreint (ForegroundServiceStartNotAllowedException) :
// on retombe alors sur une alarme exacte, dont la diffusion donne a l'app une
// exemption temporaire pour lancer un service en avant-plan.
final class ServiceRestarter {

    private static final String TAG = "BabyMonitor";
    private static final int ALARM_REQUEST_CODE = 1;

    private ServiceRestarter() {
    }

    static void startForegroundServiceSafely(Context context, Intent target) {
        try {
            ContextCompat.startForegroundService(context, target);
        } catch (Exception e) {
            Log.w(TAG, "Demarrage direct bloque, repli sur alarme : " + e.getMessage());
            scheduleAlarmRestart(context, target);
        }
    }

    private static void scheduleAlarmRestart(Context context, Intent target) {
        Intent broadcast = new Intent(context, AlarmRestartReceiver.class);
        broadcast.putExtra("target", target);
        PendingIntent pi = PendingIntent.getBroadcast(context, ALARM_REQUEST_CODE, broadcast,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        long at = System.currentTimeMillis() + 1000;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // Android 12+ : seule une alarme EXACTE octroie, a sa diffusion,
                // l'exemption temporaire autorisant le demarrage d'un service en
                // avant-plan depuis l'arriere-plan. La permission
                // SCHEDULE_EXACT_ALARM est accordee par defaut sur 12/13, mais
                // refusee par defaut sur Android 14+ : sans elle, une alarme
                // exacte lancerait une SecurityException. On retombe alors sur
                // une alarme inexacte (peut etre retardee) : elle ne donne PAS
                // l'exemption de demarrage, mais c'est un dernier filet (le
                // gardien etant lui-meme en avant-plan, la relance directe
                // fonctionne dans le cas normal).
                if (am.canScheduleExactAlarms()) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
                } else {
                    Log.w(TAG, "Permission SCHEDULE_EXACT_ALARM absente : repli sur alarme inexacte");
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                // Pre-12 : aucune permission requise. setExactAndAllowWhileIdle
                // fonctionne aussi en mode veille.
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            } else {
                am.setExact(AlarmManager.RTC_WAKEUP, at, pi);
            }
        } catch (Exception e) {
            Log.w(TAG, "Alarme de relance impossible : " + e.getMessage());
        }
    }
}
