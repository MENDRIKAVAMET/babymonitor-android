package com.example.babymonitor;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

// Service gardien (watchdog) : il tourne dans un PROCESSUS SEPARE
// (android:process=":guardian") pour survivre a la mort du processus principal.
// Les deux services s'echangent des fichiers d'horodatage (heartbeats) et se
// relancent mutuellement s'ils detectent l'autre muet. C'est la defense
// supplementaire contre les tueurs de processus agressifs (EMUI/Huawei,
// MIUI/Xiaomi...) : si le processus principal est tue, le gardien le relance en
// surveillance audio seule (la capture d'ecran, elle, ne peut pas reprendre
// sans un nouveau consentement : une alerte invite alors a rouvrir l'app).
public class WatchdogGuardianService extends Service {

    private static final String TAG = "BabyMonitor";
    private static final String CHANNEL_ID = "babymonitor_guardian";
    private static final int NOTIFICATION_ID = 4;

    // Fichiers d'horodatage echange entre les deux processus (memes fichiers,
    // le dossier de donnees de l'app est partage par tous ses processus).
    public static final String HB_MAIN = "hb_main";
    public static final String HB_GUARDIAN = "hb_guardian";

    private static final long HEARTBEAT_INTERVAL_MS = 4_000;
    // Si le service surveille n'ecrit plus son heartbeat depuis plus longtemps
    // que ce seuil, il est considere mort et relance.
    private static final long STALE_THRESHOLD_MS = 15_000;
    // Au maximum une relance toutes les 30s : evite toute boucle de relance si
    // le service principal crashe en boucle (le systeme applique lui-meme un
    // backoff sur START_STICKY).
    private static final long RESTART_RATE_LIMIT_MS = 30_000;

    private HandlerThread thread;
    private Handler handler;
    private volatile boolean running = true;

    private static volatile long lastGuardianRestartTs = 0;
    private long lastMainRestartTs = 0;

    // Demarre le gardien (repli sur alarme si le demarrage direct est bloque).
    public static void start(Context context) {
        ServiceRestarter.startForegroundServiceSafely(context,
                new Intent(context, WatchdogGuardianService.class));
    }

    // Ecrit l'horodatage "je suis vivant" du processus appelant. Ecriture
    // ATOMIQUE (fichier tmp puis rename) : l'autre processus ne peut jamais
    // lire un fichier tronque a mi-ecriture (le FileOutputStream tronque puis
    // ecrit), ce qui eviterait une fausse detection de mort et une relance
    // inutile. RenameTo est atomique sur le meme systeme de fichiers.
    public static void touchHeartbeat(Context context, String name) {
        try {
            File dir = context.getFilesDir();
            byte[] stamp = Long.toString(System.currentTimeMillis()).getBytes(StandardCharsets.UTF_8);
            File tmp = new File(dir, name + ".tmp");
            FileOutputStream fos = new FileOutputStream(tmp);
            fos.write(stamp);
            fos.close();
            if (!tmp.renameTo(new File(dir, name))) {
                // Rename impossible (rare) : ecriture directe en dernier
                // recours. Une lecture partielle est possible, mais sans
                // gravite : la relance est limitee a 30s et idempotente.
                FileOutputStream direct = new FileOutputStream(new File(dir, name));
                direct.write(stamp);
                direct.close();
                if (!tmp.delete()) {
                    Log.w(TAG, "Nettoyage heartbeat temporaire impossible");
                }
            }
        } catch (IOException e) {
            // best effort : un echec d'ecriture ne doit jamais faire crasher.
        }
    }

    private static long lastHeartbeat(Context context, String name) {
        File file = new File(context.getFilesDir(), name);
        if (!file.exists()) return 0;
        try {
            FileInputStream fis = new FileInputStream(file);
            byte[] buf = new byte[32];
            int n = fis.read(buf);
            fis.close();
            return Long.parseLong(new String(buf, 0, Math.max(n, 0), StandardCharsets.UTF_8).trim());
        } catch (Exception e) {
            return 0;
        }
    }

    // Appele par le service PRINCIPAL : relance le gardien s'il est muet.
    public static void checkGuardianAlive(Context context) {
        if (System.currentTimeMillis() - lastHeartbeat(context, HB_GUARDIAN) < STALE_THRESHOLD_MS) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastGuardianRestartTs < RESTART_RATE_LIMIT_MS) return;
        lastGuardianRestartTs = now;
        Log.w(TAG, "Gardien muet : relance du gardien");
        start(context);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        startForeground(NOTIFICATION_ID, buildNotification());
        thread = new HandlerThread("WatchdogGuardian");
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(guardianLoop);
    }

    // Boucle du gardien : heartbeat + verrouillage du service principal.
    private final Runnable guardianLoop = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            try {
                touchHeartbeat(WatchdogGuardianService.this, HB_GUARDIAN);
                checkMainService();
            } catch (RuntimeException e) {
                // Une erreur ponctuelle ne doit jamais tuer le gardien.
                Log.e(TAG, "Erreur cycle gardien (on continue)", e);
            }
            handler.postDelayed(this, HEARTBEAT_INTERVAL_MS);
        }
    };

    private void checkMainService() {
        // On ne relance la surveillance que si l'app a deja ete lancee par
        // l'utilisateur (sinon on creerait une surveillance jamais demandee).
        if (!ScreenCaptureService.isAppConfigured(this)) return;
        if (System.currentTimeMillis() - lastHeartbeat(this, HB_MAIN) < STALE_THRESHOLD_MS) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastMainRestartTs < RESTART_RATE_LIMIT_MS) return;
        lastMainRestartTs = now;
        Log.w(TAG, "Service principal muet : relance en surveillance audio seule");
        // Mode audio seul : la capture d'ecran ne peut pas reprendre sans un
        // nouveau consentement (le jeton MediaProjection meurt avec le processus).
        Intent restart = new Intent(this, ScreenCaptureService.class);
        restart.putExtra(ScreenCaptureService.EXTRA_AUDIO_ONLY, true);
        ServiceRestarter.startForegroundServiceSafely(this, restart);
    }

    private Notification buildNotification() {
        Intent launchIntent = new Intent(this, MainActivity.class);
        PendingIntent pendingIntent = PendingIntent.getActivity(
                this, 0, launchIntent, PendingIntent.FLAG_IMMUTABLE);
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("BabyMonitor - protection active")
                .setContentText("Relance automatique de la surveillance si le service s'arrete")
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .build();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "BabyMonitor - protection",
                NotificationManager.IMPORTANCE_MIN
        );
        channel.setDescription("Gardien de la surveillance (relance automatique)");
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.createNotificationChannel(channel);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Deja en cours (relance) : on ne re-cree pas la boucle (elle vit dans onCreate).
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        running = false;
        if (handler != null) {
            handler.removeCallbacks(guardianLoop);
        }
        if (thread != null) {
            thread.quitSafely();
        }
        super.onDestroy();
    }
}
