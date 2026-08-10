package com.example.babymonitor;

import android.Manifest;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;

import java.util.Locale;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

public class MainActivity extends AppCompatActivity {

    private static final String TAG = "BabyMonitor";
    private static final int REQUEST_CODE = 100;
    private static final int NOTIF_PERMISSION_REQUEST_CODE = 200;
    private static final int MIC_PERMISSION_REQUEST_CODE = 300;
    private MediaProjectionManager projectionManager;

    // Pas d'interface : des l'ouverture de l'app, tout s'execute tout seul.
    // La capture ecran + micro est toujours lancee (jamais de mode "micro seul").
    // Le dialogue systeme de consentement de projection reste obligatoire :
    // c'est le seul "clic" final demande par Android.
    private boolean autoLaunchHandled = false;

    // Nombre de dialogues de permission encore en attente de reponse : le
    // lancement automatique attend qu'ils soient tous resolus (Android
    // n'affiche qu'un dialogue systeme a la fois).
    private int pendingPermissionRequests = 0;
    private boolean launchPending = false;

    // Vrai des qu'un consentement de capture a ete demande (lancement
    // automatique) : evite de demander deux fois.
    private boolean consentLaunchRequested = false;

    // L'exemption batterie est demandee une seule fois par ouverture (il n'y a
    // plus de bouton pour le faire a la main).
    private boolean batteryExemptionRequested = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        // Affiche l'ID stable de l'appareil : c'est cet ID qu'il faut selectionner
        // (ou saisir) dans la page web de controle.
        String deviceId = Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID);
        if (deviceId == null || deviceId.isEmpty()) {
            deviceId = "device_" + android.os.Build.MODEL;
        }
        String idText = getString(R.string.device_id_format, deviceId);
        Toast.makeText(this, idText, Toast.LENGTH_LONG).show();
        ((TextView) findViewById(R.id.deviceIdText)).setText(idText);

        projectionManager = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);

        requestPermissions();
    }

    @Override
    protected void onResume() {
        super.onResume();
        maybeAutoStartSurveillance();
        maybeRequestBatteryExemption();
    }

    // Au premier affichage de l'app, propose automatiquement la surveillance
    // ecran + micro (sans clic prealable sur un bouton). Si le service tourne
    // deja, on ne redemande rien.
    private void maybeAutoStartSurveillance() {
        if (autoLaunchHandled) return;
        autoLaunchHandled = true;

        if (isScreenCaptureServiceRunning()) {
            // Si le service a bascule en repli "audio seul" (processus tue apres
            // un balayage des applications recentes, projection coupee...), on
            // redemande le consentement ecran pour retablir les photos : sans
            // cela, l'utilisateur resterait bloque en audio seul sans aucun
            // moyen de relancer la capture (aucune interface).
            if (ScreenCaptureService.isAudioOnlyMode(this)) {
                Log.i(TAG, "Service en repli audio seul : relance de la capture ecran");
                Toast.makeText(this, "Relance de la capture ecran...", Toast.LENGTH_SHORT).show();
                if (pendingPermissionRequests > 0) {
                    launchPending = true;
                    return;
                }
                launchScreenCaptureConsent();
                return;
            }

            Log.i(TAG, "Service deja actif : pas de relance automatique");
            Toast.makeText(this, "Surveillance deja active", Toast.LENGTH_SHORT).show();
            return;
        }

        if (pendingPermissionRequests > 0) {
            // Un dialogue de permission est en cours : on lance la capture une
            // fois qu'ils sont tous resolus (voir onRequestPermissionsResult).
            launchPending = true;
            return;
        }

        launchScreenCaptureConsent();
    }

    private void launchScreenCaptureConsent() {
        // Petit delai pour laisser l'activite s'afficher completement : sur
        // certains appareils, un lancement immediat depuis onResume peut etre
        // ignore par le systeme.
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (isFinishing() || isDestroyed()) return;
            // Si le service tourne deja en mode COMPLET, inutile de redemander.
            // En mode repli "audio seul", on autorise la re-demande pour
            // relancer les photos (voir maybeAutoStartSurveillance).
            if (isScreenCaptureServiceRunning() && !ScreenCaptureService.isAudioOnlyMode(this)) {
                return;
            }
            if (consentLaunchRequested) return; // deja lance
            consentLaunchRequested = true;
            startActivityForResult(
                    projectionManager.createScreenCaptureIntent(), REQUEST_CODE);
        }, 250);
    }

    // True si le service de surveillance tourne deja (evite de demander une
    // seconde autorisation de capture quand l'app est re-ouverte). Depuis
    // Android 5, getRunningServices ne retourne que les services de notre app.
    // NB : si le service tourne en repli "audio seul" (projection perdue), on
    // relance la capture automatiquement a la re-ouverture (voir
    // maybeAutoStartSurveillance).
    private boolean isScreenCaptureServiceRunning() {
        ActivityManager manager = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        if (manager == null) return false;
        for (ActivityManager.RunningServiceInfo info : manager.getRunningServices(Integer.MAX_VALUE)) {
            if (ScreenCaptureService.class.getName().equals(info.service.getClassName())) {
                return true;
            }
        }
        return false;
    }

    private void requestPermissions() {
        boolean notifRequested = false;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            notifRequested = true;
            pendingPermissionRequests++;
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    NOTIF_PERMISSION_REQUEST_CODE);
        }

        // Permission micro : necessaire pour la surveillance audio. Si elle est
        // refusee, l'app fonctionne quand meme en mode visuel (capture d'ecran) :
        // l'enregistrement audio sera simplement inactif.
        // Sur Android 13+, on n'envoie la demande micro qu'une fois la demande
        // notification resolue (un seul dialogue systeme a la fois) : elle est
        // enchainee dans onRequestPermissionsResult.
        // Les demandes runtime n'existent qu'a partir d'Android 6 (API 23) :
        // avant, les permissions (dont le micro) sont accordees a l'installation,
        // il n'y a aucun dialogue a afficher.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED && !notifRequested) {
            pendingPermissionRequests++;
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.RECORD_AUDIO},
                    MIC_PERMISSION_REQUEST_CODE);
        }
    }

    // Sur Huawei/Xiaomi/Oppo/Vivo..., le "demarrage automatique" est une
    // permission manuelle par application, indispensable pour survivre au
    // balayage des applications recentes et au gestionnaire de batterie : aucune
    // app ne peut se l'accorder elle-meme. On ouvre donc l'ecran de reglage
    // correspondant UNE seule fois (persiste), avec un message d'explication.
    private void openOemAutoStartSettings() {
        SharedPreferences prefs = getSharedPreferences(ScreenCaptureService.PREFS_NAME, MODE_PRIVATE);
        if (prefs.getBoolean("oem_guidance_shown", false)) return;
        prefs.edit().putBoolean("oem_guidance_shown", true).apply();

        String manufacturer = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.toLowerCase(Locale.US);
        Intent target = null;
        if (manufacturer.contains("huawei") || manufacturer.contains("honor")) {
            // EMUI/HarmonyOS : liste de demarrage automatique (autostart).
            target = new Intent().setClassName("com.huawei.systemmanager",
                    "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity");
        } else if (manufacturer.contains("xiaomi") || manufacturer.contains("redmi")) {
            // MIUI : securite -> autorisations -> demarrage automatique.
            target = new Intent().setClassName("com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity");
        } else if (manufacturer.contains("oppo") || manufacturer.contains("realme")) {
            // ColorOS : securite -> demarrage automatique des apps.
            target = new Intent().setClassName("com.coloros.safecenter",
                    "com.coloros.safecenter.startupapp.StartupAppListActivity");
        } else if (manufacturer.contains("vivo") || manufacturer.contains("iqoo")) {
            // Funtouch OS : gestionnaire de demarrage en arriere-plan.
            target = new Intent().setClassName("com.vivo.permissionmanager",
                    "com.vivo.permissionmanager.activity.BgStartUpManagerActivity");
        } else if (manufacturer.contains("oneplus")) {
            target = new Intent().setClassName("com.oneplus.security",
                    "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity");
        } else if (manufacturer.contains("samsung")) {
            target = new Intent().setClassName("com.samsung.android.sm",
                    "com.samsung.android.sm.app.dashboard.SmartManagerDashBoardActivity");
        } else if (manufacturer.contains("meizu")) {
            target = new Intent().setClassName("com.meizu.safe",
                    "com.meizu.safe.permission.SmartBGActivity");
        }
        if (target == null) return; // constructeur sans contrainte particuliere

        target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            // L'ecran exact n'existe pas sur toutes les versions de la ROM : on
            // tente de l'ouvrir et on ignore silencieusement l'echec (l'app reste
            // protegee par START_STICKY, stopWithTask=false et le BootReceiver).
            // Les packages sont declares dans <queries> (visibilite Android 11+).
            startActivity(target);
            Toast.makeText(this,
                    "Autorise le demarrage automatique et desactive l'optimisation batterie pour BabyMonitor : sinon le service peut etre coupe par le gestionnaire de batterie.",
                    Toast.LENGTH_LONG).show();
        } catch (Exception ignored) {
            // Reglage introuvable sur cette version de la ROM : rien a faire.
        }
    }

    // Exemption de l'optimisation de la batterie : sur beaucoup de constructeurs
    // (Xiaomi, Samsung, Huawei, Oppo...), le gestionnaire de batterie tue les
    // apps en arriere-plan meme quand un service en avant-plan tourne, ce qui
    // coupe la surveillance. Demande automatiquement a l'ouverture car il n'y a
    // plus d'interface pour la demander manuellement.
    private void maybeRequestBatteryExemption() {
        if (batteryExemptionRequested) return;
        batteryExemptionRequested = true;

        // L'optimisation de batterie et son exemption n'existent qu'a partir
        // d'Android 6 (API 23) : sur Android 5.x, rien a demander (et appeler
        // isIgnoringBatteryOptimizations ferait planter l'app sur ces versions).
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return;
        }

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm == null) return;

        if (pm.isIgnoringBatteryOptimizations(getPackageName())) {
            Log.i(TAG, "Deja exempte des optimisations de batterie");
            return;
        }

        try {
            // Dialogue systeme : demande d'ignorer les optimisations pour l'app.
            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Exception e) {
            // Certains constructeurs (Samsung...) ne supportent pas la demande
            // directe : on ouvre alors la liste des apps exemptables.
            Log.w(TAG, "Ouverture des reglages de batterie a la place...");
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {
                Log.w(TAG, "Impossible d'ouvrir les reglages de batterie");
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);

        // Android n'affiche qu'un dialogue de permission a la fois : la demande
        // micro est donc enchainee ici, une fois la permission notification
        // resolue, pour ne pas etre silencieusement ignoree (API 33+).
        if (requestCode == NOTIF_PERMISSION_REQUEST_CODE
                && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED) {
            pendingPermissionRequests++;
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.RECORD_AUDIO},
                    MIC_PERMISSION_REQUEST_CODE);
        }

        // Un dialogue de permission vient d'etre resolu : si le lancement
        // automatique attendait la fin des dialogues, on le declenche.
        if (pendingPermissionRequests > 0) pendingPermissionRequests--;
        if (pendingPermissionRequests == 0 && launchPending) {
            launchPending = false;
            launchScreenCaptureConsent();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode == REQUEST_CODE && resultCode == RESULT_OK) {
            // Toujours en mode complet : capture d'ecran + micro.
            Intent serviceIntent = new Intent(this, ScreenCaptureService.class);
            serviceIntent.putExtra("resultCode", resultCode);
            serviceIntent.putExtra("data", data);
            // Le helper compat utilise startForegroundService sur Android 8+
            // (API 26) et un simple startService avant (le service appelle
            // lui-meme startForeground dans onCreate, supporte depuis Android 5).
            ContextCompat.startForegroundService(this, serviceIntent);

            Toast.makeText(this, "BabyMonitor actif", Toast.LENGTH_SHORT).show();
            finish();

            // Une fois la surveillance lancee, guide l'utilisateur vers le
            // demarrage automatique du constructeur (EMUI/Huawei, MIUI/Xiaomi,
            // ColorOS, FunTouch...). Sans cette autorisation MANUELLE, le
            // gestionnaire de batterie peut tuer le service meme en avant-plan.
            new Handler(Looper.getMainLooper()).postDelayed(this::openOemAutoStartSettings, 1500);

        } else {
            // Capture refusee : on reste sur l'ecran (sans interface) et on
            // explique comment reessayer, au lieu de fermer l'app.
            Toast.makeText(this, "Capture refusee : la surveillance ne fonctionne pas sans ce consentement. Relance l'app pour reessayer.", Toast.LENGTH_LONG).show();
        }
    }
}
