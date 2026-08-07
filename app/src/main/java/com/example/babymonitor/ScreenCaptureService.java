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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class ScreenCaptureService extends Service {

    private static final String TAG = "BabyMonitor";
    private static final String CHANNEL_ID = "babymonitor_channel";

    private static final String SERVER_COMMAND_URL = "https://babymonitor-server.onrender.com/api/command";
    private static final String SERVER_UPLOAD_URL  = "https://babymonitor-server.onrender.com/api/upload";

    // Intervalle entre deux captures (1 seconde)
    private static final long CAPTURE_INTERVAL_MS = 1000;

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

    private void showToast(String msg) {
        new Handler(Looper.getMainLooper()).post(() ->
            Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_SHORT).show()
        );
    }

    @Override
    public void onCreate() {
        super.onCreate();
        showToast("Service onCreate");

        // Identifiant stable et unique par appareil, utilise pour separer
        // les commandes/photos de chaque telephone sur le serveur.
        deviceId = Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID);
        if (deviceId == null || deviceId.isEmpty()) {
            deviceId = "device_" + android.os.Build.MODEL;
        }

        try {
            createNotificationChannel();
            startForeground(1, buildNotification());
            showToast("Notification OK");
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
        showToast("Service onStartCommand");
        if (intent == null) {
            showToast("Intent null !");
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
        Intent data = intent.getParcelableExtra("data");

        if (resultCode != android.app.Activity.RESULT_OK || data == null) {
            showToast("Donnees manquantes !");
            stopSelf();
            return START_STICKY;
        }

        try {
            MediaProjectionManager mgr = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            mediaProjection = mgr.getMediaProjection(resultCode, data);
            showToast("MediaProjection OK");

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
            showToast("ImageReader OK");

            startCaptureLoop();
            showToast("Boucle demarree");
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
            while (isRunning) {
                try {
                    boolean shouldCapture = checkRemoteCommand();

                    if (shouldCapture) {
                        Bitmap bitmap = captureScreen();
                        if (bitmap != null) {
                            byte[] jpeg = bitmapToJpeg(bitmap, 55);
                            sendImageToServer(jpeg);
                            bitmap.recycle();
                        }
                    }

                    Thread.sleep(CAPTURE_INTERVAL_MS);

                } catch (InterruptedException e) {
                    break;
                } catch (Exception e) {
                    Log.e(TAG, "Erreur boucle", e);
                }
            }
        });
    }

    private boolean checkRemoteCommand() {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(SERVER_COMMAND_URL + "?device=" + URLEncoder.encode(deviceId, StandardCharsets.UTF_8.name()));
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);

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
        return false;
    }

    private Bitmap captureScreen() {
        Image image = imageReader.acquireLatestImage();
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

    private void sendImageToServer(byte[] imageData) {
        HttpURLConnection conn = null;
        try {
            String boundary = "----BabyMonitorBoundary" + System.currentTimeMillis();
            URL url = new URL(SERVER_UPLOAD_URL);
            conn = (HttpURLConnection) url.openConnection();
            conn.setDoOutput(true);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(15000);

            DataOutputStream dos = new DataOutputStream(conn.getOutputStream());

            // Champ "device" : permet au serveur de ranger les photos par appareil
            dos.writeBytes("--" + boundary + "\r\n");
            dos.writeBytes("Content-Disposition: form-data; name=\"device\"\r\n\r\n");
            dos.writeBytes(deviceId + "\r\n");

            dos.writeBytes("--" + boundary + "\r\n");
            dos.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"screen.jpg\"\r\n");
            dos.writeBytes("Content-Type: image/jpeg\r\n\r\n");
            dos.write(imageData);
            dos.writeBytes("\r\n--" + boundary + "--\r\n");
            dos.flush();
            dos.close();

            int responseCode = conn.getResponseCode();
            if (responseCode == 200) {
                Log.i(TAG, "Image envoyee (" + imageData.length + " octets)");
            } else {
                Log.w(TAG, "Erreur serveur : " + responseCode);
            }

        } catch (IOException e) {
            Log.e(TAG, "Erreur envoi", e);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private Notification buildNotification() {
        Intent notificationIntent = new Intent(this, MainActivity.class);
        PendingIntent pendingIntent = PendingIntent.getActivity(
                this, 0, notificationIntent, PendingIntent.FLAG_IMMUTABLE);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("BabyMonitor actif")
                .setContentText("En attente de commande depuis le PC")
                .setSmallIcon(android.R.drawable.ic_menu_info_details)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .build();
    }

    private void createNotificationChannel() {
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "BabyMonitor",
                NotificationManager.IMPORTANCE_LOW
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
        executor.shutdown();
        if (virtualDisplay != null) virtualDisplay.release();
        if (imageReader != null) imageReader.close();
        if (mediaProjection != null) mediaProjection.stop();
        super.onDestroy();
    }
}