package com.example.babymonitor;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;
import androidx.core.app.NotificationCompat;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ScreenCaptureService extends Service {

    private static final String TAG = "BabyMonitor";
    private static final String CHANNEL_ID = "babymonitor_channel";

    private static final String SERVER_BASE_URL = "https://babymonitor-server.onrender.com/api";
    private static final String SERVER_COMMAND_URL = SERVER_BASE_URL + "/command";
    private static final String SERVER_UPLOAD_URL  = SERVER_BASE_URL + "/upload";
    private static final String SERVER_REGISTER_URL = SERVER_BASE_URL + "/register";

    // Frequence de capture par defaut (1 photo / 4s). Configurable depuis la
    // page web : le serveur la renvoie dans la reponse de GET /api/command, et
    // l'envoyeur dedie met a jour captureIntervalMs en consequence.
    private static final long DEFAULT_CAPTURE_INTERVAL_MS = 4_000;
    private static final long MIN_CAPTURE_INTERVAL_MS = 1_000;
    private static final long MAX_CAPTURE_INTERVAL_MS = 60_000;

    // Extrait l'intervalle (en secondes) de la reponse JSON du serveur.
    private static final Pattern JSON_INTERVAL = Pattern.compile("\"interval\"\\s*:\\s*(\\d+)");

    // Chaque photo est envoyee immediatement apres sa capture (1 photo / 4s) :
    // la galerie web se met a jour en continu. L'ancien systeme (1 photo / 10s
    // envoyee par lot de 10) donnait l'impression que le rythme n'etait pas
    // respecte : rien pendant ~100s, puis un paquet de photos d'un coup.
    private static final int MAX_PENDING_IMAGES = 30;

    // En cas d'echec d'envoi (cold start du serveur Render), on reessaie au cycle
    // suivant, sans depasser cette limite memoire (on conserve alors les images
    // les plus recentes).

    // Rythme de base de l'envoyeur dedie (thread separe).
    private static final long SEND_POLL_DELAY_MS = 500;

    // L'envoyeur interroge la commande serveur 1 fois sur 4 cycles (~2s).
    private static final int COMMAND_POLL_EVERY_N_TICKS = 4;

    // L'envoyeur re-enregistre l'appareil 1 fois sur 64 cycles (~32s) pour
    // rester visible dans la liste web (utile apres un redemarrage du serveur).
    private static final int REGISTER_EVERY_N_TICKS = 64;

    private static final int CAP_WIDTH  = 720;
    private static final int CAP_HEIGHT = 1280;
    private static final int CAP_DPI    = 320;

    // Qualite JPEG des captures : plus basse = fichiers plus legers (moins de
    // data envoyee, batterie economisee a la compression et au transfert).
    // 40 est un bon compromis lisibilite/poids pour de la surveillance ; on
    // peut descendre a 30 pour economiser encore plus, ou remonter si l'image
    // semble trop degradee sur la page web.
    private static final int JPEG_QUALITY = 40;

    private MediaProjection mediaProjection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private Handler backgroundHandler;
    private ExecutorService captureExecutor;
    private ExecutorService senderExecutor;
    private volatile boolean isRunning = true;
    private String deviceId;

    // Images capturees en attente d'envoi (+ leur heure de capture, pour afficher
    // la vraie heure sur le web). Protegees par pendingLock : la boucle de capture
    // les ajoute, l'envoyeur dedie les retire et les envoie.
    private final Object pendingLock = new Object();
    private final List<byte[]> pendingImages = new ArrayList<>();
    private final List<Long> pendingCaptureTimes = new ArrayList<>();

    // Derniere commande connue du serveur. Si le serveur est injoignable (cold
    // start de Render, reseau instable...), on conserve ce comportement pour ne
    // pas interrompre la surveillance : sans cela, des cycles entiers de capture
    // etaient sautes (photos manquantes).
    private volatile boolean lastKnownCapture = false;

    // Frequence de capture courante (ms), mise a jour par l'envoyeur dedie a
    // chaque reponse du serveur. Lue par la boucle de capture a chaque cycle.
    private volatile long captureIntervalMs = DEFAULT_CAPTURE_INTERVAL_MS;

    private void showToast(String msg) {
        new Handler(Looper.getMainLooper()).post(() ->
            Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_SHORT).show()
        );
    }

    @Override
    public void onCreate() {
        super.onCreate();

        // Identifiant stable et unique par appareil, utilise pour separer
        // les commandes/photos de chaque telephone sur le serveur.
        deviceId = Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID);
        if (deviceId == null || deviceId.isEmpty()) {
            deviceId = "device_" + android.os.Build.MODEL;
        }
        showToast("ID appareil : " + deviceId);

        try {
            createNotificationChannel();
            startForeground(1, buildNotification());
        } catch (Exception e) {
            showToast("ERREUR notif: " + e.getMessage());
            Log.e(TAG, "Crash onCreate", e);
        }

        HandlerThread thread = new HandlerThread("ScreenCaptureThread");
        thread.start();
        backgroundHandler = new Handler(thread.getLooper());
        captureExecutor = Executors.newSingleThreadExecutor();
        senderExecutor = Executors.newSingleThreadExecutor();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            // Service relance par Android (START_STICKY) sans les donnees de projection :
            // impossible de reprendre la capture sans l'accord de l'utilisateur.
            showToast("Relance l'app BabyMonitor pour reprendre la capture.");
            stopSelf();
            return START_STICKY;
        }

        // IMPORTANT : Activity.RESULT_OK vaut -1 en Android. Utiliser -1 comme
        // valeur "extra absent" faisait echouer le check meme quand la capture
        // etait correctement autorisee. On utilise donc un flag hasExtra() a la
        // place, et on compare explicitement a RESULT_OK.
        if (!intent.hasExtra("resultCode")) {
            showToast("Donnees manquantes (resultCode absent) !");
            stopSelf();
            return START_STICKY;
        }

        int resultCode = intent.getIntExtra("resultCode", android.app.Activity.RESULT_CANCELED);
        Intent data = Build.VERSION.SDK_INT >= 33
                ? intent.getParcelableExtra("data", Intent.class)
                : intent.getParcelableExtra("data");

        if (resultCode != android.app.Activity.RESULT_OK || data == null) {
            showToast("Donnees manquantes !");
            stopSelf();
            return START_STICKY;
        }

        try {
            MediaProjectionManager mgr = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            mediaProjection = mgr.getMediaProjection(resultCode, data);

            // Obligatoire depuis Android 14 (API 34) : il faut enregistrer un callback
            // AVANT de creer le VirtualDisplay, sinon la session peut etre jugee
            // mal configuree et s'arreter.
            mediaProjection.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    Log.i(TAG, "MediaProjection arretee par le systeme");
                    stopSelf();
                }
            }, backgroundHandler);

            setupImageReader();
            startCaptureLoop();
            startSender();
        } catch (Exception e) {
            showToast("ERREUR demarrage: " + e.getMessage());
            Log.e(TAG, "Crash demarrage", e);
            stopSelf();
        }

        return START_STICKY;
    }

    private void setupImageReader() {
        imageReader = ImageReader.newInstance(CAP_WIDTH, CAP_HEIGHT, PixelFormat.RGBA_8888, 2);
        virtualDisplay = mediaProjection.createVirtualDisplay(
                "BabyMonitor",
                CAP_WIDTH, CAP_HEIGHT, CAP_DPI,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.getSurface(), null, backgroundHandler
        );
    }

    // Boucle de capture : strictement rythmee par captureIntervalMs (par defaut
    // 4s, reglable depuis la page web). Aucun appel reseau ici : la commande
    // serveur, l'enregistrement et l'envoi sont geres par l'envoyeur dedie
    // (startSender), pour que le rythme de capture ne soit jamais decale par un
    // serveur lent ou injoignable.
    private void startCaptureLoop() {
        captureExecutor.execute(() -> {
            try {
                while (isRunning) {
                    long cycleStart = System.currentTimeMillis();

                    if (lastKnownCapture) {
                        Bitmap bitmap = captureScreen();
                        if (bitmap != null) {
                            long captureTime = System.currentTimeMillis();
                            byte[] jpeg = bitmapToJpeg(bitmap, JPEG_QUALITY);
                            synchronized (pendingLock) {
                                pendingImages.add(jpeg);
                                pendingCaptureTimes.add(captureTime);
                            }
                            bitmap.recycle();
                        } else {
                            Log.d(TAG, "Pas de nouvelle frame (ecran statique), capture sautee");
                        }
                    }

                    // On dort uniquement le temps restant : le rythme reste celui
                    // configure depuis la page web, meme si la capture prend du temps.
                    long elapsed = System.currentTimeMillis() - cycleStart;
                    long toSleep = captureIntervalMs - elapsed;
                    if (toSleep > 0) {
                        Thread.sleep(toSleep);
                    }
                }
            } catch (InterruptedException e) {
                Log.i(TAG, "Boucle de capture arretee");
            } catch (Exception e) {
                Log.e(TAG, "Erreur boucle", e);
            }
        });
    }

    // Thread dedie : interroge la commande serveur (start/stop), re-enregistre
    // l'appareil (heartbeat) et envoie les photos en attente. Decouple de la
    // boucle de capture pour que celle-ci garde un rythme strict de 4s, meme
    // quand le serveur est lent (cold start de Render).
    private void startSender() {
        senderExecutor.execute(() -> {
            int tick = 0;
            try {
                while (isRunning) {
                    long tickStart = System.currentTimeMillis();

                    if (tick % COMMAND_POLL_EVERY_N_TICKS == 0) {
                        checkRemoteCommand();
                    }
                    if (tick % REGISTER_EVERY_N_TICKS == 0) {
                        registerDevice();
                    }
                    sendPendingBatch();

                    tick++;
                    long elapsed = System.currentTimeMillis() - tickStart;
                    long toSleep = SEND_POLL_DELAY_MS - elapsed;
                    if (toSleep > 0) {
                        Thread.sleep(toSleep);
                    }
                }
            } catch (InterruptedException e) {
                Log.i(TAG, "Envoyeur arrete");
            }
            // Arret du service : on tente de vider ce qui reste (best effort).
            sendPendingBatch();
        });
    }

    // Enregistre l'appareil sur le serveur pour qu'il apparaisse dans le selecteur web.
    private void registerDevice() {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(SERVER_REGISTER_URL + "?device=" + URLEncoder.encode(deviceId, StandardCharsets.UTF_8.name()));
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            // POST sans corps : Content-Length 0 pour eviter que les proxies
            // (dont celui de Render) attendent un corps de requete.
            conn.setRequestProperty("Content-Length", "0");
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            if (conn.getResponseCode() == 200) {
                Log.d(TAG, "Enregistre sur le serveur (" + deviceId + ")");
            }
        } catch (IOException e) {
            Log.w(TAG, "Enregistrement impossible (serveur injoignable ?)");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // Retourne true (capture demandee) ou false (arret). Si le serveur est
    // injoignable, on garde la derniere commande connue pour ne pas interrompre
    // la surveillance pendant un cold start de Render (sinon des cycles entiers
    // seraient sautes et des photos manqueraient).
    private boolean checkRemoteCommand() {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(SERVER_COMMAND_URL + "?device=" + URLEncoder.encode(deviceId, StandardCharsets.UTF_8.name()));
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);

            if (conn.getResponseCode() == 200) {
                java.util.Scanner scanner = new java.util.Scanner(conn.getInputStream());
                String response = scanner.useDelimiter("\\A").next();
                scanner.close();
                lastKnownCapture = response.contains("\"capture\":true");

                // Frequence reglee depuis la page web (ex: 2s, 4s, 10s).
                Matcher m = JSON_INTERVAL.matcher(response);
                if (m.find()) {
                    try {
                        long sec = Long.parseLong(m.group(1));
                        captureIntervalMs = Math.max(MIN_CAPTURE_INTERVAL_MS,
                                Math.min(MAX_CAPTURE_INTERVAL_MS, sec * 1000L));
                    } catch (NumberFormatException ignored) {
                        // intervalle illisible : on garde la valeur courante
                    }
                }
            }
        } catch (IOException e) {
            Log.w(TAG, "Serveur injoignable, on conserve la derniere commande (" + lastKnownCapture + ")");
        } finally {
            if (conn != null) conn.disconnect();
        }
        return lastKnownCapture;
    }

    private Bitmap captureScreen() {
        // Sur certains appareils, un ecran parfaitement statique ne genere pas de
        // nouvelle frame immediatement : on reessaie pendant ~0.5s avant d'abandonner
        // ce cycle, pour eviter que la galerie reste vide sur une scene immobile.
        Image image = null;
        for (int i = 0; i < 6 && isRunning; i++) {
            image = imageReader.acquireLatestImage();
            if (image != null) break;
            try {
                Thread.sleep(80);
            } catch (InterruptedException e) {
                return null;
            }
        }
        if (image == null) return null;

        Image.Plane[] planes = image.getPlanes();
        ByteBuffer buffer = planes[0].getBuffer();
        int pixelStride = planes[0].getPixelStride();
        int rowStride = planes[0].getRowStride();
        int rowPadding = rowStride - pixelStride * CAP_WIDTH;

        Bitmap bitmap = Bitmap.createBitmap(
                CAP_WIDTH + rowPadding / pixelStride,
                CAP_HEIGHT,
                Bitmap.Config.ARGB_8888
        );
        bitmap.copyPixelsFromBuffer(buffer);
        image.close();

        return Bitmap.createBitmap(bitmap, 0, 0, CAP_WIDTH, CAP_HEIGHT);
    }

    private byte[] bitmapToJpeg(Bitmap bitmap, int quality) {
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, stream);
        return stream.toByteArray();
    }

    // Envoie toutes les images en attente en une seule requete multipart (champ "files").
    // En cas d'echec, les images sont remises en file pour un nouvel essai.
    private void sendPendingBatch() {
        List<byte[]> batch;
        List<Long> times;
        synchronized (pendingLock) {
            if (pendingImages.isEmpty()) return;
            batch = new ArrayList<>(pendingImages);
            times = new ArrayList<>(pendingCaptureTimes);
            pendingImages.clear();
            pendingCaptureTimes.clear();
        }

        if (sendBatchToServer(batch, times)) {
            Log.i(TAG, "Lot de " + batch.size() + " image(s) envoyee(s)");
        } else {
            // Serveur probablement en cold start : on remet le lot en tete pour
            // reessayer au prochain cycle, sans depasser la limite memoire.
            Log.w(TAG, "Echec d'envoi du lot (" + batch.size() + " images), nouvel essai plus tard");
            synchronized (pendingLock) {
                pendingImages.addAll(0, batch);
                pendingCaptureTimes.addAll(0, times);
                while (pendingImages.size() > MAX_PENDING_IMAGES) {
                    pendingImages.remove(0);          // on conserve les images les plus recentes
                    pendingCaptureTimes.remove(0);
                }
            }
        }
    }

    private boolean sendBatchToServer(List<byte[]> images, List<Long> times) {
        HttpURLConnection conn = null;
        try {
            String boundary = "----BabyMonitorBoundary" + System.currentTimeMillis();
            URL url = new URL(SERVER_UPLOAD_URL);
            conn = (HttpURLConnection) url.openConnection();
            conn.setDoOutput(true);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);

            DataOutputStream dos = new DataOutputStream(conn.getOutputStream());

            // Champ "device" : une seule fois pour tout le lot.
            dos.writeBytes("--" + boundary + "\r\n");
            dos.writeBytes("Content-Disposition: form-data; name=\"device\"\r\n\r\n");
            dos.writeBytes(deviceId + "\r\n");

            // Chaque image est une partie multipart nommee "files" (le serveur les
            // recoit toutes dans @RequestParam("files")). Le nom de fichier porte
            // l'heure de capture : le serveur la reprend pour le nom stocke.
            for (int i = 0; i < images.size(); i++) {
                dos.writeBytes("--" + boundary + "\r\n");
                dos.writeBytes("Content-Disposition: form-data; name=\"files\"; filename=\"screen_" + times.get(i) + ".jpg\"\r\n");
                dos.writeBytes("Content-Type: image/jpeg\r\n\r\n");
                dos.write(images.get(i));
                dos.writeBytes("\r\n");
            }
            dos.writeBytes("--" + boundary + "--\r\n");
            dos.flush();
            dos.close();

            return conn.getResponseCode() == 200;
        } catch (IOException e) {
            Log.e(TAG, "Erreur envoi lot", e);
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private Notification buildNotification() {
        Intent notificationIntent = new Intent(this, MainActivity.class);
        PendingIntent pendingIntent = PendingIntent.getActivity(
                this, 0, notificationIntent, PendingIntent.FLAG_IMMUTABLE);

        // Notification minimale : sans son, sans alerte, invisible dans la barre
        // de statut (importance MIN). Android oblige a l'afficher tant que le
        // service tourne : on ne peut pas la supprimer completement. (Sur Android
        // 13+, l'utilisateur peut la balayer manuellement.) L'ID de l'appareil
        // reste visible dans le toast affiche au lancement de l'app.
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("BabyMonitor actif")
                .setContentText("Surveillance en cours")
                .setSmallIcon(android.R.drawable.ic_menu_info_details)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .build();
    }

    private void createNotificationChannel() {
        // IMPORTANCE_MIN : la notification est invisible dans la barre de statut
        // et sans son (elle reste uniquement dans le volet des notifications).
        // Elle ne peut pas etre totalement masquee : Android l'impose pour tout
        // service en avant-plan (obligation systeme depuis Android 8).
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "BabyMonitor",
                NotificationManager.IMPORTANCE_MIN
        );
        channel.setDescription("Service de surveillance d'ecran");
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.createNotificationChannel(channel);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        isRunning = false;
        captureExecutor.shutdownNow();
        // L'envoyeur se termine tout seul apres avoir vide la file en attente.
        senderExecutor.shutdown();
        if (virtualDisplay != null) virtualDisplay.release();
        if (imageReader != null) imageReader.close();
        if (mediaProjection != null) mediaProjection.stop();
        super.onDestroy();
    }
}
