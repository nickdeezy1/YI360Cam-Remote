package com.yi360.remote;

import android.os.Bundle;
import android.widget.FrameLayout;

import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.ui.PlayerView;

/** Touch-controlled spherical video with Media3 playback controls. */
@androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
public class PanoramaVideoActivity extends PanoramaReaderActivity {
    private PlayerView view;
    private ExoPlayer player;
    private long position;
    private boolean autoplay = true;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (!buildReader(state)) return;
        view = (PlayerView)getLayoutInflater().inflate(R.layout.preview_player, canvas, false);
        view.setUseController(true);
        view.setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS);
        view.setKeepScreenOn(true);
        view.setContentDescription("360 video. Drag to look around.");
        canvas.addView(view, 0, new FrameLayout.LayoutParams(-1, -1));
        if (state != null) {
            position = state.getLong("position");
            autoplay = state.getBoolean("autoplay", true);
        }
    }

    @Override protected void onStart() {
        super.onStart();
        if (view != null) loadMedia();
    }
    @Override protected void loadMedia() {
        loading("Loading video…");
        if (player == null) {
            player = new ExoPlayer.Builder(this).build();
            view.setPlayer(player);
            player.addListener(new Player.Listener() {
                @Override public void onPlaybackStateChanged(int state) {
                    if (state == Player.STATE_READY || state == Player.STATE_ENDED) ready();
                }
                @Override public void onPlayerError(PlaybackException ex) {
                    error("Could not play this video. " + ex.getErrorCodeName());
                }
            });
            player.setMediaItem(MediaItem.fromUri(cameraUrl), position);
        }
        player.setPlayWhenReady(autoplay);
        player.prepare();
    }
    @Override protected void onResume() { super.onResume(); if (view != null) view.onResume(); }
    @Override protected void onPause() { if (view != null) view.onPause(); super.onPause(); }
    @Override protected void onStop() {
        if (player != null) {
            position = player.getCurrentPosition(); autoplay = player.getPlayWhenReady();
            view.setPlayer(null); player.release(); player = null;
        }
        super.onStop();
    }
    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putLong("position", player == null ? position : player.getCurrentPosition());
        out.putBoolean("autoplay", player == null ? autoplay : player.getPlayWhenReady());
    }
}
