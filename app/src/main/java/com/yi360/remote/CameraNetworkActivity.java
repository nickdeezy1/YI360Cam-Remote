package com.yi360.remote;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothDevice;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.PersistableBundle;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputLayout;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class CameraNetworkActivity extends Activity implements CameraWifiProvisioner.Listener {
    private static final ExecutorService CAMERA_QUEUE = Executors.newSingleThreadExecutor();
    private LanRtspSession session;
    private CameraWifiProvisioner provisioner;
    private LinearLayout devices;
    private View setupCard, previewCard, progress;
    private TextView hostLabel;
    private TextInputLayout ssidLayout;
    private Button change;
    private boolean editingNetwork;
    private EditText ssid;
    private EditText password;
    private Button scan;
    private Button cancel;
    private Button stream;
    private Button copy;
    private Button forget;
    private TextView status;
    private TextView address;
    private String cameraIp;
    private String streamUrl;
    private boolean stopPending;
    private boolean streamBusy;
    private boolean destroyed;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        provisioner = new CameraWifiProvisioner(this, this);
        SharedPreferences recovery = getSharedPreferences("lan_rtsp_preview", MODE_PRIVATE);
        session = new LanRtspSession(new LanRtspSession.Store() {
            @Override public String readHost() {
                String host = recovery.getString("pending_host", null);
                return host != null && CameraWifiProvisioner.isCameraIpv4(host) ? host : null;
            }

            @Override public boolean writeHost(String host) {
                String previous = readHost();
                if (recovery.edit().putString("pending_host", host).commit()) return true;
                recovery.edit().putString("pending_host", previous).apply();
                return false;
            }
        });
        setContentView(R.layout.camera_network);
        LinearLayout root = findViewById(R.id.network_root);
        root.addView(RemoteUi.toolbar(this, "Camera Wi-Fi", true), 0);
        RemoteUi.insets(this, root);
        setupCard = findViewById(R.id.network_setup);
        previewCard = findViewById(R.id.network_preview);
        progress = findViewById(R.id.network_progress);
        status = findViewById(R.id.network_status);
        hostLabel = findViewById(R.id.network_camera_ip);
        ssidLayout = findViewById(R.id.network_ssid_layout);
        ssid = findViewById(R.id.network_ssid);
        password = findViewById(R.id.network_password);
        scan = findViewById(R.id.network_scan);
        cancel = findViewById(R.id.network_cancel);
        devices = findViewById(R.id.network_devices);
        stream = findViewById(R.id.network_stream);
        address = findViewById(R.id.network_address);
        copy = findViewById(R.id.network_copy);
        forget = findViewById(R.id.network_forget);
        change = findViewById(R.id.network_change);
        change.setOnClickListener(v -> {
            editingNetwork = !editingNetwork;
            updatePanels();
        });
        scan.setOnClickListener(v -> requestScan());
        cancel.setOnClickListener(v -> {
            provisioner.cancel();
            onError("Bluetooth setup cancelled.");
        });
        findViewById(R.id.network_settings).setOnClickListener(v ->
            startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS)));
        stream.setOnClickListener(v -> toggleStream());
        forget.setOnClickListener(v -> confirmForgetPreview());
        copy.setOnClickListener(v -> {
            ClipData clip = ClipData.newPlainText("Camera RTSP", streamUrl);
            if (Build.VERSION.SDK_INT >= 33 && URI.create(streamUrl).getRawUserInfo() != null) {
                PersistableBundle extras = new PersistableBundle();
                extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
                clip.getDescription().setExtras(extras);
            }
            ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(clip);
            if (Build.VERSION.SDK_INT < 33) {
                android.widget.Toast.makeText(this, "RTSP address copied", android.widget.Toast.LENGTH_SHORT).show();
            }
        });
        String savedIp = state == null ? null : state.getString("cameraIp");
        CAMERA_QUEUE.execute(() -> {
            String pendingHost = session.pendingHost();
            runOnUiThread(() -> restoreStreamControls(pendingHost, savedIp));
        });
    }

    private void restoreStreamControls(String pendingHost, String savedIp) {
        if (destroyed) return;
        if (pendingHost != null) {
            cameraIp = pendingHost;
            stopPending = true;
            stream.setText("Stop RTSP preview");
            stream.setEnabled(true);
            forget.setVisibility(View.VISIBLE);
            status.setText("A previous preview may still be running. Rejoin the camera's Wi-Fi network to stop it.");
        } else {
            scan.setEnabled(true);
            if (savedIp != null && CameraWifiProvisioner.isCameraIpv4(savedIp)) {
                cameraIp = savedIp;
                stream.setEnabled(true);
                status.setText("Start the RTSP preview on the same Wi-Fi, or pair again if the camera disconnected.");
            }
        }
        updatePanels();
    }

    private void updatePanels() {
        boolean paired = cameraIp != null;
        boolean configuring = !paired || editingNetwork;
        setupCard.setVisibility(configuring ? View.VISIBLE : View.GONE);
        previewCard.setVisibility(configuring ? View.GONE : View.VISIBLE);
        hostLabel.setText(paired ? "Camera IP · " + cameraIp : "");
        change.setVisibility(paired && !streamBusy && !stopPending && streamUrl == null ? View.VISIBLE : View.GONE);
        change.setText(editingNetwork ? "Back to preview" : "Set up Wi-Fi again");
        cancel.setVisibility(cancel.isEnabled() ? View.VISIBLE : View.GONE);
        address.setVisibility(streamUrl != null ? View.VISIBLE : View.GONE);
        copy.setVisibility(streamUrl != null ? View.VISIBLE : View.GONE);
        boolean waiting = streamBusy || (cancel.isEnabled() && devices.getChildCount() == 0);
        progress.setVisibility(waiting ? View.VISIBLE : View.GONE);
    }

    private boolean hasNetworkName() {
        if (ssid.length() != 0) {
            ssidLayout.setError(null);
            return true;
        }
        ssidLayout.setError("Enter the Wi-Fi network name");
        ssid.requestFocus();
        return false;
    }

    private void requestScan() {
        if (!hasNetworkName()) return;
        String[] permissions = Build.VERSION.SDK_INT >= 31
            ? new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT}
            : new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION};
        for (String permission : permissions) {
            if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(permissions, 1);
                return;
            }
        }
        beginScan();
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code != 1) return;
        for (int result : results) {
            if (result != PackageManager.PERMISSION_GRANTED) {
                status.setText("Permission is needed to find and connect to the camera.");
                return;
            }
        }
        if (results.length != 0) beginScan();
    }

    private void beginScan() {
        if (streamBusy || stopPending || streamUrl != null) return;
        WindowCompat.getInsetsController(getWindow(), ssid).hide(WindowInsetsCompat.Type.ime());
        cameraIp = null;
        stream.setEnabled(false);
        devices.removeAllViews();
        scan.setEnabled(false);
        cancel.setEnabled(true);
        editingNetwork = false;
        status.setText("Looking for nearby YI cameras…");
        updatePanels();
        provisioner.scan();
    }

    @Override public void onDevice(BluetoothDevice device, String name) {
        if (destroyed) return;
        MaterialButton choice = new MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
        choice.setText(name);
        devices.addView(choice);
        status.setText("Select the camera to connect to Wi-Fi.");
        updatePanels();
        choice.setOnClickListener(v -> {
            if (!hasNetworkName()) return;
            devices.removeAllViews();
            scan.setEnabled(false);
            status.setText("Waiting for the camera to join Wi-Fi. Confirm on the camera if prompted.");
            updatePanels();
            provisioner.connect(device, ssid.getText().toString(), password.getText().toString());
            password.getText().clear();
        });
    }

    @Override public void onConnected(String ip) {
        if (destroyed) return;
        cameraIp = ip;
        stream.setEnabled(true);
        scan.setEnabled(!streamBusy && !stopPending && streamUrl == null);
        cancel.setEnabled(false);
        editingNetwork = false;
        status.setText("Camera joined Wi-Fi. Connect this phone to the same network, then start the RTSP preview.");
        updatePanels();
    }

    @Override public void onError(String message) {
        if (destroyed) return;
        devices.removeAllViews();
        scan.setEnabled(!streamBusy && !stopPending && streamUrl == null);
        cancel.setEnabled(false);
        status.setText(message);
        updatePanels();
    }

    private void toggleStream() {
        if (cameraIp == null) return;
        String host = cameraIp;
        boolean start = streamUrl == null && !stopPending;
        streamBusy = true;
        stream.setEnabled(false);
        scan.setEnabled(false);
        copy.setEnabled(false);
        forget.setVisibility(View.GONE);
        status.setText(start ? "Starting the camera viewfinder…" : "Stopping the camera viewfinder…");
        updatePanels();
        CAMERA_QUEUE.execute(() -> {
            try {
                if (start) {
                    Network network = cameraNetwork(host);
                    String url = session.start(host,
                        beforeStart -> PreviewActivator.enable(host, network.getSocketFactory(), beforeStart));
                    runOnUiThread(() -> showStream(url));
                } else {
                    stopActiveStream();
                    runOnUiThread(() -> showStream(null));
                }
            } catch (Exception failure) {
                String pendingHost = session.pendingHost();
                runOnUiThread(() -> {
                    if (destroyed) return;
                    boolean needsStop = pendingHost != null;
                    if (needsStop) cameraIp = pendingHost;
                    streamBusy = false;
                    stopPending = needsStop;
                    stream.setEnabled(true);
                    stream.setText(needsStop ? "Stop RTSP preview" : "Start RTSP preview");
                    scan.setEnabled(!needsStop);
                    copy.setEnabled(streamUrl != null);
                    forget.setVisibility(needsStop ? View.VISIBLE : View.GONE);
                    updatePanels();
                    if (start && needsStop) {
                        status.setText("Could not confirm RTSP startup. The viewfinder may be running. Use Stop RTSP preview.");
                    } else if (start) {
                        status.setText("Could not start RTSP. Check that the phone and camera are on the same Wi-Fi.");
                    } else {
                        status.setText("Could not stop the camera viewfinder. Check the Wi-Fi connection and retry.");
                    }
                });
            }
        });
    }

    private void showStream(String url) {
        if (destroyed) return;
        streamBusy = false;
        stopPending = false;
        streamUrl = url;
        address.setText(url);
        copy.setEnabled(url != null);
        forget.setVisibility(View.GONE);
        scan.setEnabled(url == null);
        stream.setEnabled(true);
        stream.setText(url == null ? "Start RTSP preview" : "Stop RTSP preview");
        status.setText(url == null ? "RTSP preview stopped."
            : "Open this address in VLC or OBS on the same network.");
        updatePanels();
    }

    private void stopActiveStream() throws Exception {
        session.stop(host -> PreviewActivator.stop(host, cameraNetwork(host).getSocketFactory()));
    }

    private void confirmForgetPreview() {
        new MaterialAlertDialogBuilder(this)
            .setTitle("Forget pending preview?")
            .setMessage("Use this after you have turned the camera off. It clears the saved preview address.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Forget", (dialog, button) -> {
                streamBusy = true;
                stream.setEnabled(false);
                forget.setVisibility(View.GONE);
                updatePanels();
                CAMERA_QUEUE.execute(() -> {
                    try {
                        session.forget();
                        runOnUiThread(() -> {
                            if (destroyed) return;
                            cameraIp = null;
                            showStream(null);
                            stream.setEnabled(false);
                            status.setText("Saved preview cleared. Find the camera to set up Wi-Fi again.");
                        });
                    } catch (IOException failure) {
                        runOnUiThread(() -> {
                            if (destroyed) return;
                            streamBusy = false;
                            stream.setEnabled(true);
                            forget.setVisibility(View.VISIBLE);
                            status.setText("Unable to clear the saved preview. Try again.");
                            updatePanels();
                        });
                    }
                });
            }).show();
    }

    private Network cameraNetwork(String host) throws IOException {
        InetAddress camera = InetAddress.getByName(host);
        ConnectivityManager manager = getSystemService(ConnectivityManager.class);
        for (Network network : manager.getAllNetworks()) {
            NetworkCapabilities capabilities = manager.getNetworkCapabilities(network);
            if (capabilities == null || !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
            LinkProperties props = manager.getLinkProperties(network);
            if (props == null) continue;
            for (RouteInfo route : props.getRoutes()) {
                InetAddress gateway = route.getGateway();
                if ((gateway == null || gateway.isAnyLocalAddress())
                    && !route.isDefaultRoute() && route.matches(camera)) return network;
            }
        }
        throw new IOException("The camera is not on the phone's Wi-Fi subnet");
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("cameraIp", cameraIp);
    }

    @Override protected void onDestroy() {
        destroyed = true;
        boolean finishing = isFinishing();
        CAMERA_QUEUE.execute(() -> {
            if (finishing && session.startedHere()) {
                try { stopActiveStream(); } catch (Exception ignored) { }
            }
            runOnUiThread(provisioner::cancel);
        });
        super.onDestroy();
    }
}
