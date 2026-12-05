package com.yi360.remote;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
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
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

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
        ScrollView scroll = new ScrollView(this);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(16 * getResources().getDisplayMetrics().density);
        page.setPadding(padding, padding, padding, padding);
        scroll.addView(page);
        setContentView(scroll);
        ViewCompat.setOnApplyWindowInsetsListener(scroll, (view, insets) -> {
            androidx.core.graphics.Insets bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });

        TextView title = new TextView(this);
        title.setText("Camera Wi-Fi and RTSP");
        title.setTextSize(24);
        page.addView(title);
        ssid = field(page, "Wi-Fi network name", InputType.TYPE_CLASS_TEXT);
        password = field(page, "Wi-Fi password", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setSaveEnabled(false);
        scan = button(page, "Find the camera by Bluetooth", this::requestScan);
        cancel = button(page, "Cancel Bluetooth setup", () -> {
            provisioner.cancel();
            onError("Bluetooth setup cancelled.");
        });
        cancel.setEnabled(false);
        devices = new LinearLayout(this);
        devices.setOrientation(LinearLayout.VERTICAL);
        page.addView(devices);
        status = new TextView(this);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setText("Turn on the camera and enter the Wi-Fi network it should join.");
        page.addView(status);
        button(page, "Open Android Wi-Fi settings",
            () -> startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS)));
        stream = button(page, "Start RTSP preview", this::toggleStream);
        stream.setEnabled(false);
        address = new TextView(this);
        address.setTextIsSelectable(true);
        page.addView(address);
        copy = button(page, "Copy RTSP address", () -> {
            ClipData clip = ClipData.newPlainText("Camera RTSP", streamUrl);
            if (Build.VERSION.SDK_INT >= 33 && URI.create(streamUrl).getRawUserInfo() != null) {
                PersistableBundle extras = new PersistableBundle();
                extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
                clip.getDescription().setExtras(extras);
            }
            ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(clip);
        });
        copy.setEnabled(false);
        forget = button(page, "Forget pending preview", this::confirmForgetPreview);
        forget.setVisibility(View.GONE);
        scan.setEnabled(false);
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
            status.setText("A previous RTSP preview may still be running at " + pendingHost
                + ". Rejoin the camera's Wi-Fi network to stop it.");
        } else {
            scan.setEnabled(true);
            if (savedIp != null && CameraWifiProvisioner.isCameraIpv4(savedIp)) {
                cameraIp = savedIp;
                stream.setEnabled(true);
                status.setText("Start the RTSP preview on the same Wi-Fi, or pair again if the camera disconnected.");
            }
        }
    }

    private EditText field(LinearLayout parent, String hint, int inputType) {
        EditText text = new EditText(this);
        text.setInputType(inputType);
        text.setHint(hint);
        text.setSingleLine();
        parent.addView(text);
        return text;
    }

    private Button button(LinearLayout parent, String title, Runnable action) {
        Button button = new Button(this);
        button.setText(title);
        button.setOnClickListener(view -> action.run());
        parent.addView(button);
        return button;
    }

    private void requestScan() {
        if (ssid.length() == 0) {
            ssid.setError("Enter the Wi-Fi network name");
            return;
        }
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
        cameraIp = null;
        stream.setEnabled(false);
        devices.removeAllViews();
        scan.setEnabled(false);
        cancel.setEnabled(true);
        status.setText("Looking for nearby YI cameras…");
        provisioner.scan();
    }

    @Override public void onDevice(BluetoothDevice device, String name) {
        if (destroyed) return;
        button(devices, name, () -> {
            if (ssid.length() == 0) {
                ssid.setError("Enter the Wi-Fi network name");
                return;
            }
            devices.removeAllViews();
            scan.setEnabled(false);
            status.setText("Waiting for the camera to join Wi-Fi. Confirm on the camera if prompted.");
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
        status.setText("Camera joined Wi-Fi. Connect this phone to the same network, then start the RTSP preview.");
    }

    @Override public void onError(String message) {
        if (destroyed) return;
        devices.removeAllViews();
        scan.setEnabled(!streamBusy && !stopPending && streamUrl == null);
        cancel.setEnabled(false);
        status.setText(message);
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
    }

    private void stopActiveStream() throws Exception {
        session.stop(host -> PreviewActivator.stop(host, cameraNetwork(host).getSocketFactory()));
    }

    private void confirmForgetPreview() {
        new AlertDialog.Builder(this)
            .setTitle("Forget pending preview?")
            .setMessage("Use this after you have turned the camera off. It clears the saved preview address.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Forget", (dialog, button) -> {
                streamBusy = true;
                stream.setEnabled(false);
                forget.setVisibility(View.GONE);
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
