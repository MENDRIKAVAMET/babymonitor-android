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

public class ScreenCaptureService extends Service {

    private static final String TAG = "BabyMonitor";
    private static final String CHANNEL_ID = "babymonitor_channel";

    private static final String SERVER_BASE_URL = "https://babymonitor-server.onrender.com/api";
    private static final String SERVER_COMMAND_URL = SERVER_BASE_URL + "/command";
    private static final String SERVER_UPLOAD_URL  = SERVER_BASE_URL + "/upload";
    private static final String SERVER_REGISTER_URL = SERVER_BASE_URL + "/register";

    // Une capture toutes les 10 secondes.
    private static final long CAPTURE_INTERVAL_MS = 10_000;

    // Les images sont envoyees par lot de 10 : 1 requete HTTP toutes les ~100s
    // au lieu d'une par seconde (10x moins de requetes, batterie et data economees).
    private static final int BATCH_SIZE = 10;

    // En cas d'echec d'envoi, on reessaie au prochain cycle, sans depasser cette
    // limite memoire (on conserve alors les images les plus recentes).
    private static final int MAX_PENDING_IMAGES = 30;

    // Re-enregistrement toutes les ~30s (3 boucles de 10s) pour rester visible
    // dans la liste web (utile apres un redemarrage du serveur Render).
    private static final int REGISTER_EVERY_N_LOOPS = 3;

    private static final int CAP_WIDTH  = 720;
    private static final int CAP_HEIGHT = 1280;
    private static final int CAP_DPI    = 320;

    private MediaProjection mediaProjection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private Handler backgroundHandler;
    private ExecutorService executor;
    private volatile boolean isRunning = true;
    private String deviceId;

    // Images capturees en attente d'envoi (+ leur heure de capture, pour afficher
    // la vraie heure sur le web). Utilise uniquement dans le thread de la boucle
    // de capture (aucune synchronisation necessaire).
    private final List<byte[]> pendingImages = new ArrayList<>();
    private final List<Long> pendingCaptureTimes = new ArrayList<>();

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
        executor = Executors.newSingleThreadExecutor();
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

    private void startCaptureLoop() {
        executor.execute(() -> {
            int loopCount = 0;
            try {
                while (isRunning) {
                    loopCount++;

                    // Enregistrement (heartbeat) : rend l'appareil visible dans la liste
                    // web des le demarrage, avant meme la premiere image, et le garde
                    // visible apres un redemarrage du serveur.
                    if (loopCount == 1 || loopCount % REGISTER_EVERY_N_LOOPS == 0) {
                        registerDevice();
                    }

                    Boolean shouldCapture = checkRemoteCommand();

                    if (Boolean.TRUE.equals(shouldCapture)) {
                        Bitmap bitmap = captureScreen();
                        if (bitmap != null) {
                            long captureTime = System.currentTimeMillis();
                            byte[] jpeg = bitmapToJpeg(bitmap, 55);
                            pendingImages.add(jpeg);
                            pendingCaptureTimes.add(captureTime);
                            bitmap.recycle();
                        } else {
                            Log.d(TAG, "Pas de nouvelle frame (ecran statique), capture sautee");
                        }
                    }

                    // Envoi par lot : des que 10 images sont en attente, ou bien en
                    // fin de capture (ordre "Arreter" explicite) pour ne rien perdre.
                    // Serveur injoignable (null) : on garde les images en tampon
                    // sans tenter d'envoi inutile.
                    if (pendingImages.size() >= BATCH_SIZE
                            || (Boolean.FALSE.equals(shouldCapture) && !pendingImages.isEmpty())) {
                        sendPendingBatch();
                    }

                    Thread.sleep(CAPTURE_INTERVAL_MS);
                }
            } catch (InterruptedException e) {
                Log.i(TAG, "Boucle de capture arretee");
            } catch (Exception e) {
                Log.e(TAG, "Erreur boucle", e);
            }

            // Nettoyage final : on tente d'envoyer ce qui reste a l'arret du service.
            if (!pendingImages.isEmpty()) {
                Log.i(TAG, "Envoi final de " + pendingImages.size() + " image(s)");
                sendPendingBatch();
            }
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
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            if (conn.getResponseCode() == 200) {
                Log.d(TAG, "Enregistre sur le serveur (" + deviceId + ")");
            }
        } catch (IOException e) {
            Log.w(TAG, "Enregistrement impossible (serveur injoignable ?)");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // Retourne true (capture demandee), false (arret explicite) ou null
    // (serveur injoignable : on ne sait pas).
    private Boolean checkRemoteCommand() {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(SERVER_COMMAND_URL + "?device=" + URLEncoder.encode(deviceId, StandardCharsets.UTF_8.name()));
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);

            if (conn.getResponseCode() == 200) {
                java.util.Scanner scanner = new java.util.Scanner(conn.getInputStream());
                String response = scanner.useDelimiter("\\A").next();
                scanner.close();
                return response.contains("\"capture\":true");
            }
        } catch (IOException e) {
            Log.w(TAG, "Serveur injoignable");
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null; // serveur injoignable : impossible de connaitre la commande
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

    // Envoie le tampon d'images en une seule requete multipart (champ "files").
    private void sendPendingBatch() {
        List<byte[]> batch = new ArrayList<>(pendingImages);
        List<Long> times = new ArrayList<>(pendingCaptureTimes);
        pendingImages.clear();
        pendingCaptureTimes.clear();
        if (batch.isEmpty()) return;

        if (sendBatchToServer(batch, times)) {
            Log.i(TAG, "Lot de " + batch.size() + " image(s) envoyee(s)");
        } else {
            // Serveur probablement en cold start : on remet le lot en tete pour
            // reessayer au prochain cycle, sans depasser la limite memoire.
            Log.w(TAG, "Echec d'envoi du lot (" + batch.size() + " images), nouvel essai plus tard");
            pendingImages.addAll(0, batch);
            pendingCaptureTimes.addAll(0, times);
            while (pendingImages.size() > MAX_PENDING_IMAGES) {
                pendingImages.remove(0);          // on conserve les images les plus recentes
                pendingCaptureTimes.remove(0);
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
        executor.shutdownNow();
        if (virtualDisplay != null) virtualDisplay.release();
        if (imageReader != null) imageReader.close();
        if (mediaProjection != null) mediaProjection.stop();
        super.onDestroy();
    }
}
