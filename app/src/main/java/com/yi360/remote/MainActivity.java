package com.yi360.remote;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.AttributeSet;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.rtsp.RtspMediaSource;
import androidx.media3.exoplayer.video.spherical.SphericalGLSurfaceView;
import androidx.media3.ui.PlayerView;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.button.MaterialButtonToggleGroup;
import com.google.android.material.materialswitch.MaterialSwitch;

import java.util.Locale;
import java.util.concurrent.ExecutorService;

/** Camera home, with every command serialized so viewfinder shutdown precedes capture. */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
public class MainActivity extends Activity {
    private final ExecutorService cameraQueue = RemoteApplication.CAMERA_CONTROL;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private LinearLayout page;
    private ScrollView homeScroll;
    private MaterialToolbar toolbar;
    private View connection, captureControls, previewFrame, emptyPreview, previewActions;
    private MaterialButton startButton, fullscreenButton, resetButton, shutter, timerButton, photoModeButton, videoModeButton;
    private MaterialSwitch flat;
    private TextView status, cameraInfo, deviceStatus, recordingClock, shutterLabel, emptyLabel;
    private boolean countingDown;
    private volatile boolean openingScreen;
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
        String battery = lastBatteryPercent == null ? "" : "Battery " + lastBatteryPercent + "%";
        String storage = lastSdUsedPercent == null ? "" : "Storage " + lastSdUsedPercent + "% used";
        deviceStatus.setText(battery + (!battery.isEmpty() && !storage.isEmpty() ? "  ·  " : "") + storage);
        deviceStatus.setVisibility(lastConnected && deviceStatus.length() > 0 ? View.VISIBLE : View.GONE);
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
        return activityVisible && !openingScreen && !cameraBusy && !recording
            && !starting && player == null && !previewWanted;
    }
    private void showConnection(boolean connected) {
        lastConnected = connected;
        cameraInfo.setText(connected ? "Camera connected" : "Camera disconnected");
        deviceStatus.setVisibility(connected && deviceStatus.length() > 0 ? View.VISIBLE : View.GONE);
    }

    private void status(String message) {
        status.setText(message);
        status.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void buildHome() {
        setContentView(R.layout.activity_camera_home);
        LinearLayout root = findViewById(R.id.home_root);
        RemoteUi.insets(this, root);
        toolbar = RemoteUi.toolbar(this, getString(R.string.home_title), false);
        root.addView(toolbar, 0);
        toolbarAction(R.string.home_gallery, R.drawable.home_gallery, GalleryActivity.class);
        toolbarAction(R.string.home_settings, R.drawable.home_settings, SettingsActivity.class);

        homeScroll = findViewById(R.id.home_scroll);
        page = findViewById(R.id.home_page);
        connection = findViewById(R.id.home_connection);
        cameraInfo = findViewById(R.id.home_camera_info);
        deviceStatus = findViewById(R.id.home_device_status);
        findViewById(R.id.home_wifi).setOnClickListener(v -> openScreen(new Intent(Settings.ACTION_WIFI_SETTINGS)));
        status = findViewById(R.id.home_status);
        previewContainer = findViewById(R.id.home_player);
        previewFrame = findViewById(R.id.home_frame);
        emptyPreview = findViewById(R.id.home_empty);
        emptyLabel = findViewById(R.id.home_empty_label);
        startButton = findViewById(R.id.home_start_preview);
        startButton.setOnClickListener(v -> startPreview());
        previewActions = findViewById(R.id.home_preview_actions);
        findViewById(R.id.home_stop_preview).setOnClickListener(v -> stopPreview());
        fullscreenButton = findViewById(R.id.home_full);
        fullscreenButton.setOnClickListener(v -> setFullscreen(!fullScreen));
        resetButton = findViewById(R.id.home_reset);
        resetButton.setOnClickListener(v -> setPreviewProjection(true));
        flat = findViewById(R.id.home_flat);
        flat.setOnCheckedChangeListener((button, checked) -> {
            setPreviewProjection(!checked);
            resetButton.setEnabled(!checked);
        });
        setPreviewProjection(true);

        captureControls = findViewById(R.id.home_capture_controls);
        recordingClock = findViewById(R.id.home_recording_clock);
        shutterLabel = findViewById(R.id.home_shutter_label);
        shutter = findViewById(R.id.home_shutter);
        shutter.setOnClickListener(v -> capture());
        MaterialButtonToggleGroup modes = findViewById(R.id.home_modes);
        photoModeButton = findViewById(R.id.home_photo_mode);
        videoModeButton = findViewById(R.id.home_video_mode);
        modes.addOnButtonCheckedListener((group, id, checked) -> {
            if (checked) {
                videoMode = id == R.id.home_video_mode;
                updateCaptureButton();
            }
        });
        timerButton = findViewById(R.id.home_timer);
        timerButton.setOnClickListener(v -> {
            PopupMenu menu = new PopupMenu(this, timerButton);
            menu.getMenu().add(0, 0, 0, R.string.home_timer_off);
            for (int seconds : new int[]{5, 10, 30}) {
                menu.getMenu().add(0, seconds, seconds, seconds + " seconds");
            }
            menu.setOnMenuItemClickListener(item -> {
                photoDelaySeconds = item.getItemId();
                timerButton.setText(photoDelaySeconds == 0 ? getString(R.string.home_timer_off) : "Timer: " + photoDelaySeconds + " s");
                return true;
            });
            menu.show();
        });
        updateCaptureButton();
        homeScroll.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if (fullScreen && bottom - top != oldBottom - oldTop) resizeFullscreenPreview();
        });
        status.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if (fullScreen && bottom - top != oldBottom - oldTop) resizeFullscreenPreview();
        });
    }

    private void toolbarAction(int label, int icon, Class<? extends Activity> destination) {
        Drawable drawable = getDrawable(icon).mutate();
        drawable.setTint(RemoteUi.color(this, com.google.android.material.R.attr.colorOnSurface));
        MenuItem item = toolbar.getMenu().add(label);
        item.setIcon(drawable);
        item.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
        item.setOnMenuItemClickListener(action -> {
            openScreen(new Intent(this, destination));
            return true;
        });
    }

    private void openScreen(Intent intent) {
        if (openingScreen) return;
        openingScreen = true;
        ++countdownGeneration;
        countingDown = false;
        stopPreview();
        updateCaptureButton();
        cameraQueue.execute(this::closeIdleSession);
        startActivity(intent);
    }

    public static final class PreviewContainer extends FrameLayout {
        public PreviewContainer(Context context, AttributeSet attrs) {
            super(context, attrs);
        }

        @Override public boolean dispatchTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) getParent().requestDisallowInterceptTouchEvent(true);
            boolean handled = super.dispatchTouchEvent(event);
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                getParent().requestDisallowInterceptTouchEvent(false);
            }
            return handled;
        }
    }

    private void updatePreviewControls() {
        boolean attached = player != null;
        previewContainer.setVisibility(attached ? View.VISIBLE : View.GONE);
        emptyPreview.setVisibility(attached ? View.GONE : View.VISIBLE);
        emptyLabel.setText(recording ? "Recording on camera" : starting ? "Starting preview…" : getString(R.string.home_viewfinder_off));
        startButton.setVisibility(recording || starting ? View.GONE : View.VISIBLE);
        startButton.setEnabled(!cameraBusy && !openingScreen);
        previewActions.setVisibility(starting || attached ? View.VISIBLE : View.GONE);
        flat.setVisibility(attached ? View.VISIBLE : View.GONE);
        resetButton.setVisibility(attached ? View.VISIBLE : View.GONE);
        fullscreenButton.setVisibility(attached ? View.VISIBLE : View.GONE);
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
        int action = !videoMode ? R.string.home_take_photo
            : recording ? R.string.home_stop_video : R.string.home_start_video;
        shutter.setContentDescription(getString(action));
        shutterLabel.setText(action);
        shutter.setIconResource(!videoMode ? R.drawable.home_camera : recording ? R.drawable.home_stop : R.drawable.home_record);
        int color = RemoteUi.color(this, videoMode
            ? androidx.appcompat.R.attr.colorError : androidx.appcompat.R.attr.colorPrimary);
        int icon = RemoteUi.color(this, videoMode
            ? com.google.android.material.R.attr.colorOnError : com.google.android.material.R.attr.colorOnPrimary);
        shutter.setBackgroundTintList(ColorStateList.valueOf(color));
        shutter.setIconTint(ColorStateList.valueOf(icon));
        boolean available = !cameraBusy && !countingDown && !openingScreen;
        shutter.setEnabled(available);
        timerButton.setVisibility(videoMode ? View.GONE : View.VISIBLE);
        timerButton.setEnabled(available);
        photoModeButton.setEnabled(available && !recording);
        videoModeButton.setEnabled(available);
        recordingClock.setVisibility(recording ? View.VISIBLE : View.GONE);
        updatePreviewControls();
    }
    private void capture() {
        if (recording && !videoMode) { status("Stop recording before taking a photo"); return; }
        final int command = videoMode ? (recording ? 514 : 513) : 769;
        if (command == 769 && photoDelaySeconds > 0) {
            final int runId = ++countdownGeneration;
            countingDown = true;
            updateCaptureButton();
            countdown(runId, photoDelaySeconds);
        } else sendCommand(command);
    }
    private void countdown(int runId, int secondsLeft) {
        if (runId != countdownGeneration || isFinishing() || isDestroyed()) return;
        if (secondsLeft <= 0) {
            countingDown = false;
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
        updateCaptureButton();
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
            } finally { runOnUiThread(() -> { cameraBusy = false; updateCaptureButton(); }); }
        });
    }
    private void startPreview() {
        if (starting || player != null || cameraBusy || openingScreen) return;
        if (recording) { status("Stop recording before starting preview"); return; }
        previewWanted = true;
        starting = true; final int id = ++generation;
        updatePreviewControls();
        status("Connecting to the viewfinder…");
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
            updatePreviewControls();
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
        if (player != null) {
            previewView.setPlayer(null); player.release(); player = null;
        }
        if (fullScreen) setFullscreen(false);
        updatePreviewControls();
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
    private void setFullscreen(boolean enabled) {
        fullScreen = enabled;
        toolbar.setVisibility(enabled ? View.GONE : View.VISIBLE);
        connection.setVisibility(enabled ? View.GONE : View.VISIBLE);
        captureControls.setVisibility(enabled ? View.GONE : View.VISIBLE);
        int padding = enabled ? 0 : RemoteUi.dp(this, 16);
        page.setPadding(padding, padding, padding, padding);
        fullscreenButton.setIconResource(enabled ? R.drawable.home_exit_full : R.drawable.ic_gallery_fullscreen);
        fullscreenButton.setContentDescription(getString(enabled ? R.string.home_exit_full : R.string.home_full));
        setRequestedOrientation(enabled ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            : ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        if (enabled) {
            homeScroll.scrollTo(0, 0);
            resizeFullscreenPreview();
        } else {
            previewFrame.getLayoutParams().height = RemoteUi.dp(this, 216);
            previewFrame.requestLayout();
        }
    }

    private void resizeFullscreenPreview() {
        int height = Math.max(RemoteUi.dp(this, 96), homeScroll.getHeight() - previewActions.getHeight()
            - (status.getVisibility() == View.VISIBLE ? status.getHeight() + RemoteUi.dp(this, 8) : 0));
        if (previewFrame.getLayoutParams().height != height) {
            previewFrame.getLayoutParams().height = height;
            previewFrame.requestLayout();
        }
    }
    @Override public void onBackPressed() {
        if (fullScreen) { setFullscreen(false); return; }
        super.onBackPressed();
    }
    @Override protected void onResume() {
        super.onResume();
        activityVisible = true;
        openingScreen = false;
        updateCaptureButton();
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
        countingDown = false;
        updateCaptureButton();
        stopPreview(); super.onStop();
    }
    @Override protected void onDestroy() {
        ui.removeCallbacks(timerUpdate); ui.removeCallbacks(heartbeat); stopPreview();
        cameraQueue.execute(this::closeIdleSession); super.onDestroy();
    }
}
