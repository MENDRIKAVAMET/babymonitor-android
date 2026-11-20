package com.example.babymonitor;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.Manifest;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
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

    private static final String ALERT_CHANNEL_ID = "babymonitor_alert";
    private static final int ALERT_NOTIFICATION_ID = 3;

    private static final String SERVER_BASE_URL = "https://babymonitor-server.onrender.com/api";
    private static final String SERVER_COMMAND_URL = SERVER_BASE_URL + "/command";
    private static final String SERVER_UPLOAD_URL  = SERVER_BASE_URL + "/upload";
    private static final String SERVER_REGISTER_URL = SERVER_BASE_URL + "/register";
    private static final String SERVER_AUDIO_UPLOAD_URL = SERVER_BASE_URL + "/audio-upload";

    private static final int AUDIO_SAMPLE_RATE = 44_100;
    private static final int AUDIO_BITRATE = 64_000;

    static final String EXTRA_AUDIO_ONLY = "audioOnly";
    static final String PREFS_NAME = "babymonitor_prefs";
    private static final String PREFS_AUDIO_ONLY = "audio_only_mode";
    private static final String PREFS_APP_STARTED = "app_started";

    private static final int NOTIFICATION_ID = 1;

    private static final long DEFAULT_CAPTURE_INTERVAL_MS = 4_000;
    private static final long MIN_CAPTURE_INTERVAL_MS = 1_000;
    private static final long MAX_CAPTURE_INTERVAL_MS = 60_000;

    private static final Pattern JSON_INTERVAL = Pattern.compile("\"interval\"\\s*:\\s*(\\d+)");

    private static final int MAX_PENDING_IMAGES = 30;

    private static final long SEND_POLL_DELAY_MS = 500;

    private static final int COMMAND_POLL_EVERY_N_TICKS = 4;

    private static final int REGISTER_EVERY_N_TICKS = 64;

    private static final int CAP_WIDTH  = 720;
    private static final int CAP_HEIGHT = 1280;
    private static final int CAP_DPI    = 320;

    private static final int JPEG_QUALITY = 40;

    private MediaProjection mediaProjection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private Handler backgroundHandler;
    private ExecutorService captureExecutor;
    private ExecutorService senderExecutor;
    private ExecutorService micExecutor;
    private volatile boolean isRunning = true;
    private String deviceId;

    private final Object pendingLock = new Object();
    private final List<byte[]> pendingImages = new ArrayList<>();
    private final List<Long> pendingCaptureTimes = new ArrayList<>();

    private volatile boolean lastKnownCapture = false;

    private volatile long captureIntervalMs = DEFAULT_CAPTURE_INTERVAL_MS;

    private volatile boolean lastKnownMic = false;

    private volatile boolean micRecording = false;

    private MediaRecorder micRecorder;
    private File micFile;

    private final List<File> pendingAudioUploads = new ArrayList<>();

    private volatile boolean audioOnlyMode = false;

    private boolean loopsStarted = false;

    private boolean micPermissionLogged = false;

    private boolean fullModeActive = false;

    private int lastResultCode = 0;
    private Intent lastFullLaunchData;

    private PowerManager.WakeLock wakeLock;

    private void showToast(String msg) {
        new Handler(Looper.getMainLooper()).post(() ->
            Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_SHORT).show()
        );
    }

    @Override
    public void onCreate() {
        super.onCreate();

        deviceId = Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID);
        if (deviceId == null || deviceId.isEmpty()) {
            deviceId = "device_" + android.os.Build.MODEL;
        }
        showToast(getString(R.string.device_id_format, deviceId));

        try {
            createNotificationChannel();
            createAlertChannel();
            startForeground(NOTIFICATION_ID, buildNotification());
        } catch (Exception e) {
            showToast("ERREUR notif: " + e.getMessage());
            Log.e(TAG, "Crash onCreate", e);
        }

        HandlerThread thread = new HandlerThread("ScreenCaptureThread");
        thread.start();
        backgroundHandler = new Handler(thread.getLooper());
        captureExecutor = Executors.newSingleThreadExecutor();
        senderExecutor = Executors.newSingleThreadExecutor();
        micExecutor = Executors.newSingleThreadExecutor();

        // WakeLock : empeche le CPU de dormir pendant la surveillance.
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BabyMonitor::ServiceWakeLock");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            // Relance START_STICKY apres la mort du processus : le jeton
            // MediaProjection est mort avec lui, on repart en audio seul.
            boolean wasFullMode = !isAudioOnlyMode(this);
            Log.i(TAG, "Relance START_STICKY : reprise en mode audio seul");
            startAudioOnlySurveillance();
            if (wasFullMode) {
                notifyCaptureStopped();
            }
            return START_STICKY;
        }

        markAppStarted();

        if (intent.getBooleanExtra(EXTRA_AUDIO_ONLY, false)) {
            if (audioOnlyMode || fullModeActive) {
                refreshNotification();
                return START_STICKY;
            }
            boolean wasFullMode = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    .contains(PREFS_AUDIO_ONLY) && !isAudioOnlyMode(this);
            startAudioOnlySurveillance();
            if (wasFullMode) {
                notifyCaptureStopped();
            }
            return START_STICKY;
        }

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

        saveAudioOnlyMode(false);
        audioOnlyMode = false;

        if (fullModeActive) {
            refreshNotification();
            return START_STICKY;
        }

        try {
            MediaProjectionManager mgr = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            mediaProjection = mgr.getMediaProjection(resultCode, data);

            mediaProjection.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    if (!isRunning) return;
                    fallbackToAudioOnly("MediaProjection arretee par le systeme");
                }
            }, backgroundHandler);

            setupImageReader();
            startCaptureLoop();
            beginLoops();
            fullModeActive = true;
            lastResultCode = resultCode;
            lastFullLaunchData = data;
            refreshNotification();
        } catch (Exception e) {
            Log.e(TAG, "Erreur demarrage capture ecran", e);
            if (loopsStarted) {
                showToast("Relance capture ecran impossible : audio seul conserve");
                startAudioOnlySurveillance();
            } else {
                showToast("ERREUR demarrage: " + e.getMessage());
                stopSelf();
            }
        }

        return START_STICKY;
    }

    private void startAudioOnlySurveillance() {
        audioOnlyMode = true;
        saveAudioOnlyMode(this, true);
        beginLoops();
        refreshNotification();
        showToast("Surveillance audio seule active");
    }

    private void fallbackToAudioOnly(String reason) {
        Log.w(TAG, reason + " : bascule en surveillance audio seule");
        if (virtualDisplay != null) {
            virtualDisplay.release();
            virtualDisplay = null;
        }
        if (imageReader != null) {
            imageReader.close();
            imageReader = null;
        }
        mediaProjection = null;
        fullModeActive = false;
        lastKnownCapture = false;
        captureExecutor.shutdownNow();
        captureExecutor = Executors.newSingleThreadExecutor();
        startAudioOnlySurveillance();
        notifyCaptureStopped();
    }

    private void markAppStarted() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit().putBoolean(PREFS_APP_STARTED, true).apply();
    }

    static boolean isAppConfigured(Context context) {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(PREFS_APP_STARTED, false);
    }

    static boolean isAudioOnlyMode(Context context) {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(PREFS_AUDIO_ONLY, false);
    }

    private synchronized void beginLoops() {
        if (loopsStarted) return;
        loopsStarted = true;
        startSender();
        startMicLoop();
        WatchdogGuardianService.start(this);
    }

    private void saveAudioOnlyMode(boolean audioOnly) {
        saveAudioOnlyMode(this, audioOnly);
    }

    static void saveAudioOnlyMode(Context context, boolean audioOnly) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(PREFS_AUDIO_ONLY, audioOnly).apply();
    }

    static void startAudioOnlyService(Context context) {
        Intent intent = new Intent(context, ScreenCaptureService.class);
        intent.putExtra(EXTRA_AUDIO_ONLY, true);
        ContextCompat.startForegroundService(context, intent);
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
        captureExecutor.execute(() -> {
            while (isRunning) {
                long cycleStart = System.currentTimeMillis();
                try {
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
                } catch (RuntimeException e) {
                    Log.e(TAG, "Erreur cycle capture (on continue)", e);
                }

                long elapsed = System.currentTimeMillis() - cycleStart;
                long toSleep = captureIntervalMs - elapsed;
                if (toSleep > 0) {
                    try {
                        Thread.sleep(toSleep);
                    } catch (InterruptedException e) {
                        Log.i(TAG, "Boucle de capture arretee");
                        break;
                    }
                }
            }
        });
    }

    private void startSender() {
        senderExecutor.execute(() -> {
            int tick = 0;
            while (isRunning) {
                long tickStart = System.currentTimeMillis();
                try {
                    if (tick % COMMAND_POLL_EVERY_N_TICKS == 0) {
                        checkRemoteCommand();
                    }
                    if (tick % REGISTER_EVERY_N_TICKS == 0) {
                        registerDevice();
                    }
                    sendPendingBatch();
                    if (tick % 8 == 0) {
                        WatchdogGuardianService.touchHeartbeat(this, WatchdogGuardianService.HB_MAIN);
                        WatchdogGuardianService.checkGuardianAlive(this);
                    }
                    tick++;
                } catch (RuntimeException e) {
                    Log.e(TAG, "Erreur cycle envoyeur (on continue)", e);
                }

                long elapsed = System.currentTimeMillis() - tickStart;
                long toSleep = SEND_POLL_DELAY_MS - elapsed;
                if (toSleep > 0) {
                    try {
                        Thread.sleep(toSleep);
                    } catch (InterruptedException e) {
                        Log.i(TAG, "Envoyeur arrete");
                        break;
                    }
                }
            }
            sendPendingBatch();
        });
    }

    private void registerDevice() {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(SERVER_REGISTER_URL + "?device=" + URLEncoder.encode(deviceId, StandardCharsets.UTF_8.name()));
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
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

    private boolean checkRemoteCommand() {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(SERVER_COMMAND_URL + "?device=" + URLEncoder.encode(deviceId, StandardCharsets.UTF_8.name()) + "&hb=1");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);

            if (conn.getResponseCode() == 200) {
                java.util.Scanner scanner = new java.util.Scanner(conn.getInputStream());
                String response = scanner.useDelimiter("\\A").next();
                scanner.close();
                lastKnownCapture = response.contains("\"capture\":true");
                lastKnownMic = response.contains("\"mic\":true");

                Matcher m = JSON_INTERVAL.matcher(response);
                if (m.find()) {
                    try {
                        long sec = Long.parseLong(m.group(1));
                        captureIntervalMs = Math.max(MIN_CAPTURE_INTERVAL_MS,
                                Math.min(MAX_CAPTURE_INTERVAL_MS, sec * 1000L));
                    } catch (NumberFormatException ignored) {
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
            Log.w(TAG, "Echec d'envoi du lot (" + batch.size() + " images), nouvel essai plus tard");
            synchronized (pendingLock) {
                pendingImages.addAll(0, batch);
                pendingCaptureTimes.addAll(0, times);
                while (pendingImages.size() > MAX_PENDING_IMAGES) {
                    pendingImages.remove(0);
                    pendingCaptureTimes.remove(0);
                }
            }
        }
    }

    private void startMicLoop() {
        micExecutor.execute(() -> {
            while (isRunning) {
                try {
                    if (!lastKnownMic) {
                        if (micRecording) {
                            stopAndUploadMicRecording();
                        }
                        flushPendingAudioUploads();
                        Thread.sleep(500);
                        continue;
                    }

                    if (!micRecording) {
                        startMicRecording();
                    }
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Log.i(TAG, "Boucle micro arretee");
                    break;
                } catch (RuntimeException e) {
                    Log.e(TAG, "Erreur cycle micro (on continue)", e);
                }
            }
            if (micRecording) {
                stopAndUploadMicRecording();
            }
        });
    }

    private void startMicRecording() {
        boolean micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
        if (!micGranted) {
            if (!micPermissionLogged) {
                micPermissionLogged = true;
                Log.w(TAG, "Permission micro refusee : enregistrement audio impossible");
            }
            return;
        }
        micPermissionLogged = false;

        micFile = new File(getCacheDir(), "audio_" + System.currentTimeMillis() + ".m4a");
        MediaRecorder recorder = null;
        try {
            recorder = new MediaRecorder();
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioSamplingRate(AUDIO_SAMPLE_RATE);
            recorder.setAudioEncodingBitRate(AUDIO_BITRATE);
            recorder.setOutputFile(micFile.getAbsolutePath());
            recorder.prepare();
            recorder.start();
            micRecorder = recorder;
            micRecording = true;
            Log.i(TAG, "Enregistrement micro demarre (" + micFile.getName() + ")");
        } catch (Exception e) {
            Log.e(TAG, "Erreur demarrage enregistrement audio", e);
            if (recorder != null) {
                try { recorder.release(); } catch (Exception ignored) {}
            }
            if (micFile.exists() && !micFile.delete()) {
                Log.w(TAG, "Nettoyage fichier audio partiel impossible");
            }
            micFile = null;
        }
    }

    private void stopAndUploadMicRecording() {
        micRecording = false;
        MediaRecorder recorder = micRecorder;
        micRecorder = null;
        File file = micFile;
        micFile = null;
        if (recorder == null || file == null) return;

        try {
            recorder.stop();
            recorder.release();
            if (file.exists() && file.length() > 0) {
                if (uploadAudioFile(file)) {
                    if (!file.delete()) {
                        Log.w(TAG, "Nettoyage fichier audio impossible : " + file.getName());
                    }
                } else {
                    pendingAudioUploads.add(file);
                    Log.w(TAG, "Envoi audio echoue, conserve pour nouvel essai : " + file.getName());
                }
            } else if (file.exists() && !file.delete()) {
                Log.w(TAG, "Nettoyage fichier audio vide impossible");
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Arret enregistrement audio echoue (trop court ?)", e);
            try { recorder.release(); } catch (Exception ignored) {}
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "Nettoyage fichier audio partiel impossible");
            }
        }
    }

    private boolean uploadAudioFile(File chunk) {
        HttpURLConnection conn = null;
        try {
            String boundary = "----BabyMonitorAudioBoundary" + System.currentTimeMillis();
            URL url = new URL(SERVER_AUDIO_UPLOAD_URL);
            conn = (HttpURLConnection) url.openConnection();
            conn.setDoOutput(true);
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(300000);

            DataOutputStream dos = new DataOutputStream(conn.getOutputStream());
            dos.writeBytes("--" + boundary + "\r\n");
            dos.writeBytes("Content-Disposition: form-data; name=\"device\"\r\n\r\n");
            dos.writeBytes(deviceId + "\r\n");

            dos.writeBytes("--" + boundary + "\r\n");
            dos.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"" + chunk.getName() + "\"\r\n");
            dos.writeBytes("Content-Type: audio/mp4\r\n\r\n");
            java.io.FileInputStream fis = new java.io.FileInputStream(chunk);
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) != -1) {
                dos.write(buf, 0, n);
            }
            fis.close();
            dos.writeBytes("\r\n");
            dos.writeBytes("--" + boundary + "--\r\n");
            dos.flush();
            dos.close();

            if (conn.getResponseCode() == 200) {
                Log.i(TAG, "Enregistrement audio envoye (" + chunk.getName() + ")");
                return true;
            } else {
                Log.w(TAG, "Echec envoi audio, code " + conn.getResponseCode());
                return false;
            }
        } catch (IOException e) {
            Log.e(TAG, "Erreur envoi audio", e);
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void flushPendingAudioUploads() {
        while (!pendingAudioUploads.isEmpty()) {
            File f = pendingAudioUploads.get(0);
            if (!f.exists() || f.length() == 0) {
                if (f.exists() && !f.delete()) {
                    Log.w(TAG, "Nettoyage fichier audio impossible : " + f.getName());
                }
                pendingAudioUploads.remove(0);
                continue;
            }
            if (uploadAudioFile(f)) {
                if (!f.delete()) {
                    Log.w(TAG, "Nettoyage fichier audio impossible : " + f.getName());
                }
                pendingAudioUploads.remove(0);
            } else {
                return;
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

            dos.writeBytes("--" + boundary + "\r\n");
            dos.writeBytes("Content-Disposition: form-data; name=\"device\"\r\n\r\n");
            dos.writeBytes(deviceId + "\r\n");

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

        String idText = deviceId == null || deviceId.isEmpty() ? "" : " - ID: " + deviceId;
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("BabyMonitor actif")
                .setContentText((audioOnlyMode ? "Surveillance audio en cours" : "Surveillance en cours") + idText)
                .setSmallIcon(android.R.drawable.ic_menu_info_details)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .build();
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "BabyMonitor",
                NotificationManager.IMPORTANCE_MIN
        );
        channel.setDescription("Service de surveillance d'ecran");
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.createNotificationChannel(channel);
        }
    }

    private void createAlertChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                ALERT_CHANNEL_ID,
                "BabyMonitor - Alerte",
                NotificationManager.IMPORTANCE_HIGH
        );
        channel.setDescription("Alerte quand la capture d'ecran s'arrete");
        channel.setSound(null, null);
        channel.enableVibration(false);
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.createNotificationChannel(channel);
        }
    }

    private void notifyCaptureStopped() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;

            Intent launchIntent = new Intent(this, MainActivity.class);
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent pendingIntent = PendingIntent.getActivity(
                    this, 1, launchIntent, PendingIntent.FLAG_IMMUTABLE);

            String text = "Les photos se sont arretees (capture d'ecran coupee). Touche pour relancer la capture ecran + micro.";
            NotificationCompat.Builder builder = new NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_menu_camera)
                    .setContentTitle("Capture d'ecran arretee")
                    .setContentText(text)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                    .setContentIntent(pendingIntent)
                    .setAutoCancel(true)
                    .setSilent(true)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC);
            nm.notify(ALERT_NOTIFICATION_ID, builder.build());
        } catch (Exception e) {
            Log.w(TAG, "Notification d'alerte impossible : " + e.getMessage());
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        Log.i(TAG, "App effacee des applications recentes : la surveillance continue");
        refreshNotification();
        restartServiceFromTaskRemoved();
    }

    // CORRIGE : apres un balayage des recents, le jeton MediaProjection est
    // forcement mort (le processus est tue ou la projection coupee) et Android
    // 14+ interdit de toute facon le demarrage d'un service avant-plan de type
    // mediaProjection depuis l'arriere-plan. On relance donc TOUJOURS en audio
    // seul : c'est le seul mode relancable sans l'utilisateur. Les photos
    // reprendront quand il rouvrira l'app (notification d'alerte).
    private void restartServiceFromTaskRemoved() {
        try {
            Intent restart = new Intent(this, ScreenCaptureService.class);
            restart.putExtra(EXTRA_AUDIO_ONLY, true);
            ServiceRestarter.startForegroundServiceSafely(this, restart);
            Log.i(TAG, "Relance audio seule via ServiceRestarter depuis onTaskRemoved");
        } catch (Exception e) {
            Log.w(TAG, "Relance onTaskRemoved impossible : " + e.getMessage());
        }
    }

    private void refreshNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIFICATION_ID, buildNotification());
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        isRunning = false;
        loopsStarted = false;
        fullModeActive = false;
        captureExecutor.shutdownNow();
        micExecutor.shutdownNow();
        senderExecutor.shutdown();
        if (virtualDisplay != null) virtualDisplay.release();
        if (imageReader != null) imageReader.close();
        if (mediaProjection != null) mediaProjection.stop();

        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }

        super.onDestroy();
    }
}