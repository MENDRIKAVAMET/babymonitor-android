package com.example.babymonitor;

import android.Manifest;
import android.app.ActivityManager;
import android.app.AlarmManager;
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

    private boolean autoLaunchHandled = false;

    private int pendingPermissionRequests = 0;
    private boolean launchPending = false;

    private boolean consentLaunchRequested = false;

    private boolean batteryExemptionRequested = false;

    // La demande d'alarme exacte est proposee une seule fois (persiste) : sans
    // elle, sur Android 14+ la relance par alarme du ServiceRestarter ne
    // declenche pas l'exemption de demarrage de service en avant-plan.
    private boolean exactAlarmRequested = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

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
        maybeRequestExactAlarm();
    }

    private void maybeAutoStartSurveillance() {
        if (autoLaunchHandled) return;
        autoLaunchHandled = true;

        if (isScreenCaptureServiceRunning()) {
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
            launchPending = true;
            return;
        }

        launchScreenCaptureConsent();
    }

    private void launchScreenCaptureConsent() {
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (isFinishing() || isDestroyed()) return;
            if (isScreenCaptureServiceRunning() && !ScreenCaptureService.isAudioOnlyMode(this)) {
                return;
            }
            if (consentLaunchRequested) return;
            consentLaunchRequested = true;
            startActivityForResult(
                    projectionManager.createScreenCaptureIntent(), REQUEST_CODE);
        }, 250);
    }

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

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED && !notifRequested) {
            pendingPermissionRequests++;
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.RECORD_AUDIO},
                    MIC_PERMISSION_REQUEST_CODE);
        }
    }

    private void openOemAutoStartSettings() {
        SharedPreferences prefs = getSharedPreferences(ScreenCaptureService.PREFS_NAME, MODE_PRIVATE);
        if (prefs.getBoolean("oem_guidance_shown", false)) return;
        prefs.edit().putBoolean("oem_guidance_shown", true).apply();

        String manufacturer = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.toLowerCase(Locale.US);
        Intent target = null;
        if (manufacturer.contains("huawei") || manufacturer.contains("honor")) {
            target = new Intent().setClassName("com.huawei.systemmanager",
                    "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity");
        } else if (manufacturer.contains("xiaomi") || manufacturer.contains("redmi")) {
            target = new Intent().setClassName("com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity");
        } else if (manufacturer.contains("oppo") || manufacturer.contains("realme")) {
            target = new Intent().setClassName("com.coloros.safecenter",
                    "com.coloros.safecenter.startupapp.StartupAppListActivity");
        } else if (manufacturer.contains("vivo") || manufacturer.contains("iqoo")) {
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
        if (target == null) return;

        target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(target);
            Toast.makeText(this,
                    "Autorise le demarrage automatique et desactive l'optimisation batterie pour BabyMonitor : sinon le service peut etre coupe par le gestionnaire de batterie.",
                    Toast.LENGTH_LONG).show();
        } catch (Exception ignored) {
        }
    }

    private void maybeRequestBatteryExemption() {
        if (batteryExemptionRequested) return;
        batteryExemptionRequested = true;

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
            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Exception e) {
            Log.w(TAG, "Ouverture des reglages de batterie a la place...");
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {
                Log.w(TAG, "Impossible d'ouvrir les reglages de batterie");
            }
        }
    }

    // NOUVEAU : demande la permission SCHEDULE_EXACT_ALARM (Android 12+). Sans
    // elle, sur Android 14+ la relance par alarme du ServiceRestarter se rabat
    // sur une alarme inexacte qui N'OCTROIE PAS l'exemption de demarrage d'un
    // service en avant-plan depuis l'arriere-plan : la surveillance ne repart
    // plus apres un balayage des recents.
    private void maybeRequestExactAlarm() {
        if (exactAlarmRequested) return;
        exactAlarmRequested = true;

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return;
        }

        AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;

        if (am.canScheduleExactAlarms()) {
            Log.i(TAG, "Alarmes exactes deja autorisees");
            return;
        }

        SharedPreferences prefs = getSharedPreferences(ScreenCaptureService.PREFS_NAME, MODE_PRIVATE);
        if (prefs.getBoolean("exact_alarm_asked", false)) return;
        prefs.edit().putBoolean("exact_alarm_asked", true).apply();

        try {
            Intent intent = new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                    Uri.parse("package:" + getPackageName()));
            startActivity(intent);
            Toast.makeText(this,
                    "Autorise \"Alarmes et rappels\" pour BabyMonitor : indispensable pour relancer la surveillance automatiquement.",
                    Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Log.w(TAG, "Ecran de demande d'alarme exacte indisponible : " + e.getMessage());
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);

        if (requestCode == NOTIF_PERMISSION_REQUEST_CODE
                && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED) {
            pendingPermissionRequests++;
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.RECORD_AUDIO},
                    MIC_PERMISSION_REQUEST_CODE);
        }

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
            ContextCompat.startForegroundService(this, serviceIntent);

            Toast.makeText(this, "BabyMonitor actif", Toast.LENGTH_SHORT).show();
            finish();

            new Handler(Looper.getMainLooper()).postDelayed(this::openOemAutoStartSettings, 1500);

        } else {
            Toast.makeText(this, "Capture refusee : la surveillance ne fonctionne pas sans ce consentement. Relance l'app pour reessayer.", Toast.LENGTH_LONG).show();
        }
    }
}