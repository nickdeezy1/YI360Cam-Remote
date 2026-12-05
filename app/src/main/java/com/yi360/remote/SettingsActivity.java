package com.yi360.remote;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.PersistableBundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.view.ViewCompat;

import com.google.android.material.R;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.divider.MaterialDivider;
import com.google.android.material.progressindicator.LinearProgressIndicator;

public final class SettingsActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = column();
        root.setBackgroundColor(RemoteUi.color(this, R.attr.colorSurface));
        root.addView(RemoteUi.toolbar(this, "Settings", true));
        ScrollView scroll = new ScrollView(this);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout page = column();
        page.setPadding(dp(20), dp(8), dp(20), dp(24));
        scroll.addView(page);
        setContentView(root);
        RemoteUi.insets(this, root);

        section(page, "Connection");
        addAction(page, "Camera Wi-Fi and RTSP", true,
            () -> startActivity(new Intent(this, CameraNetworkActivity.class)));
        addAction(page, "Open Android Wi-Fi settings", false,
            () -> startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS)));
        addAction(page, "Copy default camera Wi-Fi password", false, this::copyCameraPassword);

        divide(page);
        section(page, "Camera information");
        TextView details = supporting("Connect to the camera’s Wi-Fi to check its firmware, battery and SD card.");
        page.addView(details);
        LinearProgressIndicator loading = new LinearProgressIndicator(this);
        loading.setIndeterminate(true);
        loading.hide();
        page.addView(loading, new LinearLayout.LayoutParams(-1, -2));
        MaterialButton refresh = addAction(page, "Read camera information", false, null);
        refresh.setOnClickListener(v -> {
            details.setText("Reading camera information…");
            refresh.setEnabled(false);
            loading.show();
            RemoteApplication.CAMERA_CONTROL.execute(() -> {
                if (isFinishing() || isDestroyed()) return;
                String result;
                try {
                    result = PreviewActivator.readCameraInfo();
                } catch (Exception failure) {
                    result = "Could not read the camera. Join its Wi-Fi network and try again.";
                }
                String message = result;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    details.setText(message);
                    refresh.setEnabled(true);
                    loading.hide();
                });
            });
        });

        divide(page);
        section(page, "About");
        page.addView(supporting("Version " + BuildConfig.VERSION_NAME));
        page.addView(supporting("Downloads: " + MediaTransfer.ALBUM));
        TextView updateStatus = supporting("");
        addAction(page, "Check for updates", false, () -> AppUpdater.checkForUpdate(this, updateStatus));
        page.addView(updateStatus);
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private int dp(int value) {
        return RemoteUi.dp(this, value);
    }

    private void section(LinearLayout page, String title) {
        TextView heading = new TextView(this);
        heading.setTextAppearance(R.style.TextAppearance_Material3_TitleSmall);
        heading.setTextColor(RemoteUi.color(this, androidx.appcompat.R.attr.colorPrimary));
        ViewCompat.setAccessibilityHeading(heading, true);
        heading.setText(title);
        heading.setPadding(0, dp(8), 0, dp(6));
        page.addView(heading);
    }

    private TextView supporting(String label) {
        TextView text = new TextView(this);
        text.setText(label);
        text.setTextAppearance(R.style.TextAppearance_Material3_BodyMedium);
        text.setTextColor(RemoteUi.color(this, R.attr.colorOnSurfaceVariant));
        text.setPadding(0, 0, 0, dp(8));
        text.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        return text;
    }

    private MaterialButton addAction(LinearLayout page, String title, boolean primary, Runnable action) {
        MaterialButton button = new MaterialButton(this, null, primary ? R.attr.materialButtonStyle : R.attr.materialButtonOutlinedStyle);
        button.setText(title);
        button.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        button.setMinHeight(dp(48));
        if (action != null) button.setOnClickListener(v -> action.run());
        page.addView(button, new LinearLayout.LayoutParams(-1, -2));
        return button;
    }

    private void divide(LinearLayout layout) {
        LinearLayout.LayoutParams spacing = new LinearLayout.LayoutParams(-1, -2);
        spacing.topMargin = dp(12);
        spacing.bottomMargin = dp(10);
        layout.addView(new MaterialDivider(this), spacing);
    }

    private void copyCameraPassword() {
        ClipData clip = ClipData.newPlainText("Default camera Wi-Fi password", "1234567890");
        if (Build.VERSION.SDK_INT >= 33) {
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extras);
        }
        getSystemService(ClipboardManager.class).setPrimaryClip(clip);
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, "Password copied", Toast.LENGTH_SHORT).show();
    }

}
