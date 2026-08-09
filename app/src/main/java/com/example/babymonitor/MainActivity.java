package com.example.babymonitor;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

public class MainActivity extends AppCompatActivity {

    private static final int REQUEST_CODE = 100;
    private static final int NOTIF_PERMISSION_REQUEST_CODE = 200;
    private static final int MIC_PERMISSION_REQUEST_CODE = 300;
    private MediaProjectionManager projectionManager;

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
        btnFull.setOnClickListener(v -> startActivityForResult(
                projectionManager.createScreenCaptureIntent(), REQUEST_CODE));

        // Mode "micro seul" : demarre le service directement, sans capture
        // d'ecran ni dialogue systeme. L'ecoute audio fonctionne alors de facon
        // independante de la projection (elle ne s'arrete pas si la projection
        // est coupee par le systeme).
        Button btnAudio = findViewById(R.id.btnAudioOnly);
        btnAudio.setOnClickListener(v -> startAudioOnly());
    }

    private void requestPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    NOTIF_PERMISSION_REQUEST_CODE);
        }

        // Permission micro : necessaire pour la surveillance audio (le parent
        // ecoute le bebe). Si elle est refusee, l'app fonctionne quand meme en
        // mode visuel seul (capture d'ecran) : le micro sera simplement inactif.
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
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

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);

        // Android n'affiche qu'un dialogue de permission a la fois : la demande
        // micro est donc enchainee ici, une fois la permission notification
        // resolue, pour ne pas etre silencieusement ignoree (API 33+).
        if (requestCode == NOTIF_PERMISSION_REQUEST_CODE
                && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.RECORD_AUDIO},
                    MIC_PERMISSION_REQUEST_CODE);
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
            Toast.makeText(this, "Capture refusee. Relance l'app.", Toast.LENGTH_LONG).show();
            finish();
        }
    }
}
