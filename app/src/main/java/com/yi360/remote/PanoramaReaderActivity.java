package com.yi360.remote;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MenuItem;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.progressindicator.LinearProgressIndicator;

import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Common navigation, fullscreen mode and original-file download for both panorama readers. */
abstract class PanoramaReaderActivity extends Activity {
    private static final int PICK_FILE = 1;
    private final ExecutorService downloads = Executors.newSingleThreadExecutor();
    protected FrameLayout canvas;
    protected String cameraUrl;
    private MaterialToolbar toolbar;
    private MaterialButton exitFullscreen, retry;
    private LinearLayout message;
    private LinearProgressIndicator loading;
    private TextView status;
    private MenuItem download;
    private boolean fullscreen;

    protected boolean buildReader(Bundle state) {
        cameraUrl = getIntent().getStringExtra("camera_url");
        try { MediaTransfer.validate(cameraUrl); }
        catch (IOException ex) { finish(); return false; }
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        setContentView(root);
        RemoteUi.insets(this, root);
        toolbar = RemoteUi.toolbar(this, MediaTransfer.name(cameraUrl), true);
        toolbar.setNavigationContentDescription("Back to gallery");
        root.addView(toolbar);
        download = action("Download original", R.drawable.ic_gallery_download, this::save);
        action("Fullscreen", R.drawable.ic_gallery_fullscreen, () -> setFullscreen(true));
        loading = new LinearProgressIndicator(this);
        loading.setIndeterminate(true);
        root.addView(loading, -1, dp(4));
        canvas = new FrameLayout(this);
        canvas.setBackgroundColor(android.graphics.Color.BLACK);
        root.addView(canvas, new LinearLayout.LayoutParams(-1, 0, 1));
        message = new LinearLayout(this);
        message.setOrientation(LinearLayout.VERTICAL);
        message.setPadding(dp(16), dp(8), dp(16), dp(8));
        status = new TextView(this);
        status.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        message.addView(status);
        retry = new MaterialButton(this); retry.setText("Try again");
        retry.setOnClickListener(v -> loadMedia());
        message.addView(retry, -2, -2);
        root.addView(message);
        exitFullscreen = new MaterialButton(this);
        exitFullscreen.setText("Exit fullscreen");
        exitFullscreen.setOnClickListener(v -> setFullscreen(false));
        FrameLayout.LayoutParams exit = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        exit.setMargins(dp(8), dp(8), dp(8), dp(8));
        canvas.addView(exitFullscreen, exit);
        setFullscreen(state != null && state.getBoolean("fullscreen"));
        loading("Loading panorama…");
        return true;
    }

    protected final int dp(int value) { return RemoteUi.dp(this, value); }

    protected final MenuItem action(String title, int icon, Runnable click) {
        MenuItem item = toolbar.getMenu().add(title);
        if (icon != 0) {
            item.setIcon(icon);
            item.setIconTintList(ColorStateList.valueOf(RemoteUi.color(this,
                com.google.android.material.R.attr.colorOnSurface)));
            item.setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM);
        } else item.setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
        item.setOnMenuItemClickListener(ignored -> { click.run(); return true; });
        return item;
    }

    private void setFullscreen(boolean enabled) {
        fullscreen = enabled;
        toolbar.setVisibility(enabled ? View.GONE : View.VISIBLE);
        exitFullscreen.setVisibility(enabled ? View.VISIBLE : View.GONE);
        WindowInsetsControllerCompat bars = WindowCompat.getInsetsController(getWindow(), canvas);
        bars.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        if (enabled) bars.hide(WindowInsetsCompat.Type.systemBars());
        else bars.show(WindowInsetsCompat.Type.systemBars());
    }
    @Override public void onBackPressed() {
        if (fullscreen) setFullscreen(false);
        else super.onBackPressed();
    }
    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean("fullscreen", fullscreen);
    }

    protected abstract void loadMedia();
    protected final void loading(String text) {
        message.setVisibility(View.VISIBLE); retry.setVisibility(View.GONE);
        loading.setVisibility(View.VISIBLE); status.setText(text);
    }
    protected final void ready() {
        loading.setVisibility(View.GONE); message.setVisibility(View.GONE);
    }
    protected final void error(String text) {
        loading.setVisibility(View.GONE); message.setVisibility(View.VISIBLE);
        status.setText(text); retry.setVisibility(View.VISIBLE);
    }

    private void save() {
        if (Build.VERSION.SDK_INT < 29) {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType(MediaTransfer.mime(cameraUrl));
            intent.putExtra(Intent.EXTRA_TITLE, MediaTransfer.name(cameraUrl));
            startActivityForResult(intent, PICK_FILE);
        } else downloadTo(null);
    }
    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == PICK_FILE && result == RESULT_OK && data != null && data.getData() != null)
            downloadTo(data.getData());
    }
    private void downloadTo(Uri destination) {
        download.setEnabled(false); toolbar.setSubtitle("Downloading…");
        downloads.execute(() -> {
            String result;
            try {
                if (destination == null) {
                    result = MediaTransfer.save(this, cameraUrl, null) ? "Saved in DCIM/Yi360" : "Already downloaded";
                } else {
                    try (OutputStream out = getContentResolver().openOutputStream(destination)) {
                        if (out == null) throw new IOException("Cannot open selected file");
                        MediaTransfer.transfer(cameraUrl, out, null);
                    }
                    result = "File saved";
                }
            } catch (Exception ex) { result = "Download failed: " + ex.getMessage(); }
            String text = result;
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                download.setEnabled(true); toolbar.setSubtitle(null);
                Toast.makeText(this, text, Toast.LENGTH_LONG).show();
            });
        });
    }
    @Override protected void onDestroy() { downloads.shutdown(); super.onDestroy(); }
}
