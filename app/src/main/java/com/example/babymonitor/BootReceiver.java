package com.example.babymonitor;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;
import androidx.core.app.NotificationCompat;

public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "BabyMonitor";
    private static final String CHANNEL_ID = "babymonitor_relaunch";
    private static final int NOTIFICATION_ID = 2;

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }

        // Anti-deconnexion : si l'app a deja ete lancee au moins une fois, on
        // rétablit la liaison automatiquement apres un redemarrage du telephone
        // (BOOT_COMPLETED) ou une mise a jour de l'app (MY_PACKAGE_REPLACED),
        // sans ouvrir l'app. Le service repart en mode audio seul (la permission
        // micro persiste a travers les redemarrages) ; la capture d'ecran, elle,
        // ne peut pas reprendre sans l'accord de l'utilisateur.
        if (ScreenCaptureService.isAppConfigured(context)) {
            try {
                ScreenCaptureService.startAudioOnlyService(context);
                Log.i(TAG, "Surveillance relancee automatiquement (" + action + ")");
                return;
            } catch (Exception e) {
                // Sur Android 14+, le demarrage d'un service avant-plan de type
                // micro depuis l'arriere-plan peut etre bloque (et Android 15
                // l'interdit explicitement). On retombe alors sur la notification
                // qui invite a relancer le launcher.
                Log.w(TAG, "Auto-demarrage bloque : " + e.getMessage());
            }
        }

        // Mode complet (ou premier demarrage) : ne pas lancer l'activite
        // directement. Sur Android 10+, le systeme bloque souvent les demarrages
        // d'activite en arriere-plan, donc le dialogue de capture ne s'afficherait
        // jamais apres un redemarrage. A la place, on affiche une notification qui
        // invite a relancer le launcher.
        createChannel(context);

        Intent launchIntent = new Intent(context, MainActivity.class);
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pendingIntent = PendingIntent.getActivity(
                context, 0, launchIntent, PendingIntent.FLAG_IMMUTABLE);

        String text = context.getString(R.string.boot_notification_text);

        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_info_details)
                .setContentTitle("BabyMonitor")
                .setContentText(text)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC);

        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.notify(NOTIFICATION_ID, builder.build());
        }
    }

    private void createChannel(Context context) {
        // Android < 8 (API 26) n'a pas de canaux de notification : la classe
        // NotificationChannel n'existe pas sur ces versions.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "Relance BabyMonitor",
                NotificationManager.IMPORTANCE_HIGH
        );
        channel.setDescription("Invitation a relancer le launcher apres un redemarrage");
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.createNotificationChannel(channel);
        }
    }
}
