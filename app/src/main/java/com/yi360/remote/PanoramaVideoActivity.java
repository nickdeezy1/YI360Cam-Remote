package com.yi360.remote;

import android.app.Activity;
import android.content.res.ColorStateList;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import android.graphics.Color;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.ui.PlayerView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Full-height 360 video player. Media3 renders equirectangular video as touch-controlled panorama. */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
public class PanoramaVideoActivity extends Activity {
    private PlayerView view;
    private ExoPlayer player;
    private String url;
    private TextView status;
    private final ExecutorService download = Executors.newSingleThreadExecutor();
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        url = getIntent().getStringExtra("camera_url");
        if (url == null) { finish(); return; }
        LinearLayout root = new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xff101820); setContentView(root);
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            int safe = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom;
            root.setPadding(12, 8, 12, safe + 20);
            return insets;
        }); ViewCompat.requestApplyInsets(root);
        status = new TextView(this); status.setTextColor(Color.WHITE); status.setTextSize(14);
        status.setPadding(12, 12, 12, 12); status.setText("Loading 360 video: " + MediaTransfer.name(url));
        root.addView(status);
        view = (PlayerView)getLayoutInflater().inflate(R.layout.preview_player, root, false);
        view.setUseController(true); view.setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS);
        view.setKeepScreenOn(true);
        root.addView(view, new LinearLayout.LayoutParams(-1, 0, 1));
        TextView hint = new TextView(this); hint.setTextColor(Color.LTGRAY);
        hint.setText("Drag to look around • Use playback bar to pause and seek");
        hint.setPadding(12, 12, 12, 12); root.addView(hint);
        Button save = styled("↓ Save original video to Gallery", 0xff087b91); root.addView(save, new LinearLayout.LayoutParams(-1, dp(60)));
        save.setOnClickListener(v -> download.execute(() -> {
            try {
                boolean result = MediaTransfer.save(this, url, null);
                runOnUiThread(() -> Toast.makeText(this, result ? "Saved in DCIM/Yi360" : "Already downloaded", Toast.LENGTH_LONG).show());
            } catch (Exception ex) { runOnUiThread(() -> Toast.makeText(this, "Download failed: " + ex.getMessage(), Toast.LENGTH_LONG).show()); }
        }));
        Button back = styled("← Back to gallery", 0xff2e4559); root.addView(back, new LinearLayout.LayoutParams(-1, dp(60))); back.setOnClickListener(v -> finish());
        try {
            MediaTransfer.validate(url);
            player = new ExoPlayer.Builder(this).build(); view.setPlayer(player);
            player.addListener(new Player.Listener() {
                @Override public void onPlaybackStateChanged(int state) {
                    if (state == Player.STATE_READY) status.setText("360 video • " + MediaTransfer.name(url));
                }
                @Override public void onPlayerError(PlaybackException error) {
                    status.setText("Video playback error: " + error.getErrorCodeName() + " • " + error.getMessage());
                }
            });
            player.setMediaItem(MediaItem.fromUri(url)); player.prepare(); player.play();
        } catch (Exception ex) { status.setText("Could not open video: " + ex.getMessage()); }
    }
    private int dp(int v) { return (int)(v * getResources().getDisplayMetrics().density + 0.5f); }
    private Button styled(String label, int color) {
        Button b = new Button(this); b.setText(label); b.setAllCaps(false);
        b.setTextSize(15); b.setTextColor(Color.WHITE); b.setMinHeight(52);
        b.setBackgroundTintList(ColorStateList.valueOf(color)); return b;
    }
    @Override protected void onStop() {
        if (player != null) { view.setPlayer(null); player.release(); player = null; }
        super.onStop();
    }
    @Override protected void onDestroy() { download.shutdown(); super.onDestroy(); }
}
