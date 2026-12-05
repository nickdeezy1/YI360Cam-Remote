package com.yi360.remote;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class AppUpdater {
    private static final String RELEASE_API =
        "https://api.github.com/repos/nickdeezy1/YI360Cam-Remote/releases/latest";
    private static final String REPO_RELEASES =
        "https://github.com/nickdeezy1/YI360Cam-Remote/releases";
    private static final String APK_NAME = "Yi360Remote.apk";
    private static final ExecutorService POOL = Executors.newSingleThreadExecutor();
    private static final Handler UI = new Handler(Looper.getMainLooper());

    private AppUpdater() {}

    public static void checkForUpdate(Activity activity, TextView status) {
        if (BuildConfig.DEBUG) {
            status.setText("This test build is updated by installing a new test APK.");
            return;
        }
        status.setText("Checking GitHub Releases for updates...");
        POOL.execute(() -> {
            try {
                JSONObject latest = new JSONObject(readSmallJson(RELEASE_API));
                String tag = latest.getString("tag_name");
                // Release convention is v0.3.<GitHub Actions run number>.
                String[] parts = tag.split("\\.");
                int newest = Integer.parseInt(parts[parts.length - 1]);
                int installed = com.yi360.remote.BuildConfig.VERSION_CODE;
                if (newest <= installed) {
                    UI.post(() -> {
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        status.setText("You're up to date (build " + installed + ").");
                        new MaterialAlertDialogBuilder(activity)
                            .setTitle("No update available")
                            .setMessage("Installed build: " + installed + "\nLatest release: " + tag)
                            .setPositiveButton("OK", null).show();
                    });
                    return;
                }

                JSONArray assets = latest.getJSONArray("assets");
                JSONObject apk = null;
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject asset = assets.getJSONObject(i);
                    if (APK_NAME.equals(asset.optString("name"))) {
                        apk = asset;
                        break;
                    }
                }
                if (apk == null) throw new Exception("Latest release has no " + APK_NAME);

                String url = apk.getString("browser_download_url");
                URL address = new URL(url);
                if (!"https".equals(address.getProtocol()) ||
                    !"github.com".equals(address.getHost()) ||
                    !address.getPath().startsWith("/nickdeezy1/YI360Cam-Remote/releases/download/")) {
                    throw new Exception("Unexpected APK download address");
                }
                String digest = apk.optString("digest", "");
                final String downloadUrl = url;
                UI.post(() -> {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    status.setText("New release available: " + tag);
                    new MaterialAlertDialogBuilder(activity)
                        .setTitle("Update available")
                        .setMessage("Installed: " + com.yi360.remote.BuildConfig.VERSION_NAME
                            + "\nAvailable: " + tag
                            + "\n\nDownload the APK and open Android's installer?"
                            + "\nYou may need to switch from the camera's Wi-Fi to internet Wi-Fi or cellular data.")
                        .setNegativeButton("Not now", null)
                        .setPositiveButton("Download update", (d, w) ->
                            downloadUpdate(activity, status, downloadUrl, digest))
                        .show();
                });
            } catch (Exception e) {
                UI.post(() -> {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    status.setText("Update check failed: " + e.getMessage());
                    new MaterialAlertDialogBuilder(activity)
                        .setTitle("Internet required")
                        .setMessage("Updates are hosted on GitHub. Disconnect from the YI camera Wi-Fi and connect to internet Wi-Fi or cellular data, then try again.\n\n"
                            + e.getMessage())
                        .setNegativeButton("Close", null)
                        .setPositiveButton("Releases website", (d, w) ->
                            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(REPO_RELEASES))))
                        .show();
                });
            }
        });
    }

    private static String readSmallJson(String source) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(source).openConnection();
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(10000);
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        conn.setRequestProperty("User-Agent", "Yi360Remote-Android-Updater");
        try {
            if (conn.getResponseCode() != 200)
                throw new Exception("GitHub returned HTTP " + conn.getResponseCode());
            try (InputStream in = conn.getInputStream()) {
                byte[] buf = new byte[8192];
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    if (out.size() > 1024 * 1024) throw new Exception("Release metadata too large");
                }
                return out.toString("UTF-8");
            }
        } finally {
            conn.disconnect();
        }
    }

    private static void downloadUpdate(Activity activity, TextView status,
                                       String downloadUrl, String expectedDigest) {
        status.setText("Downloading update...");
        POOL.execute(() -> {
            File output = new File(activity.getCacheDir(), APK_NAME);
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(downloadUrl).openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(30000);
                conn.setRequestProperty("User-Agent", "Yi360Remote-Android-Updater");
                try {
                    if (conn.getResponseCode() != 200) {
                        throw new Exception("APK download HTTP " + conn.getResponseCode());
                    }
                    int maxBytes = 150 * 1024 * 1024;
                    MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
                    try (InputStream input = conn.getInputStream();
                         FileOutputStream file = new FileOutputStream(output)) {
                        byte[] buf = new byte[16384];
                        int n, total = 0;
                        while ((n = input.read(buf)) >= 0) {
                            total += n;
                            if (total > maxBytes) throw new Exception("APK too large");
                            file.write(buf, 0, n);
                            sha256.update(buf, 0, n);
                        }
                        if (total < 1024) throw new Exception("APK download was unexpectedly small");
                    }
                    if (expectedDigest.startsWith("sha256:")) {
                        StringBuilder actual = new StringBuilder();
                        for (byte b : sha256.digest()) actual.append(String.format("%02x", b & 0xff));
                        if (!actual.toString().equalsIgnoreCase(expectedDigest.substring(7)))
                            throw new Exception("APK SHA-256 verification failed");
                    }
                } finally {
                    conn.disconnect();
                }
                UI.post(() -> {
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    status.setText("Update downloaded. Approve installation in Android.");
                    install(activity, output);
                });
            } catch (Exception ex) {
                output.delete();
                UI.post(() -> status.setText("Update download failed: " + ex.getMessage()));
            }
        });
    }

    private static void install(Activity activity, File apk) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !activity.getPackageManager().canRequestPackageInstalls()) {
            new MaterialAlertDialogBuilder(activity)
                .setTitle("Allow this app to install updates")
                .setMessage("Android requires permission to install APK updates. Tap Settings, allow installations from YI 360 Remote, then return and tap Check for app updates again.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Settings", (d, w) -> {
                    Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + activity.getPackageName()));
                    activity.startActivity(settings);
                }).show();
            return;
        }
        Uri uri = FileProvider.getUriForFile(activity,
            activity.getPackageName() + ".fileprovider", apk);
        Intent install = new Intent(Intent.ACTION_VIEW);
        install.setDataAndType(uri, "application/vnd.android.package-archive");
        install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            activity.startActivity(install);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(activity, "Android installer unavailable", Toast.LENGTH_LONG).show();
        }
    }
}
