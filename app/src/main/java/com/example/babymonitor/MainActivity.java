package com.example.babymonitor;

import android.Manifest;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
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
import android.widget.Button;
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

    // Lancement automatique : des l'ouverture de l'app, la capture
    // ecran + micro est proposee directement (plus besoin de cliquer d'abord
    // sur le bouton). Le dialogue systeme de consentement de projection reste
    // obligatoire : c'est le seul "clic" final demande par Android.
    private boolean autoLaunchHandled = false;

    // Nombre de dialogues de permission encore en attente de reponse : le
    // lancement automatique attend qu'ils soient tous resolus (Android
    // n'affiche qu'un dialogue systeme a la fois).
    private int pendingPermissionRequests = 0;
    private boolean launchPending = false;

    // Vrai des qu'un consentement de capture a ete demande (bouton ou
    // lancement automatique) : evite de demander deux fois si l'utilisateur
    // clique sur un bouton pendant le petit delai du lancement automatique.
    private boolean consentLaunchRequested = false;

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
        Toast.makeText(this, "ID appareil : " + deviceId, Toast.LENGTH_LONG).show();
        ((TextView) findViewById(R.id.deviceIdText)).setText("ID appareil : " + deviceId);

        projectionManager = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);

        requestPermissions();

        // Mode complet : capture d'ecran + micro (dialogue systeme de projection).
        Button btnFull = findViewById(R.id.btnFullMode);
        btnFull.setOnClickListener(v -> {
            consentLaunchRequested = true;
            startActivityForResult(
                    projectionManager.createScreenCaptureIntent(), REQUEST_CODE);
        });

        // Mode "micro seul" : demarre le service directement, sans capture
        // d'ecran ni dialogue systeme. L'ecoute audio fonctionne alors de facon
        // independante de la projection (elle ne s'arrete pas si la projection
        // est coupee par le systeme).
        Button btnAudio = findViewById(R.id.btnAudioOnly);
        btnAudio.setOnClickListener(v -> startAudioOnly());

        // Exemption batterie : evite que le constructeur ne coupe la
        // surveillance quand l'app tourne en arriere-plan. Le libelle du bouton
        // est rafraichi dans onResume (appele juste apres onCreate et au retour
        // des reglages).
        Button btnStayActive = findViewById(R.id.btnStayActive);
        btnStayActive.setOnClickListener(v -> requestBatteryOptimizationExemption());
    }

    @Override
    protected void onResume() {
        super.onResume();
        maybeAutoStartSurveillance();
        updateStayActiveButton();
    }

    // Au premier affichage de l'app, propose automatiquement la surveillance
    // ecran + micro (sans clic prealable sur le bouton). Si le service tourne
    // deja, on ne redemande rien.
    private void maybeAutoStartSurveillance() {
        if (autoLaunchHandled) return;
        autoLaunchHandled = true;

        if (isScreenCaptureServiceRunning()) {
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
            if (isScreenCaptureServiceRunning()) return;
            if (consentLaunchRequested) return; // deja lance via un bouton
            consentLaunchRequested = true;
            startActivityForResult(
                    projectionManager.createScreenCaptureIntent(), REQUEST_CODE);
        }, 250);
    }

    // True si le service de surveillance tourne deja (evite de demander une
    // seconde autorisation de capture quand l'app est re-ouverte). Depuis
    // Android 5, getRunningServices ne retourne que les services de notre app.
    // NB : si le service tourne en repli "audio seul" (projection perdue), on
    // ne relance pas la capture automatiquement ici : l'utilisateur peut
    // restaurer l'ecran via le bouton "Ecran + micro".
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

        // Permission micro : necessaire pour la surveillance audio (le parent
        // ecoute le bebe). Si elle est refusee, l'app fonctionne quand meme en
        // mode visuel seul (capture d'ecran) : le micro sera simplement inactif.
        // Sur Android 13+, on n'envoie la demande micro qu'une fois la demande
        // notification resolue (un seul dialogue systeme a la fois) : elle est
        // enchainee dans onRequestPermissionsResult.
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED && !notifRequested) {
            pendingPermissionRequests++;
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.RECORD_AUDIO},
                    MIC_PERMISSION_REQUEST_CODE);
        }
    }

    private void startAudioOnly() {
        Intent serviceIntent = new Intent(this, ScreenCaptureService.class);
        serviceIntent.putExtra(ScreenCaptureService.EXTRA_AUDIO_ONLY, true);
        startForegroundService(serviceIntent);

        Toast.makeText(this, "Surveillance audio active", Toast.LENGTH_SHORT).show();
        finish();
    }

    // Exemption de l'optimisation de la batterie : sur beaucoup de
    // constructeurs (Xiaomi, Samsung, Huawei, Oppo...), le gestionnaire de
    // batterie tue les apps en arriere-plan meme quand un service en
    // avant-plan tourne, ce qui coupe la surveillance. L'exemption reduit
    // fortement ce risque.
    private void requestBatteryOptimizationExemption() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm == null) return;

        if (pm.isIgnoringBatteryOptimizations(getPackageName())) {
            Toast.makeText(this, "Deja exempte des optimisations de batterie",
                    Toast.LENGTH_SHORT).show();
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
            Toast.makeText(this, "Ouverture des reglages de batterie...", Toast.LENGTH_SHORT).show();
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {
                Log.w(TAG, "Impossible d'ouvrir les reglages de batterie");
            }
        }
    }

    // Met a jour le libelle du bouton "Rester actif" selon que l'app est deja
    // exemptee ou non (appele a l'ouverture et au retour des reglages).
    private void updateStayActiveButton() {
        Button btnStayActive = findViewById(R.id.btnStayActive);
        if (btnStayActive == null) return;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        boolean exempt = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        btnStayActive.setText(exempt ? "Rester actif (deja exempte)" : "Rester actif");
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
            Intent serviceIntent = new Intent(this, ScreenCaptureService.class);
            serviceIntent.putExtra("resultCode", resultCode);
            serviceIntent.putExtra("data", data);
            startForegroundService(serviceIntent);

            Toast.makeText(this, "BabyMonitor actif", Toast.LENGTH_SHORT).show();
            finish();

        } else {
            // Capture refusee : on reste sur l'ecran d'accueil pour permettre de
            // reessayer (bouton "Ecran + micro") ou de choisir le mode
            // "Micro seul", au lieu de fermer l'app.
            Toast.makeText(this, "Capture refusee. Reessaie avec les boutons.", Toast.LENGTH_LONG).show();
        }
    }
}
