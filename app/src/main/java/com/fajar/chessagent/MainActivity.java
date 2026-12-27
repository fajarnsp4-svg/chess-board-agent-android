package com.fajar.chessagent;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.app.AlertDialog;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

/** Setup izin, koneksi STB, kalibrasi, dan status agen. */
public final class MainActivity extends Activity implements AgentController.StatusListener {
    private static final int REQ_CAPTURE = 1001;
    private static final int REQ_OVERLAY = 1002;
    private static final int REQ_NOTIF = 1003;

    private EditText stbUrlEdit;
    private Spinner sideSpinner;
    private CheckBox overlayCheck;
    private TextView statusText;
    private android.media.projection.MediaProjectionManager mpm;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        mpm = (android.media.projection.MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);

        stbUrlEdit = findViewById(R.id.stbUrl);
        sideSpinner = findViewById(R.id.sideSpinner);
        overlayCheck = findViewById(R.id.overlayCheck);
        statusText = findViewById(R.id.statusText);

        stbUrlEdit.setText(AgentSettings.stbUrl(this, "ws://192.168.50.106:8765/ws"));
        sideSpinner.setSelection(AgentSettings.whiteBottom(this) ? 0 : 1);

        findViewById(R.id.btnPerm).setOnClickListener(v -> requestPermissions());
        findViewById(R.id.btnCapture).setOnClickListener(v -> requestCapture());
        findViewById(R.id.btnPickChess).setOnClickListener(v -> pickChessApp());
        findViewById(R.id.btnCalibrate).setOnClickListener(v -> {
            if (ScreenCaptureService.lastFrame == null) {
                Toast.makeText(this, "Aktifkan tangkap layar dulu", Toast.LENGTH_SHORT).show();
                return;
            }
            Toast.makeText(this,
                    "Buka dulu aplikasi catur (biarkan papan terlihat), lalu tekan tombol mengambang 'Kalibrasi 4 sudut' di pojok kanan atas. "
                            + "Jangan dari layar ini, karena akan menangkap layar agen.", Toast.LENGTH_LONG).show();
        });
        findViewById(R.id.btnStop).setOnClickListener(v -> {
            AgentController.stop();
            stopService(new Intent(this, ScreenCaptureService.class));
        });

        AgentController.setStatusListener(this);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        AgentController.setStatusListener(this);
        String ver;
        try { ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
        catch (Exception e) { ver = "?"; }
        appendStatus("v" + ver + " | Aksesibilitas: " + (isAccessibilityOn() ? "AKTIF" : "BELUM")
                + " | Overlay: " + (Settings.canDrawOverlays(this) ? "AKTIF" : "BELUM")
                + " | Agen: " + (AgentController.isRunning() ? "JALAN" : "MATI"));
    }

    @Override
    protected void onDestroy() {
        AgentController.setStatusListener(null);
        super.onDestroy();
    }

    private boolean isAccessibilityOn() {
        String list = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (list == null) return false;
        ComponentName cn = new ComponentName(this, AgentAccessibilityService.class);
        return list.contains(cn.flattenToString()) || list.contains(cn.flattenToShortString());
    }

    private void requestPermissions() {
        if (!isAccessibilityOn()) {
            appendStatus("Buka Setelan → Aksesibilitas → Chess Board Agent → aktifkan");
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        }
        if (!Settings.canDrawOverlays(this)) {
            if (Build.VERSION.SDK_INT >= 23) {
                Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivityForResult(i, REQ_OVERLAY);
            }
        }
        Toast.makeText(this, "Beri kedua izin lalu tekan tombol 2", Toast.LENGTH_LONG).show();
    }

    /** Pilih app catur yang akan dibuka otomatis sebelum kalibrasi / eksekusi. */
    private void pickChessApp() {
        java.util.List<String> pkgs = AgentController.launcherPackages(this);
        if (pkgs.isEmpty()) {
            Toast.makeText(this, "Tidak ada app dengan launcher terlihat", Toast.LENGTH_LONG).show();
            return;
        }
        android.content.pm.PackageManager pm = getPackageManager();
        String[] labels = new String[pkgs.size()];
        for (int i = 0; i < pkgs.size(); i++) {
            String label = "";
            try {
                android.content.pm.ApplicationInfo ai = pm.getApplicationInfo(pkgs.get(i), 0);
                CharSequence l = pm.getApplicationLabel(ai);
                if (l != null) label = l.toString();
            } catch (Exception ignored) { }
            labels[i] = label + " (" + pkgs.get(i) + ")";
        }
        String chosen = AgentSettings.chessPackage(this);
        int sel = pkgs.indexOf(chosen);
        new AlertDialog.Builder(this)
                .setTitle("Pilih app catur")
                .setSingleChoiceItems(labels, Math.max(0, sel), (d, which) -> {
                    String pkg = pkgs.get(which);
                    AgentSettings.setChessPackage(this, pkg);
                    Toast.makeText(this, "App catur dipilih: " + labels[which], Toast.LENGTH_LONG).show();
                    appendStatus("App catur dipilih: " + pkg);
                    d.dismiss();
                    if (AgentController.isRunning()) AgentController.bringChessAppToFront(this);
                })
                .setNegativeButton("Batal", null)
                .show();
    }

    private void requestCapture() {
        if (!isAccessibilityOn()) {
            Toast.makeText(this, "Aksesibilitas belum aktif", Toast.LENGTH_LONG).show();
            return;
        }
        if (overlayCheck.isChecked() && !Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Izin overlay belum aktif (matikan centang atau beri izin)", Toast.LENGTH_LONG).show();
            return;
        }
        // Android 14+: paksa tangkap seluruh layar (bukan satu app saja) agar papan
        // & aplikasi lawan tetap terlihat saat agen berpindah aplikasi.
        android.content.Intent captureIntent = Build.VERSION.SDK_INT >= 34
                ? mpm.createScreenCaptureIntent(
                        android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
                : mpm.createScreenCaptureIntent();
        startActivityForResult(captureIntent, REQ_CAPTURE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null) {
            String url = stbUrlEdit.getText().toString().trim();
            boolean whiteBottom = sideSpinner.getSelectedItemPosition() == 0;
            Intent i = new Intent(this, ScreenCaptureService.class);
            i.putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode);
            i.putExtra(ScreenCaptureService.EXTRA_DATA, data);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
            AgentController.start(this, url, whiteBottom);
            AgentController.bringChessAppToFront(this);
            if (overlayCheck.isChecked()) {
            OverlayController.show(this,
                    () -> {
                        // Beri waktu user pindah ke app catur, lalu bekukan frame papan.
                        OverlayController.hide();
                        Toast.makeText(MainActivity.this,
                                "Buka app catur sekarang — frame papan diambil 3 detik lagi…",
                                Toast.LENGTH_LONG).show();
                        ScreenCaptureService.requestFreshPreview();
                        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                            ScreenCaptureService.frozenFrame = ScreenCaptureService.lastFrame;
                            ScreenCaptureService.frozenFrameFullW = ScreenCaptureService.lastFrameFullW;
                            ScreenCaptureService.frozenFrameFullH = ScreenCaptureService.lastFrameFullH;
                            CalibrationOverlay.show(MainActivity.this);
                        }, 3000);
                    },
                    AgentController::requestAutoCalibrate,
                    () -> {
                        AgentController.stop();
                        stopService(new Intent(this, ScreenCaptureService.class));
                    });
        }
        }
    }

    @Override
    public void onStatus(String message) {
        appendStatus(message);
    }

    private void appendStatus(String msg) {
        runOnUiThread(() -> {
            String cur = statusText.getText().toString();
            String next = msg + (cur.isEmpty() ? "" : "\n" + cur);
            String[] lines = next.split("\n", -1);
            StringBuilder sb = new StringBuilder();
            int limit = Math.min(lines.length, 25);
            for (int i = 0; i < limit; i++) {
                if (i > 0) sb.append('\n');
                sb.append(lines[i]);
            }
            statusText.setText(sb.toString());
        });
    }
}
