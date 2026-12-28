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
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

/** Setup izin, koneksi STB, dan status agen. Kontrol Start/Stop ada di overlay. */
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
        overlayCheck.setChecked(AgentSettings.overlayVisible(this));
        overlayCheck.setOnCheckedChangeListener((v, checked) -> {
            AgentSettings.setOverlayVisible(this, checked);
            if (checked) ensureOverlay(true);
            else OverlayController.hide();
        });

        stbUrlEdit.setText(AgentSettings.stbUrl(this, "ws://192.168.50.106:8765/ws"));
        sideSpinner.setSelection(AgentSettings.whiteBottom(this) ? 0 : 1);

        findViewById(R.id.btnPerm).setOnClickListener(v -> requestPermissions());
        findViewById(R.id.btnCapture).setOnClickListener(v -> requestCapture());
        findViewById(R.id.btnStop).setOnClickListener(v -> {
            AgentController.stop();
            stopService(new Intent(this, ScreenCaptureService.class));
        });

        AgentController.setStatusListener(this);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        }
        ensureOverlay();
    }

    @Override
    protected void onResume() {
        super.onResume();
        AgentController.setStatusListener(this);
        overlayCheck.setChecked(AgentSettings.overlayVisible(this));
        String ver;
        try { ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
        catch (Exception e) { ver = "?"; }
        appendStatus("v" + ver + " | Aksesibilitas: " + (isAccessibilityOn() ? "AKTIF" : "BELUM")
                + " | Overlay: " + (Settings.canDrawOverlays(this) ? "AKTIF" : "BELUM")
                + " | Agen: " + (AgentController.isRunning() ? "JALAN" : "MATI"));
        ensureOverlay();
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

    /** Overlay Start/Stop tampil sesuai pilihan user (bisa ditutup lewat "×"). */
    private void ensureOverlay() {
        ensureOverlay(false);
    }

    private void ensureOverlay(boolean force) {
        if (!Settings.canDrawOverlays(this)) return;
        if (OverlayController.isShown()) return;
        OverlayController.show(this, AgentController::toggleAgent, force);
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

    private void requestCapture() {
        if (!isAccessibilityOn()) {
            Toast.makeText(this, "Aksesibilitas belum aktif", Toast.LENGTH_LONG).show();
            return;
        }
        if (overlayCheck.isChecked() && !Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Izin overlay belum aktif (matikan centang atau beri izin)", Toast.LENGTH_LONG).show();
            return;
        }
        // Consent MediaProjection polos; agen TIDAK langsung jalan — tunggu tombol Start di overlay.
        try {
            Intent consent = mpm.createScreenCaptureIntent();
            startActivityForResult(consent, REQ_CAPTURE);
        } catch (Throwable t) {
            appendStatus("Consent MediaProjection gagal: " + t.getMessage()
                    + " — memakai fallback Accessibility");
            onCaptureReady();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_CAPTURE) return;
        if (resultCode == RESULT_OK && data != null) {
            Intent svc = new Intent(this, ScreenCaptureService.class);
            svc.putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode);
            svc.putExtra(ScreenCaptureService.EXTRA_DATA, data);
            startForegroundService(svc);
        } else {
            appendStatus("Consent MediaProjection ditolak — memakai fallback Accessibility.takeScreenshot");
        }
        onCaptureReady();
    }

    /** Tangkap layar aktif; mulai agen + auto-kalibrasi saat tombol Start di overlay ditekan. */
    private void onCaptureReady() {
        AgentSettings.setStbUrl(this, stbUrlEdit.getText().toString().trim());
        AgentSettings.setWhiteBottom(this, sideSpinner.getSelectedItemPosition() == 0);
        ensureOverlay();
        appendStatus("Tangkap layar siap — tekan 'Start agen' di overlay (langsung auto-kalibrasi)");
        Toast.makeText(this, "Tekan 'Start agen' di overlay", Toast.LENGTH_LONG).show();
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
