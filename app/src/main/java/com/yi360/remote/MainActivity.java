package com.yi360.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.PopupMenu;
import android.widget.CheckBox;
import android.widget.ProgressBar;
import android.content.SharedPreferences;
import android.net.Network;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.rtsp.RtspMediaSource;
import androidx.media3.exoplayer.video.spherical.SphericalGLSurfaceView;
import androidx.media3.ui.PlayerView;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Camera home, with every command serialized so viewfinder shutdown precedes capture. */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
public class MainActivity extends Activity {
    private static final int BG = 0xff101820, PANEL = 0xff1b2938, ACCENT = 0xff4bd7e7;
    private static final int WHITE = Color.WHITE, SUBTLE = 0xffb7c5d5;
    private final ExecutorService cameraQueue = Executors.newSingleThreadExecutor();
    private final ExecutorService background = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private LinearLayout page, previewPanel, nonPreviewControls;
    private TextView status, cameraInfo, recordingClock, batteryIndicator, storageIndicator;
    private Button previewToggle, shutter, videoButton, timerButton;
    private ScrollView homeScroll;
    private volatile boolean activityVisible = false, cameraBusy = false, previewWanted = false;
    // Automatic persistent idle TCP keepalive with the proven authenticated fallback.
    private volatile boolean keepaliveInProgress = false;
    private PreviewActivator.IdleSession idleSession;
    private int persistentFailures = 0;
    private long lastStatusRead = 0;
    // Cached status survives idle control-session reconnects. Unsupported replies
    // remain visibly unavailable instead of becoming fictional percentages.
    private Integer lastBatteryPercent, lastSdUsedPercent;
    private int successfulKeepaliveTicks = 0;
    private long firstIdleConnectedAt = 0;
    private long nextPersistentRetry = 0;
    private boolean lastConnected = false;
    private volatile boolean pendingPreviewStart = false;
    private static final long HEARTBEAT_INTERVAL_MS = 20000L;
    private int consecutiveFailures = 0;
    private int rtspRetries = 0;
    private static final int MAX_RTSP_RETRIES = 3;
    /** Keep the existing authenticated socket while idle. All work is serialized. */
    private final Runnable heartbeat = new Runnable() {
        @Override public void run() {
            if (!activityVisible || isFinishing() || isDestroyed()) return;
            if (shouldHeartbeat()) cameraQueue.execute(() -> {
                if (!shouldHeartbeat()) { closeIdleSession(); return; }
                keepaliveInProgress = true;
                boolean online = false;
                try {
                    // Retry a persistent session periodically even after a previous failure;
                    // don't permanently switch to beeping authentication on one bad response.
                    if (persistentFailures < 2 || System.currentTimeMillis() >= nextPersistentRetry) {
                        if (idleSession == null) {
                            idleSession = new PreviewActivator.IdleSession();
                            firstIdleConnectedAt = System.currentTimeMillis();
                            CameraDebugLog.add(thisActivity(), "v0.10.1 idle TCP session connected");
                        }
                        idleSession.heartbeat();
                        online = true;
                        ++successfulKeepaliveTicks;
                        if (successfulKeepaliveTicks == 1 || successfulKeepaliveTicks % 3 == 0)
                            CameraDebugLog.add(thisActivity(), "v0.10.1 idle keepalive tick "
                                + successfulKeepaliveTicks + " OK; session age "
                                + ((System.currentTimeMillis() - firstIdleConnectedAt) / 1000) + "s");
                        persistentFailures = 0;
                        consecutiveFailures = 0;
                        // Query through the SAME authenticated socket; no logout/login cycle.
                        if (shouldHeartbeat() && System.currentTimeMillis() - lastStatusRead >= 30000L) {
                            lastStatusRead = System.currentTimeMillis();
                            PreviewActivator.DeviceStatus data = idleSession.readDeviceStatus(
                                message -> CameraDebugLog.add(thisActivity(), "v0.10.1 status: " + message));
                            runOnUiThread(() -> { if (activityVisible) showDeviceStatus(data); });
                        }
                    } else {
                        // If the persistent control channel was rejected, first test camera
                        // availability without creating a new beeping authentication session.
                        try {
                            PreviewActivator.httpPing();
                            online = true;
                        } catch (Exception httpError) {
                            // Reauthentication remains an explicit availability fallback.
                            PreviewActivator.ping();
                            online = true;
                        }
                        consecutiveFailures = 0;
                    }
                } catch (Exception ex) {
                    CameraDebugLog.add(thisActivity(), "v0.10.1 idle session failure: "
                        + ex.getClass().getSimpleName() + ": " + ex.getMessage());
                    closeIdleSession();
                    persistentFailures++;
                    nextPersistentRetry = System.currentTimeMillis() + 120000L;
                    try {
                        if (shouldHeartbeat()) {
                            // Avoid 20-second repeated camera beeps when HTTP is still reachable.
                            try { PreviewActivator.httpPing(); }
                            catch (Exception httpFailure) { PreviewActivator.ping(); }
                            online = true;
                            consecutiveFailures = 0;
                        }
                    } catch (Exception ignored) { consecutiveFailures++; }
                } finally { keepaliveInProgress = false; }
                final boolean connected = online;
                runOnUiThread(() -> { if (activityVisible) showConnection(connected); });
            });
            ui.postDelayed(this, HEARTBEAT_INTERVAL_MS);
        }
    };
    /** Only call from serialized cameraQueue. */
    private android.content.Context thisActivity() { return MainActivity.this; }
    private void closeIdleSession() {
        if (idleSession != null) {
            idleSession.close(); idleSession = null;
        }
    }
    private void showDeviceStatus(PreviewActivator.DeviceStatus data) {
        if (data != null) {
            if (data.batteryPercent != null) lastBatteryPercent = data.batteryPercent;
            if (data.sdUsedPercent != null) lastSdUsedPercent = data.sdUsedPercent;
        }
        if (batteryIndicator != null) batteryIndicator.setText("▣ " +
            (lastBatteryPercent == null ? "--" : lastBatteryPercent + "%"));
        if (storageIndicator != null) storageIndicator.setText("▤ SD " +
            (lastSdUsedPercent == null ? "--" : lastSdUsedPercent + "% used"));
    }
    private PlayerView previewView;
    private FrameLayout previewContainer;
    private ExoPlayer player;
    private int generation = 0;
    private volatile boolean starting = false, recording = false;
    private boolean fullScreen = false, videoMode = false;
    private int photoDelaySeconds = 0;
    private int countdownGeneration = 0;
    private long recordingStartedAt = 0;
    private final Runnable timerUpdate = new Runnable() {
        @Override public void run() {
            if (recording && recordingClock != null) {
                long s = (System.currentTimeMillis() - recordingStartedAt) / 1000;
                recordingClock.setText(String.format(Locale.US, "REC  %02d:%02d", s / 60, s % 60));
                ui.postDelayed(this, 1000);
            }
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        buildHome();
    }
    private boolean shouldHeartbeat() {
        return activityVisible && !cameraBusy && !recording
            && !starting && player == null && !previewWanted;
    }
    private void showConnection(boolean connected) {
        if (cameraInfo == null) return;
        lastConnected = connected;
        cameraInfo.setText(connected ? "● CAMERA CONNECTED  •  192.168.42.1"
            : "○ CAMERA DISCONNECTED  •  Check YI Wi-Fi");
        cameraInfo.setTextColor(connected ? 0xff65e7b3 : SUBTLE);
    }
    private void enableInsets(View content, int baseBottomDp) {
        ViewCompat.setOnApplyWindowInsetsListener(content, (view, insets) -> {
            int bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom;
            int top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top;
            // Respect Android's status bar so the heading never overlaps system icons.
            view.setPadding(view.getPaddingLeft(), dp(3) + top, view.getPaddingRight(), dp(baseBottomDp) + bottom);
            return insets;
        });
        ViewCompat.requestApplyInsets(content);
    }
    private int dp(int x) { return (int)(x * getResources().getDisplayMetrics().density + .5f); }
    private TextView text(String text, int sp, int color) {
        TextView t = new TextView(this); t.setText(text); t.setTextSize(sp); t.setTextColor(color);
        t.setPadding(dp(4), dp(8), dp(4), dp(8)); return t;
    }
    private Button button(String label) {
        Button b = new Button(this); b.setAllCaps(false); b.setText(label);
        b.setTextColor(WHITE); b.setBackgroundTintList(android.content.res.ColorStateList.valueOf(PANEL)); return b;
    }
    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this); l.setOrientation(LinearLayout.VERTICAL); return l;
    }
    private void status(String message) { if (status != null) status.setText(message); }
    private void buildHome() {
        ScrollView scroll = new ScrollView(this); homeScroll = scroll; scroll.setFillViewport(true);
        page = column(); page.setPadding(dp(14), dp(6), dp(14), dp(8)); page.setBackgroundColor(BG);
        scroll.addView(page); setContentView(scroll); enableInsets(page, 12);
        TextView brand = text("◉  YI 360 REMOTE", 23, WHITE);
        brand.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        brand.setGravity(Gravity.CENTER);
        brand.setPadding(dp(4), dp(3), dp(4), dp(3));
        page.addView(brand);
        LinearLayout deviceRow = new LinearLayout(this); deviceRow.setOrientation(LinearLayout.HORIZONTAL);
        page.addView(deviceRow);
        batteryIndicator = text("▣ --", 15, ACCENT);
        storageIndicator = text("▤ SD --", 15, ACCENT);
        deviceRow.addView(batteryIndicator, new LinearLayout.LayoutParams(0, dp(34), 1));
        deviceRow.addView(storageIndicator, new LinearLayout.LayoutParams(0, dp(34), 1));
        cameraInfo = text("●  Checking camera connection...", 13, SUBTLE); page.addView(cameraInfo);
        status = text("Ready to connect to the camera", 13, SUBTLE); page.addView(status);

        previewPanel = column(); previewPanel.setBackgroundColor(PANEL); previewPanel.setPadding(dp(4), dp(4), dp(4), dp(8));
        page.addView(previewPanel);
        // A touch begun inside the panorama must never scroll its parent ScrollView.
        // Dispatch to Media3 unchanged; do not override the spherical renderer's touch listener.
        previewContainer = new FrameLayout(this) {
            @Override public boolean dispatchTouchEvent(MotionEvent event) {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    ViewGroup parent = (ViewGroup)getParent();
                    if (parent != null) parent.requestDisallowInterceptTouchEvent(true);
                }
                boolean handled = super.dispatchTouchEvent(event);
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    ViewGroup parent = (ViewGroup)getParent();
                    if (parent != null) parent.requestDisallowInterceptTouchEvent(false);
                }
                return handled;
            }
        };
        previewPanel.addView(previewContainer, new LinearLayout.LayoutParams(-1, dp(208)));
        setPreviewProjection(true);
        CheckBox flat = new CheckBox(this);
        flat.setText("Show original flat image"); flat.setTextColor(WHITE);
        previewPanel.addView(flat);
        LinearLayout previewActions = new LinearLayout(this); previewActions.setOrientation(LinearLayout.HORIZONTAL);
        previewPanel.addView(previewActions);
        previewToggle = button("Preview ON"); previewActions.addView(previewToggle, new LinearLayout.LayoutParams(0, dp(54), 1));
        previewToggle.setOnClickListener(v -> {
            if (previewWanted || starting || player != null) stopPreview(); else startPreview();
        });
        Button fullButton = button("⛶ Fullscreen"); previewActions.addView(fullButton, new LinearLayout.LayoutParams(0, dp(54), 1));
        fullButton.setOnClickListener(v -> toggleFullscreen());
        Button resetButton = button("↺ Reset"); previewActions.addView(resetButton, new LinearLayout.LayoutParams(0, dp(54), 1));
        resetButton.setOnClickListener(v -> setPreviewProjection(true));
        flat.setOnCheckedChangeListener((button, checked) -> {
            setPreviewProjection(!checked);
            resetButton.setEnabled(!checked);
        });

        nonPreviewControls = column(); page.addView(nonPreviewControls);
        recordingClock = text("", 15, 0xffff6464); nonPreviewControls.addView(recordingClock);
        LinearLayout mode = new LinearLayout(this); nonPreviewControls.addView(mode);
        Button photoMode = button("PHOTO"); mode.addView(photoMode, new LinearLayout.LayoutParams(0, dp(52), 1));
        Button switchVideoMode = button("VIDEO"); mode.addView(switchVideoMode, new LinearLayout.LayoutParams(0, dp(52), 1));
        photoMode.setOnClickListener(v -> {
            if (recording) { status("Stop recording before switching to photo mode"); return; }
            videoMode = false; updateCaptureButton();
        });
        switchVideoMode.setOnClickListener(v -> { videoMode = true; updateCaptureButton(); });
        LinearLayout captureRow = new LinearLayout(this);
        captureRow.setOrientation(LinearLayout.HORIZONTAL);
        nonPreviewControls.addView(captureRow);
        shutter = button("●  TAKE PHOTO"); captureRow.addView(shutter, new LinearLayout.LayoutParams(0, dp(76), 1));
        shutter.setTextSize(19); shutter.setOnClickListener(v -> capture());
        videoButton = shutter;
        timerButton = button("⏱ Off"); timerButton.setTextSize(13);
        captureRow.addView(timerButton, new LinearLayout.LayoutParams(dp(98), dp(76)));
        timerButton.setOnClickListener(v -> {
            PopupMenu menu = new PopupMenu(this, timerButton);
            menu.getMenu().add(0, 0, 0, "Timer off");
            menu.getMenu().add(0, 5, 1, "5 seconds");
            menu.getMenu().add(0, 10, 2, "10 seconds");
            menu.getMenu().add(0, 30, 3, "30 seconds");
            menu.setOnMenuItemClickListener(item -> {
                photoDelaySeconds = item.getItemId();
                timerButton.setText(photoDelaySeconds == 0 ? "⏱ Off" : "⏱ " + photoDelaySeconds + "s");
                return true;
            });
            menu.show();
        });
        LinearLayout nav = new LinearLayout(this); nonPreviewControls.addView(nav);
        Button gallery = button("▦ Gallery"); nav.addView(gallery, new LinearLayout.LayoutParams(0, dp(64), 1));
        Button settings = button("⚙ Settings"); nav.addView(settings, new LinearLayout.LayoutParams(0, dp(64), 1));
        gallery.setTextSize(17); settings.setTextSize(17);
        gallery.setOnClickListener(v -> { stopPreview(); startActivity(new Intent(this, GalleryActivity.class)); });
        settings.setOnClickListener(v -> { stopPreview(); showSettings(); });
        updateCaptureButton(); showConnection(false);
    }

    private void setPreviewProjection(boolean spherical) {
        PlayerView next = spherical
            ? (PlayerView) getLayoutInflater().inflate(R.layout.preview_player, previewContainer, false)
            : new PlayerView(this);
        if (spherical) {
            ((SphericalGLSurfaceView) next.getVideoSurfaceView()).setUseSensorRotation(false);
        }
        next.setUseController(false);
        next.setKeepScreenOn(true);
        previewContainer.addView(next, new FrameLayout.LayoutParams(-1, -1));
        if (activityVisible) next.onResume();
        // The touch orientation belongs to the surface. Keep decoding the same RTSP session.
        if (player != null) {
            PlayerView.switchTargetView(player, previewView, next);
        }
        if (previewView != null) {
            if (activityVisible) previewView.onPause();
            previewContainer.removeView(previewView);
        }
        previewView = next;
    }
    private void updateCaptureButton() {
        if (shutter == null) return;
        shutter.setText(videoMode ? (recording ? "■  STOP RECORDING" : "●  START VIDEO") : "●  TAKE PHOTO");
        if (timerButton != null) timerButton.setVisibility(videoMode ? View.GONE : View.VISIBLE);
        shutter.setBackgroundTintList(android.content.res.ColorStateList.valueOf(videoMode ? 0xff9a3040 : 0xff087b91));
    }
    private void capture() {
        if (recording && !videoMode) { status("Stop recording before taking a photo"); return; }
        final int command = videoMode ? (recording ? 514 : 513) : 769;
        if (command == 769 && photoDelaySeconds > 0) {
            final int runId = ++countdownGeneration;
            shutter.setEnabled(false);
            countdown(runId, photoDelaySeconds);
        } else sendCommand(command);
    }
    private void countdown(int runId, int secondsLeft) {
        if (runId != countdownGeneration || isFinishing() || isDestroyed()) return;
        if (secondsLeft <= 0) {
            shutter.setEnabled(true);
            sendCommand(769);
            return;
        }
        status("Taking photo in " + secondsLeft + "...");
        ui.postDelayed(() -> countdown(runId, secondsLeft - 1), 1000);
    }
    private void sendCommand(int command) {
        boolean wasActive = stopLocalPreview();
        if (command != 769) previewWanted = false;
        final boolean resumeAfterPhoto = command == 769 && wasActive && previewWanted;
        cameraBusy = true;
        status(wasActive ? "Releasing preview before capture..." : "Sending camera command...");
        shutter.setEnabled(false);
        cameraQueue.execute(() -> {
            try {
                closeIdleSession();
                if (wasActive) PreviewActivator.stop();
                PreviewActivator.command(command);
                runOnUiThread(() -> {
                    if (command == 513 || command == 514) {
                        recording = command == 513;
                        if (recording) { recordingStartedAt = System.currentTimeMillis(); ui.post(timerUpdate); }
                        else { ui.removeCallbacks(timerUpdate); recordingClock.setText(""); }
                    }
                    updateCaptureButton(); status(command == 769 ? "Photo captured" : (recording ? "Recording started" : "Recording stopped"));
                    if (resumeAfterPhoto && activityVisible && previewWanted && !isFinishing()) {
                        status("Photo saved; resuming panorama preview...");
                        ui.postDelayed(() -> {
                            if (activityVisible && previewWanted && !recording && !starting && player == null) startPreview();
                        }, 800);
                    }
                });
            } catch (Exception ex) {
                runOnUiThread(() -> { previewWanted = false; status("Camera error: " + ex.getMessage()); });
            } finally { runOnUiThread(() -> { cameraBusy = false; shutter.setEnabled(true); }); }
        });
    }
    private void startPreview() {
        if (starting || player != null) return;
        if (recording) { status("Stop recording before starting preview"); return; }
        previewWanted = true;
        starting = true; final int id = ++generation;
        previewToggle.setText("Preview OFF"); status("Activating camera live viewfinder...");
        rtspRetries = 0;
        cameraQueue.execute(() -> {
            try {
                closeIdleSession();
                String uri = PreviewActivator.enable();
                runOnUiThread(() -> {
                    if (id != generation || !previewWanted || isFinishing() || isDestroyed()) return;
                    starting = false;
                    showConnection(true);
                    openRtspPlayer(uri, id);
                });
            } catch (Exception ex) {
                runOnUiThread(() -> { if (id == generation) stopPreview("Preview activation failed: " + ex.getMessage()); });
            }
        });
    }
    /** Retry RTSP only; do NOT re-authenticate or tear down the camera on buffering errors. */
    private void openRtspPlayer(String uri, int id) {
        if (id != generation || !previewWanted || isFinishing() || isDestroyed()) return;
        if (player != null) { previewView.setPlayer(null); player.release(); player = null; }
        try {
            ExoPlayer candidate = new ExoPlayer.Builder(this).build();
            player = candidate;
            previewView.setPlayer(candidate);
            candidate.addListener(new Player.Listener() {
                @Override public void onPlaybackStateChanged(int state) {
                    if (id != generation || player != candidate) return;
                    if (state == Player.STATE_READY) { rtspRetries = 0; status("Live preview connected"); }
                    else if (state == Player.STATE_BUFFERING) status("Connecting to camera video stream...");
                }
                @Override public void onPlayerError(PlaybackException error) {
                    if (id != generation || player != candidate || !previewWanted) return;
                    if (rtspRetries < MAX_RTSP_RETRIES) {
                        int attempt = ++rtspRetries;
                        status("Retrying video stream (" + attempt + "/" + MAX_RTSP_RETRIES + ")...");
                        // Wait for camera viewfinder to finish bringing its RTSP endpoint up.
                        ui.postDelayed(() -> {
                            if (id == generation && previewWanted && player == candidate)
                                openRtspPlayer(uri, id);
                        }, 1000L * attempt);
                    } else {
                        stopPreview("RTSP connection failed: " + error.getErrorCodeName());
                    }
                }
            });
            candidate.setMediaSource(new RtspMediaSource.Factory().setForceUseRtpTcp(true)
                .createMediaSource(MediaItem.fromUri(uri)));
            candidate.prepare(); candidate.play();
        } catch (Exception ex) {
            stopPreview("Preview stream error: " + ex.getMessage());
        }
    }

    private boolean stopLocalPreview() {
        boolean active = starting || player != null;
        ++generation; starting = false;
        if (previewToggle != null) previewToggle.setText("Preview ON");
        if (player != null) {
            previewView.setPlayer(null); player.release(); player = null;
        }
        return active;
    }
    private void stopPreview() {
        stopPreview(null);
    }
    private void stopPreview(String failure) {
        previewWanted = false;
        if (!stopLocalPreview() && failure == null) return;
        final int id = generation;
        status(failure == null ? "Releasing camera viewfinder..." : failure);
        cameraQueue.execute(() -> {
            String message = failure;
            try {
                closeIdleSession();
                PreviewActivator.stop();
                if (message == null) message = "Preview OFF; camera released";
            } catch (Exception ex) {
                String releaseError = "Viewfinder shutdown error: " + ex.getMessage();
                message = failure == null ? releaseError : failure + "\n" + releaseError;
            }
            final String result = message;
            runOnUiThread(() -> { if (id == generation) status(result); });
        });
    }
    private void toggleFullscreen() {
        fullScreen = !fullScreen;
        nonPreviewControls.setVisibility(fullScreen ? View.GONE : View.VISIBLE);
        for (int i = 0; i < page.getChildCount(); i++) {
            View child = page.getChildAt(i);
            if (child != previewPanel && child != nonPreviewControls && child != status)
                child.setVisibility(fullScreen ? View.GONE : View.VISIBLE);
        }
        previewContainer.getLayoutParams().height = fullScreen ?
            Math.max(dp(300), getResources().getDisplayMetrics().heightPixels - dp(140)) : dp(220);
        previewContainer.requestLayout();
        setRequestedOrientation(fullScreen ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            : ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
    }
    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        if (fullScreen && previewView != null) {
            previewContainer.getLayoutParams().height = Math.max(dp(240),
                getResources().getDisplayMetrics().heightPixels - dp(125));
            previewContainer.requestLayout();
        }
    }
    private void checkCameraConnection() {
        if (!shouldHeartbeat()) return;
        cameraQueue.execute(() -> {
            if (!shouldHeartbeat()) return;
            boolean connected;
            try { PreviewActivator.httpPing(); connected = true; }
            catch (Exception ignored) { connected = false; }
            final boolean online = connected;
            runOnUiThread(() -> showConnection(online));
        });
    }
    private void showSettings() {
        ScrollView scroller = new ScrollView(this);
        LinearLayout settings = column(); settings.setPadding(dp(20), dp(18), dp(20), dp(20));
        settings.setBackgroundColor(BG); scroller.addView(settings);
        TextView title = text("Settings", 24, WHITE); title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        settings.addView(title);
        settings.addView(text("CAMERA INFORMATION", 13, ACCENT));
        TextView cameraDetails = text("Connect to camera Wi-Fi, then tap Refresh camera information.", 15, SUBTLE);
        settings.addView(cameraDetails);
        Button refresh = button("↻ Refresh camera information"); settings.addView(refresh,
            new LinearLayout.LayoutParams(-1, dp(56)));
        refresh.setOnClickListener(v -> {
            cameraDetails.setText("Reading camera information..."); refresh.setEnabled(false);
            cameraQueue.execute(() -> {
                String details;
                try { closeIdleSession(); details = PreviewActivator.readCameraInfo(); }
                catch (Exception ex) { details = "Unable to read camera information: " + ex.getMessage(); }
                final String result = details;
                runOnUiThread(() -> { cameraDetails.setText(result); refresh.setEnabled(true); });
            });
        });
        settings.addView(text("CONNECTION", 13, ACCENT));
        Button network = button("Camera Wi-Fi / RTSP");
        settings.addView(network, new LinearLayout.LayoutParams(-1, dp(56)));
        network.setOnClickListener(v -> startActivity(new Intent(this, CameraNetworkActivity.class)));
        Button wifi = button("Open Android Wi-Fi settings"); settings.addView(wifi, new LinearLayout.LayoutParams(-1, dp(56)));
        wifi.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS)));
        Button copy = button("Copy camera Wi-Fi password"); settings.addView(copy, new LinearLayout.LayoutParams(-1, dp(56)));
        copy.setOnClickListener(v -> {
            ClipboardManager clipboard = (ClipboardManager)getSystemService(Context.CLIPBOARD_SERVICE);
            clipboard.setPrimaryClip(ClipData.newPlainText("YI password", "1234567890"));
            android.widget.Toast.makeText(this, "Password copied", android.widget.Toast.LENGTH_SHORT).show();
        });
        settings.addView(text("APP", 13, ACCENT));
        settings.addView(text("Version: " + BuildConfig.VERSION_NAME + "\nDownloads: DCIM/Yi360", 14, SUBTLE));
        TextView updateStatus = text("Updates require internet access", 12, SUBTLE); settings.addView(updateStatus);
        Button updates = button("Check for app updates"); settings.addView(updates, new LinearLayout.LayoutParams(-1, dp(56)));
        updates.setOnClickListener(v -> AppUpdater.checkForUpdate(this, updateStatus));
        Button close = button("Done"); settings.addView(close, new LinearLayout.LayoutParams(-1, dp(56)));
        AlertDialog dialog = new AlertDialog.Builder(this).setView(scroller).create();
        close.setOnClickListener(v -> { dialog.dismiss(); checkCameraConnection(); });
        dialog.show();
        // Refresh automatically once on opening; unknown commands are reported as unavailable.
        refresh.performClick();
    }
    @Override public void onBackPressed() {
        if (fullScreen) { toggleFullscreen(); return; }
        super.onBackPressed();
    }
    @Override protected void onResume() {
        super.onResume();
        activityVisible = true;
        previewView.onResume();
        // Refresh on the first idle connection instead of waiting for a timer.
        lastStatusRead = 0;
        ui.removeCallbacks(heartbeat);
        ui.post(heartbeat);
    }
    @Override protected void onPause() {
        activityVisible = false;
        previewView.onPause();
        ui.removeCallbacks(heartbeat);
        cameraQueue.execute(this::closeIdleSession);
        super.onPause();
    }
    @Override protected void onStop() {
        ++countdownGeneration;
        if (shutter != null) shutter.setEnabled(true);
        stopPreview(); super.onStop();
    }
    @Override protected void onDestroy() {
        ui.removeCallbacks(timerUpdate); ui.removeCallbacks(heartbeat); stopPreview();
        cameraQueue.execute(this::closeIdleSession); cameraQueue.shutdown(); background.shutdownNow(); super.onDestroy();
    }
}
