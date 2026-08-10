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

    // Canal + ID de la notification d'alerte : informee quand la capture
    // d'ecran s'arrete (processus tue apres un balayage des applications
    // recentes, projection coupee par le systeme...) et qu'il faut rouvrir
    // l'app pour relancer les photos.
    private static final String ALERT_CHANNEL_ID = "babymonitor_alert";
    private static final int ALERT_NOTIFICATION_ID = 3;

    private static final String SERVER_BASE_URL = "https://babymonitor-server.onrender.com/api";
    private static final String SERVER_COMMAND_URL = SERVER_BASE_URL + "/command";
    private static final String SERVER_UPLOAD_URL  = SERVER_BASE_URL + "/upload";
    private static final String SERVER_REGISTER_URL = SERVER_BASE_URL + "/register";
    private static final String SERVER_AUDIO_UPLOAD_URL = SERVER_BASE_URL + "/audio-upload";

    // ---- Surveillance audio (micro) ----
    // Enregistrement CONTINU : la page web demarre ("Activer le micro") et
    // arrete ("Couper le micro") l'enregistrement. Le telephone enregistre en
    // continu tant que la commande le demande, puis finalise et envoie un SEUL
    // fichier AAC (MPEG-4) a l'arret : la page web peut alors lire (et
    // rembobiner) la totalite de la session enregistree.
    private static final int AUDIO_SAMPLE_RATE = 44_100;
    private static final int AUDIO_BITRATE = 64_000;

    // ---- Mode "micro seul" (surveillance audio sans capture d'ecran) ----
    // Le service peut etre demarre sans projection (extra "audioOnly"). Le mode
    // est persiste en SharedPreferences (informatif) ; en cas de relance par
    // Android (START_STICKY) ou de projection perdue, le service reprend de
    // toute facon en mode audio seul pour ne jamais couper la liaison.
    // Visible depuis MainActivity (meme package) pour eviter de dupliquer le nom.
    static final String EXTRA_AUDIO_ONLY = "audioOnly";
    // Package-private : MainActivity l'utilise pour la cle "oem_guidance_shown"
    // (source unique du nom du fichier de preferences).
    static final String PREFS_NAME = "babymonitor_prefs";
    private static final String PREFS_AUDIO_ONLY = "audio_only_mode";
    // Vrai des que le service a ete lance au moins une fois : permet au
    // BootReceiver de rétablir la liaison automatiquement apres un redemarrage
    // du telephone ou une mise a jour de l'app, sans ouvrir l'app.
    private static final String PREFS_APP_STARTED = "app_started";

    // ID de la notification de service en avant-plan (constante unique, utilisee
    // par startForeground et par la mise a jour en mode audio seul).
    private static final int NOTIFICATION_ID = 1;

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
    private ExecutorService micExecutor;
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

    // Dernier etat micro connu du serveur. Meme principe que lastKnownCapture :
    // si le serveur est injoignable, on conserve le dernier ordre reçu pour ne
    // pas couper l'ecoute pendant un cold start de Render.
    private volatile boolean lastKnownMic = false;

    // Vrai quand un enregistrement micro est en cours (mis a jour par la boucle
    // micro uniquement).
    private volatile boolean micRecording = false;

    // MediaRecorder et fichier de l'enregistrement en cours : uniquement
    // manipules par la boucle micro.
    private MediaRecorder micRecorder;
    private File micFile;

    // Enregistrements termines dont l'envoi a echoue, en attente d'un nouvel
    // essai (micro coupe). Uniquement manipules par la boucle micro.
    private final List<File> pendingAudioUploads = new ArrayList<>();

    // Vrai quand le service tourne en mode audio seul (pas de projection).
    private volatile boolean audioOnlyMode = false;

    // Les boucles partagees (envoyeur + micro) ne demarrent qu'une seule fois,
    // meme si onStartCommand est rappele (redelivrance START_STICKY).
    private boolean loopsStarted = false;

    // Evite de loguer l'absence de permission micro a chaque cycle (~3s).
    private boolean micPermissionLogged = false;

    // Vrai quand la capture d'ecran (mode complet) est active. Rend
    // onStartCommand idempotent : une relance (onTaskRemoved, re-ouverture de
    // l'app) ne doit pas reconfigurer une session deja en cours (double boucle
    // de capture, double VirtualDisplay...).
    private boolean fullModeActive = false;

    // Consentement ecran (resultCode + data) de la derniere session complete :
    // conserve pour relancer le service depuis onTaskRemoved quand l'app est
    // balayee des applications recentes (EMUI/MIUI stoppent parfois le service
    // malgre stopWithTask=false). Le jeton reste valide tant que le processus vit.
    private int lastResultCode = 0;
    private Intent lastFullLaunchData;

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
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            // Service relance par Android (START_STICKY) apres un balayage des
            // applications recentes / tuerie du processus : la projection (mode
            // complet) est perdue et ne peut PAS etre restauree sans un nouveau
            // consentement de l'utilisateur (jeton MediaProjection a usage
            // unique). On ne coupe jamais la liaison : on reprend en surveillance
            // audio seule, et on alerte l'utilisateur pour qu'il rouvre l'app et
            // relance les photos.
            // On n'alerte que si la surveillance tournait en mode COMPLET avant
            // la mort du processus : si on etait deja en repli audio seul,
            // l'utilisateur est deja au courant.
            boolean wasFullMode = !isAudioOnlyMode(this);
            Log.i(TAG, "Relance START_STICKY : reprise en mode audio seul");
            startAudioOnlySurveillance();
            if (wasFullMode) {
                notifyCaptureStopped();
            }
            return START_STICKY;
        }

        markAppStarted();

        // Mode "micro seul" : le service tourne sans capture d'ecran. La
        // surveillance audio est alors independante de la projection.
        if (intent.getBooleanExtra(EXTRA_AUDIO_ONLY, false)) {
            // Deja en audio seul (relance) : on ne re-affiche pas le toast.
            // Garde defensive : si une session complete tournait encore, on ne
            // la reconfigurerait pas en audio seul sans avoir coupe la capture.
            if (audioOnlyMode || fullModeActive) {
                refreshNotification();
                return START_STICKY;
            }
            // Transition depuis un mode complet PERSISTE (processus tue alors
            // que la capture ecran tournait, relance par le gardien ou par
            // START_STICKY) : la capture ne peut pas reprendre sans un nouveau
            // consentement. On alerte l'utilisateur pour qu'il rouvre l'app.
            // IMPORTANT : a evaluer AVANT startAudioOnlySurveillance, qui
            // persiste le mode audio seul et fausserait le test. L'alerte
            // portant un ID fixe, un doublon avec la branche null-intent
            // (START_STICKY) est inoffensif : au plus une notification par
            // mort du processus, quel que soit l'ordre d'arrivee.
            // contains(PREFS_AUDIO_ONLY) : sur un premier lancement en audio
            // seul (pref jamais ecrit, getBoolean par defaut a false), on ne
            // doit pas alerter a tort d'un arret des photos qui n'a jamais eu
            // lieu.
            boolean wasFullMode = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                    .contains(PREFS_AUDIO_ONLY) && !isAudioOnlyMode(this);
            startAudioOnlySurveillance();
            if (wasFullMode) {
                notifyCaptureStopped();
            }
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

        // Mode complet : on note le mode (informatif). Si la projection est
        // perdue (relance START_STICKY, arret systeme), le service reprendra en
        // mode audio seul plutot que de couper la surveillance.
        saveAudioOnlyMode(false);
        audioOnlyMode = false;

        // Deja en mode complet : cette relance (onTaskRemoved, re-ouverture de
        // l'app) ne doit PAS reconfigurer une session deja en cours (double
        // boucle de capture, double VirtualDisplay...). On rafraichit juste la
        // notification et on conserve la session existante.
        if (fullModeActive) {
            refreshNotification();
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
                    // Projection coupee par le systeme : au lieu de tout arreter
                    // (deconnexion), on maintient la surveillance audio seule.
                    if (!isRunning) return; // arret volontaire du service
                    fallbackToAudioOnly("MediaProjection arretee par le systeme");
                }
            }, backgroundHandler);

            setupImageReader();
            startCaptureLoop();
            beginLoops();
            // Session complete en cours : on la marque pour rendre onStartCommand
            // idempotent, et on conserve le consentement ecran pour pouvoir
            // relancer le service depuis onTaskRemoved.
            fullModeActive = true;
            lastResultCode = resultCode;
            lastFullLaunchData = data;
            // Mode complet retabli (ou lance) : on rafraichit la notification pour
            // qu'elle ne reste pas bloquee sur "audio seul".
            refreshNotification();
        } catch (Exception e) {
            Log.e(TAG, "Erreur demarrage capture ecran", e);
            if (loopsStarted) {
                // Le service tournait deja (repli audio seul) et la relance de la
                // capture ecran a echoue : on ne coupe PAS la liaison audio, on
                // retombe simplement en audio seul.
                showToast("Relance capture ecran impossible : audio seul conserve");
                startAudioOnlySurveillance();
            } else {
                // Premier lancement en echec (service pas encore demarre) : on
                // arrete proprement.
                showToast("ERREUR demarrage: " + e.getMessage());
                stopSelf();
            }
        }

        return START_STICKY;
    }

    // Mode audio seul : demarre l'envoyeur (commande serveur + heartbeat) et la
    // boucle micro, sans aucune capture d'ecran.
    private void startAudioOnlySurveillance() {
        audioOnlyMode = true;
        saveAudioOnlyMode(this, true);
        beginLoops();
        // La notification a ete creee en onCreate avant de connaitre le mode :
        // on la met a jour pour refleter la surveillance audio seule.
        refreshNotification();
        showToast("Surveillance audio seule active");
    }

    // Bascule en mode audio seul quand la projection s'arrete (systeme,
    // utilisateur...) : on libere les ressources de capture d'ecran mais on
    // maintient la surveillance audio pour ne jamais couper la liaison.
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
        mediaProjection = null; // deja arretee par le systeme
        fullModeActive = false;
        lastKnownCapture = false;
        // La boucle de capture precedente tourne encore (idle) sur un executor
        // mono-thread : on le remplace pour qu'une prochaine relance en mode
        // complet puisse demarrer une nouvelle boucle de capture.
        captureExecutor.shutdownNow();
        captureExecutor = Executors.newSingleThreadExecutor();
        startAudioOnlySurveillance();
        // Le lien audio continue, mais les photos sont coupees : on previient
        // l'utilisateur pour qu'il rouvre l'app et relance la capture ecran.
        notifyCaptureStopped();
    }

    // Le service a ete lance au moins une fois : le BootReceiver peut alors
    // rétablir la liaison automatiquement apres un redemarrage du telephone.
    private void markAppStarted() {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .edit().putBoolean(PREFS_APP_STARTED, true).apply();
    }

    static boolean isAppConfigured(Context context) {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(PREFS_APP_STARTED, false);
    }

    // True si le service tourne actuellement en mode audio seul (repli apres
    // perte de la projection). Utilise par MainActivity : si l'app est rouverte
    // alors que le service est en repli, on redemande le consentement ecran pour
    // retrouver les photos (sinon l'utilisateur resterait bloque en audio seul).
    static boolean isAudioOnlyMode(Context context) {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(PREFS_AUDIO_ONLY, false);
    }

    // Demarre une seule fois les boucles partagees (commande serveur + micro),
    // meme si onStartCommand est rappele (redelivrance START_STICKY).
    private synchronized void beginLoops() {
        if (loopsStarted) return;
        loopsStarted = true;
        startSender();
        startMicLoop();
        // Demarre le service gardien (watchdog, autre processus) : il relaiera
        // la surveillance si ce processus est tue par le systeme ou par un
        // gestionnaire de batterie agressif. Idempotent : s'il tourne deja, rien.
        WatchdogGuardianService.start(this);
    }

    private void saveAudioOnlyMode(boolean audioOnly) {
        saveAudioOnlyMode(this, audioOnly);
    }

    // Mode audio seul persiste (utilise par BootReceiver pour reprendre la
    // surveillance apres un redemarrage du telephone, sans ouvrir l'app).
    static void saveAudioOnlyMode(Context context, boolean audioOnly) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(PREFS_AUDIO_ONLY, audioOnly).apply();
    }

    // Demarre le service en mode audio seul, sans capture d'ecran. Appele par
    // BootReceiver apres un redemarrage du telephone : la surveillance audio
    // reprend toute seule, la permission micro persiste a travers les reboots.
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

    // Boucle de capture : strictement rythmee par captureIntervalMs (par defaut
    // 4s, reglable depuis la page web). Aucun appel reseau ici : la commande
    // serveur, l'enregistrement et l'envoi sont geres par l'envoyeur dedie
    // (startSender), pour que le rythme de capture ne soit jamais decale par un
    // serveur lent ou injoignable.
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
                    // Une erreur ponctuelle ne doit jamais couper la surveillance :
                    // on logue et on repart au cycle suivant.
                    Log.e(TAG, "Erreur cycle capture (on continue)", e);
                }

                // On dort uniquement le temps restant (hors du try : meme en cas
                // d'erreur, l'iteration respire, pas de boucle active a 100% CPU).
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

    // Thread dedie : interroge la commande serveur (start/stop), re-enregistre
    // l'appareil (heartbeat) et envoie les photos en attente. Decouple de la
    // boucle de capture pour que celle-ci garde un rythme strict de 4s, meme
    // quand le serveur est lent (cold start de Render).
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
                    // Heartbeat du watchdog (toutes les ~4s) : signale au gardien
                    // (autre processus) que la surveillance est vivante, et
                    // relance le gardien s'il a ete tue.
                    if (tick % 8 == 0) {
                        WatchdogGuardianService.touchHeartbeat(this, WatchdogGuardianService.HB_MAIN);
                        WatchdogGuardianService.checkGuardianAlive(this);
                    }
                    tick++;
                } catch (RuntimeException e) {
                    // Une erreur ponctuelle (reseau, serveur...) ne doit jamais
                    // couper la liaison : on logue et on continue.
                    Log.e(TAG, "Erreur cycle envoyeur (on continue)", e);
                }

                // Respiration minimale hors du try : jamais de boucle active,
                // meme quand le serveur est injoignable ou en erreur.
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
            // hb=1 : indique au serveur que c'est le TELEPHONE (et non la page
            // web) qui interroge : il met a jour la "derniere activite" affichee
            // sur la page (statut en ligne/hors-ligne).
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

    // ---- Surveillance audio : enregistrement continu (demarre/arrete par la page web) ----

    private void startMicLoop() {
        micExecutor.execute(() -> {
            while (isRunning) {
                try {
                    if (!lastKnownMic) {
                        // Commande "micro coupe" : si un enregistrement tournait
                        // encore, on le finalise et on l'envoie au serveur.
                        if (micRecording) {
                            stopAndUploadMicRecording();
                        }
                        // On en profite pour renvoyer d'eventuels enregistrements
                        // dont l'envoi avait echoue.
                        flushPendingAudioUploads();
                        Thread.sleep(500);
                        continue;
                    }

                    if (!micRecording) {
                        startMicRecording();
                    }
                    // L'enregistrement tourne : on attend la prochaine mise a jour
                    // de la commande (faite par l'envoyeur, ~2s) pour detecter
                    // l'arret demande depuis la page web.
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Log.i(TAG, "Boucle micro arretee");
                    break;
                } catch (RuntimeException e) {
                    // Une erreur ponctuelle ne doit jamais couper l'ecoute :
                    // on logue et on continue.
                    Log.e(TAG, "Erreur cycle micro (on continue)", e);
                }
            }
            // Arret du service : on finalise un enregistrement en cours (best effort).
            if (micRecording) {
                stopAndUploadMicRecording();
            }
        });
    }

    // Demarre l'enregistrement continu du micro (MediaRecorder, AAC/MPEG-4) dans
    // un fichier temporaire. Si le demarrage echoue (permission refusee, micro
    // occupe...), on reessayera au cycle suivant.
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
        // Declare hors du try : le MediaRecorder partiellement configure doit
        // pouvoir etre libere dans le catch (declare dans le try, la variable
        // serait hors de portee du bloc catch -> erreur de compilation).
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
                try {
                    recorder.release();
                } catch (Exception ignored) {
                    // deja libere ou non demarre
                }
            }
            if (micFile.exists() && !micFile.delete()) {
                Log.w(TAG, "Nettoyage fichier audio partiel impossible");
            }
            micFile = null;
        }
    }

    // Finalise l'enregistrement en cours et envoie le fichier complet au serveur
    // (best effort). MediaRecorder.stop() echoue si l'enregistrement est trop
    // court : on jette alors le fichier partiel, sans envoi.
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
                // On ne supprime le fichier local que si l'envoi a reussi : en
                // cas d'echec (serveur injoignable, reseau coupe...), la session
                // est conservee et sera renvoyee au prochain cycle micro.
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
            try {
                recorder.release();
            } catch (Exception ignored) {
                // deja libere ou non demarre
            }
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "Nettoyage fichier audio partiel impossible");
            }
        }
    }

    // Envoie un fichier audio au serveur (multipart, champ "file"). Retourne
    // true si le serveur a accepte le fichier. Les timeouts sont larges : un
    // enregistrement continu peut representer plusieurs minutes, voire des
    // heures de son.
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

    // Renvoie (best effort) les enregistrements dont l'envoi a echoue au cycle
    // precedent, quand le micro est coupe (aucune boucle active : on reessaie a
    // chaque cycle tant que la liste n'est pas vide).
    private void flushPendingAudioUploads() {
        while (!pendingAudioUploads.isEmpty()) {
            File f = pendingAudioUploads.get(0);
            // Fichier disparu (cache nettoye par le systeme) : on le retire.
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
                // echec : on reessayera au prochain cycle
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
        // est inclus : sans interface, c'est le moyen de le retrouver pour la
        // page web de controle.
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
        // IMPORTANCE_MIN : la notification est invisible dans la barre de statut
        // et sans son (elle reste uniquement dans le volet des notifications).
        // Elle ne peut pas etre totalement masquee : Android l'impose pour tout
        // service en avant-plan (obligation systeme depuis Android 8).
        // Android < 8 (API 26) n'a pas de canaux : la classe NotificationChannel
        // n'existe pas et son instanciation ferait planter l'app sur ces versions.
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
        // IMPORTANCE_HIGH mais sans son ni vibration : l'alerte est visible et
        // prioritaire, sans reveiller la maison la nuit.
        // Android < 8 (API 26) n'a pas de canaux de notification.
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

    // Alerte quand les photos se sont arretees (capture d'ecran perdue apres un
    // balayage des applications recentes, projection coupee par le systeme...).
    // Un simple toucher ouvre l'app, qui redemande automatiquement le
    // consentement et relance la capture ecran + micro.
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

    // L'utilisateur a efface l'app des applications recentes (balayage dans le
    // gestionnaire de taches) : grace a android:stopWithTask="false" (manifeste),
    // le systeme n'arrete normalement PAS le service et la surveillance (ecran +
    // micro) continue. MAIS certains constructeurs (EMUI/Huawei, MIUI/Xiaomi...)
    // stoppent le service au balayage malgre ce flag : on relance donc
    // immediatement le service en avant-plan (voir restartServiceFromTaskRemoved).
    // Si le processus est tue quand meme (manque de memoire, constructeur
    // agressif), START_STICKY relance automatiquement le service en mode audio
    // seul (liaison audio preservee) et une alerte invite a rouvrir l'app :
    // MainActivity redemande alors automatiquement le consentement ecran.
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        Log.i(TAG, "App effacee des applications recentes : la surveillance continue");
        // Certaines ROMS effacent aussi la notification au balayage : on la
        // re-affiche pour garder un service en avant-plan bien visible.
        refreshNotification();
        restartServiceFromTaskRemoved();
    }

    // Relance le service depuis onTaskRemoved. En mode complet, on repasse le
    // consentement ecran conserve (le jeton MediaProjection reste valide tant
    // que le processus vit, et onStartCommand est idempotent : si la session est
    // deja active, il ne fait que rafraichir la notification). Sinon on reprend
    // en audio seul. Sur Android 12+, le demarrage d'un service en arriere-plan
    // peut etre bloque : on s'appuie alors sur START_STICKY pour la reprise.
    private void restartServiceFromTaskRemoved() {
        try {
            Intent restart = new Intent(this, ScreenCaptureService.class);
            if (!audioOnlyMode && lastFullLaunchData != null) {
                restart.putExtra("resultCode", lastResultCode);
                restart.putExtra("data", lastFullLaunchData);
            } else {
                restart.putExtra(EXTRA_AUDIO_ONLY, true);
            }
            ContextCompat.startForegroundService(this, restart);
            Log.i(TAG, "Service relance depuis onTaskRemoved");
        } catch (Exception e) {
            Log.w(TAG, "Relance onTaskRemoved impossible (START_STICKY prendra le relais) : " + e.getMessage());
        }
    }

    // Rafraichit la notification de service en avant-plan (le contenu suit le
    // mode courant : complet ou audio seul).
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
        // L'envoyeur se termine tout seul apres avoir vide la file en attente.
        senderExecutor.shutdown();
        if (virtualDisplay != null) virtualDisplay.release();
        if (imageReader != null) imageReader.close();
        if (mediaProjection != null) mediaProjection.stop();
        super.onDestroy();
    }
}
