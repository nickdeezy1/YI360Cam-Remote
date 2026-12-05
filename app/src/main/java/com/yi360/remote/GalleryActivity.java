package com.yi360.remote;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.tabs.TabLayout;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Camera SD gallery: select, download, and explicitly confirmed remote deletion. */
public class GalleryActivity extends Activity {
    private static final int REFRESH = 1, SELECT = 2, DOWNLOAD = 3, DELETE = 4, SELECT_ALL = 5;
    private static final int PICK_FILE = 7731;
    private static final int THUMB_WIDTH = 240, THUMB_HEIGHT = 120;
    private final ExecutorService jobs = Executors.newFixedThreadPool(3);
    private final ExecutorService downloads = Executors.newSingleThreadExecutor();
    private final List<String> all = new ArrayList<>();
    private Map<String, String> cameraThumbnails = Collections.emptyMap();
    private int scanGeneration;
    private final Set<String> selected = new HashSet<>();
    private final LruCache<String, Bitmap> thumbnails = new LruCache<String, Bitmap>(4 * 1024 * 1024) {
        @Override protected int sizeOf(String key, Bitmap value) { return value.getAllocationByteCount(); }
    };
    private final List<String> displayed = new ArrayList<>();
    private MaterialToolbar toolbar;
    private LinearProgressIndicator loading;
    private TextView info, progress, emptyTitle, emptyDetail;
    private ImageView emptyIcon;
    private MaterialButton retry;
    private LinearLayout empty;
    private GridView grid;
    private Tiles tiles;
    private boolean videoTab, selecting, deleting, scanning, destroyed;
    private String scanError, partial, pendingLegacyUrl;
    // Main-thread state for the one camera SD card. Keep an unacknowledged result across screens.
    private static DeleteBatch pendingDelete;
    private androidx.appcompat.app.AlertDialog deleteResult;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) {
            videoTab = state.getBoolean("videos");
            selecting = state.getBoolean("selecting");
            pendingLegacyUrl = state.getString("pendingSave");
        }
        Object retained = getLastNonConfigurationInstance();
        if (retained instanceof String[]) Collections.addAll(selected, (String[])retained);
        build();
        if (pendingDelete == null) discover();
    }
    @Override protected void onStart() {
        super.onStart();
        if (pendingDelete != null) attachDelete(pendingDelete);
        else if (deleting) {
            deleting = false; selecting = false; selected.clear();
            render(); discover();
        }
    }
    @Override protected void onStop() {
        if (pendingDelete != null && pendingDelete.screen.get() == this) pendingDelete.screen.clear();
        if (deleteResult != null) { deleteResult.dismiss(); deleteResult = null; }
        super.onStop();
    }
    @Override public Object onRetainNonConfigurationInstance() { return selected.toArray(new String[0]); }
    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean("videos", videoTab);
        out.putBoolean("selecting", selecting);
        out.putString("pendingSave", pendingLegacyUrl);
    }

    private int dp(int value) { return RemoteUi.dp(this, value); }
    private int color(int attribute) { return RemoteUi.color(this, attribute); }

    private TextView text(int appearance) {
        TextView view = new TextView(this);
        view.setTextAppearance(appearance);
        return view;
    }

    private void build() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        setContentView(root);
        RemoteUi.insets(this, root);
        toolbar = RemoteUi.toolbar(this, "Gallery", true);
        root.addView(toolbar);
        toolbar.setNavigationOnClickListener(v -> leaveSelectionOrFinish());
        toolbar.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case REFRESH: discover(); break;
                case SELECT: selecting = true; render(); break;
                case SELECT_ALL: selected.addAll(displayed); render(); break;
                case DOWNLOAD: downloadList(new ArrayList<>(selected)); break;
                case DELETE: confirmDelete(); break;
                default: return false;
            }
            return true;
        });

        TabLayout tabs = new TabLayout(this);
        tabs.addTab(tabs.newTab().setText("Photos"), !videoTab);
        tabs.addTab(tabs.newTab().setText("Videos"), videoTab);
        root.addView(tabs);
        tabs.addOnTabSelectedListener(new TabLayout.OnTabSelectedListener() {
            @Override public void onTabSelected(TabLayout.Tab tab) {
                videoTab = tab.getPosition() == 1;
                render();
                grid.setSelection(0);
            }
            @Override public void onTabUnselected(TabLayout.Tab tab) {}
            @Override public void onTabReselected(TabLayout.Tab tab) {}
        });
        loading = new LinearProgressIndicator(this);
        loading.setIndeterminate(true);
        root.addView(loading, -1, dp(4));
        info = text(com.google.android.material.R.style.TextAppearance_Material3_BodySmall);
        info.setPadding(dp(16), dp(6), dp(16), dp(6));
        root.addView(info);

        FrameLayout body = new FrameLayout(this);
        root.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
        grid = new GridView(this);
        grid.setNumColumns(GridView.AUTO_FIT);
        grid.setColumnWidth(dp(132));
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setPadding(dp(12), dp(12), dp(12), dp(12));
        grid.setHorizontalSpacing(dp(8)); grid.setVerticalSpacing(dp(8));
        grid.setClipToPadding(false);
        grid.setDrawSelectorOnTop(true);
        tiles = new Tiles(); grid.setAdapter(tiles); body.addView(grid);
        grid.setOnItemClickListener((parent, view, position, id) -> {
            if (deleting) return;
            String url = displayed.get(position);
            if (selecting) toggleSelection(url);
            else if (MediaTransfer.isVideo(url)) openVideo(url); else openPhoto(url);
        });
        grid.setOnItemLongClickListener((parent, view, position, id) -> {
            if (!deleting) { selecting = true; toggleSelection(displayed.get(position)); }
            return true;
        });

        empty = new LinearLayout(this);
        empty.setOrientation(LinearLayout.VERTICAL); empty.setGravity(Gravity.CENTER);
        empty.setPadding(dp(24), dp(8), dp(24), dp(8));
        body.addView(empty, new FrameLayout.LayoutParams(-1, -1));
        emptyIcon = new ImageView(this);
        emptyIcon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        emptyIcon.setImageTintList(ColorStateList.valueOf(color(com.google.android.material.R.attr.colorOnSurfaceVariant)));
        empty.addView(emptyIcon, dp(40), dp(40));
        emptyTitle = text(com.google.android.material.R.style.TextAppearance_Material3_TitleMedium);
        emptyTitle.setGravity(Gravity.CENTER);
        emptyTitle.setPadding(0, dp(12), 0, dp(4));
        empty.addView(emptyTitle);
        emptyDetail = text(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
        emptyDetail.setGravity(Gravity.CENTER);
        empty.addView(emptyDetail);
        retry = new MaterialButton(this); retry.setText("Try again");
        retry.setOnClickListener(v -> discover());
        empty.addView(retry, -2, -2);
        progress = text(com.google.android.material.R.style.TextAppearance_Material3_BodySmall);
        progress.setPadding(dp(16), dp(8), dp(16), dp(8));
        progress.setVisibility(View.GONE);
        root.addView(progress);
    }

    private void toggleSelection(String url) {
        if (!selected.add(url)) selected.remove(url);
        tiles.notifyDataSetChanged();
        updateSelectionStatus();
    }

    private void leaveSelectionOrFinish() {
        if (selecting && !deleting) { selecting = false; selected.clear(); render(); }
        else finish();
    }
    @Override public void onBackPressed() { leaveSelectionOrFinish(); }

    private void action(Menu menu, int id, String label, int icon, boolean enabled, int placement) {
        MenuItem item = menu.add(Menu.NONE, id, Menu.NONE, label);
        if (icon != 0) {
            item.setIcon(icon);
            item.setIconTintList(ColorStateList.valueOf(color(com.google.android.material.R.attr.colorOnSurface)));
        }
        item.setEnabled(enabled).setShowAsAction(placement);
    }

    private void updateSelectionStatus() {
        toolbar.setTitle(selecting ? selected.size() + " selected" : "Gallery");
        toolbar.setNavigationContentDescription(selecting ? "Exit selection" : "Back to camera");
        Menu menu = toolbar.getMenu();
        menu.clear();
        if (selecting) {
            action(menu, DOWNLOAD, "Download", R.drawable.ic_gallery_download,
                !selected.isEmpty() && !deleting, MenuItem.SHOW_AS_ACTION_IF_ROOM);
            action(menu, DELETE, "Delete from camera", R.drawable.ic_gallery_delete,
                !selected.isEmpty() && !deleting, MenuItem.SHOW_AS_ACTION_IF_ROOM);
            action(menu, SELECT_ALL, videoTab ? "Select all videos" : "Select all photos", 0,
                !displayed.isEmpty() && !deleting, MenuItem.SHOW_AS_ACTION_NEVER);
        } else {
            action(menu, SELECT, "Select items", R.drawable.ic_gallery_select,
                !displayed.isEmpty(), MenuItem.SHOW_AS_ACTION_IF_ROOM);
            action(menu, REFRESH, "Refresh gallery", R.drawable.ic_gallery_refresh,
                !scanning, MenuItem.SHOW_AS_ACTION_IF_ROOM);
        }
    }

    private void showState() {
        boolean noItems = displayed.isEmpty();
        empty.setVisibility(noItems ? View.VISIBLE : View.GONE);
        grid.setVisibility(noItems ? View.GONE : View.VISIBLE);
        loading.setVisibility(scanning ? View.VISIBLE : View.GONE);
        String notice = scanError != null ? scanError : partial;
        info.setVisibility(!noItems && notice != null ? View.VISIBLE : View.GONE);
        info.setText(notice);
        if (!noItems) return;
        String subject = videoTab ? "videos" : "photos";
        emptyIcon.setImageResource(videoTab ? R.drawable.ic_gallery_video : R.drawable.ic_gallery_photo);
        emptyIcon.setVisibility(scanning ? View.GONE : View.VISIBLE);
        emptyTitle.setText(deleting ? "Updating the camera card…" : scanning ? "Reading camera files…" : scanError != null ? "Camera gallery unavailable"
            : partial != null ? "No " + subject + " in the folders read" : "No " + subject + " on the camera");
        String detail = scanError != null ? "Connect to the camera’s Wi-Fi and try again. " + scanError : partial;
        emptyDetail.setText(detail);
        emptyDetail.setVisibility(detail != null ? View.VISIBLE : View.GONE);
        retry.setVisibility(!scanning && notice != null ? View.VISIBLE : View.GONE);
    }

    private void operation(String message) {
        progress.setText(message);
        progress.setVisibility(View.VISIBLE);
    }
    private List<String> visible() {
        List<String> list = new ArrayList<>();
        for (String s : all) if (MediaTransfer.isVideo(s) == videoTab) list.add(s);
        return list;
    }
    private void discover() {
        int generation = ++scanGeneration;
        scanning = true; scanError = null; partial = null;
        showState(); updateSelectionStatus();
        jobs.execute(() -> {
            CameraIndex index = new CameraIndex();
            try {
                index.scan(() -> displayIndex(index, generation, false));
                displayIndex(index, generation, true);
            } catch (IOException ex) {
                runOnUiThread(() -> {
                    if (destroyed || deleting || generation != scanGeneration) return;
                    scanning = false;
                    String detail = ex.getMessage();
                    scanError = detail != null && detail.startsWith("HTTP ")
                        ? "The camera returned " + detail + "." : "The camera did not respond.";
                    showState(); updateSelectionStatus();
                });
            }
        });
    }
    private void displayIndex(CameraIndex index, int generation, boolean finished) {
        List<String> found = new ArrayList<>(index.media);
        Collections.sort(found, (a, b) -> {
            int byName = MediaTransfer.name(b).compareToIgnoreCase(MediaTransfer.name(a));
            return byName != 0 ? byName : b.compareToIgnoreCase(a);
        });
        Map<String, String> thumbnails = index.matchThumbnails();
        String warning = finished ? index.warning() : "";
        runOnUiThread(() -> {
            if (destroyed || deleting || generation != scanGeneration) return;
            scanning = !finished;
            partial = warning.isEmpty() ? null : warning;
            boolean changed = !all.equals(found) || !cameraThumbnails.equals(thumbnails);
            if (finished) selected.retainAll(found);
            if (changed) {
                all.clear(); all.addAll(found);
                cameraThumbnails = thumbnails;
            }
            if (changed) render(); else { showState(); updateSelectionStatus(); }
        });
    }
    static class CameraIndex {
        static final String ROOT = "http://192.168.42.1/DCIM/";
        static final int MAX_FOLDERS = 80, MAX_PAGE_BYTES = 2_000_000;
        final Set<String> media = new HashSet<>();
        final Set<String> sidecars = new HashSet<>();
        int readFolders, unreadableFolders;
        boolean folderLimit, pageLimit;

        void scan(Runnable publish) throws IOException {
            int published = 0;
            long lastPublishTime = 0;
            Set<String> queued = new HashSet<>();
            ArrayDeque<String> folders = new ArrayDeque<>();
            queued.add(ROOT); folders.add(ROOT);
            while (!folders.isEmpty()) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("Scan interrupted");
                String folder = folders.removeFirst();
                List<String> entries;
                try {
                    entries = links(folder);
                } catch (IOException ex) {
                    if (folder.equals(ROOT)) throw ex;
                    unreadableFolders++;
                    continue;
                }
                readFolders++;
                for (String link : entries) {
                    if (link.endsWith("/")) {
                        if (queued.contains(link)) continue;
                        if (queued.size() >= MAX_FOLDERS) { folderLimit = true; continue; }
                        queued.add(link); folders.addLast(link);
                    } else if (MediaTransfer.isSupported(link)) {
                        media.add(link);
                    } else {
                        sidecars.add(link);
                    }
                }
                long now = System.nanoTime();
                if (!folders.isEmpty() && media.size() > published &&
                    (published == 0 || now - lastPublishTime >= 1_000_000_000L)) {
                    publish.run();
                    published = media.size(); lastPublishTime = now;
                }
            }
        }

        String warning() {
            List<String> reasons = new ArrayList<>();
            if (unreadableFolders > 0) reasons.add(unreadableFolders + " unreadable folder(s)");
            if (folderLimit) reasons.add(MAX_FOLDERS + "-folder limit reached");
            if (pageLimit) reasons.add("directory listing truncated");
            return reasons.isEmpty() ? "" : "Partial results: " + String.join(", ", reasons);
        }

        List<String> links(String folder) throws IOException {
            HttpURLConnection c = (HttpURLConnection)new URL(folder).openConnection();
            c.setConnectTimeout(5000); c.setReadTimeout(7000);
            c.setInstanceFollowRedirects(false);
            try {
                if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                try (InputStream in = c.getInputStream()) {
                    byte[] buf = new byte[4096]; int n;
                    while ((n = in.read(buf)) != -1) {
                        int remaining = MAX_PAGE_BYTES - bytes.size();
                        bytes.write(buf, 0, Math.min(n, remaining));
                        if (n > remaining) { pageLimit = true; break; }
                    }
                }
                return parseLinks(folder, bytes.toString("UTF-8"));
            } finally { c.disconnect(); }
        }

        static List<String> parseLinks(String folder, String html) {
            java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("(?i)href\\s*=\\s*[\\\"']([^\\\"']+)[\\\"']")
                .matcher(html);
            List<String> list = new ArrayList<>();
            URI base = URI.create(folder);
            while (matcher.find()) {
                String href = matcher.group(1).replace("&amp;", "&");
                if (href.startsWith("#") || href.startsWith("?")) continue;
                try {
                    URI uri = base.resolve(href);
                    String path = uri.getPath();
                    if (!"http".equalsIgnoreCase(uri.getScheme()) || !"192.168.42.1".equals(uri.getHost()) ||
                        (uri.getPort() != -1 && uri.getPort() != 80) || uri.getRawUserInfo() != null ||
                        uri.getRawFragment() != null || path == null || !path.startsWith("/DCIM/") ||
                        path.contains("/../") || path.equals(base.getPath())) continue;
                    String candidate = uri.toString();
                    if (MediaTransfer.isSupported(candidate) || path.toLowerCase(Locale.ROOT).endsWith("_thm.thm")) {
                        list.add(candidate);
                    } else if (uri.getRawQuery() == null) {
                        if (path.endsWith("/")) list.add(candidate);
                        else if (path.substring(path.lastIndexOf('/') + 1).matches("[0-9]{3}[A-Za-z0-9_]{5}"))
                            list.add(candidate + "/");
                    }
                } catch (IllegalArgumentException ignored) {}
            }
            return list;
        }

        Map<String, String> matchThumbnails() {
            Map<String, String> mediaByStem = new HashMap<>();
            for (String url : media) {
                String key = fileStem(url);
                if (mediaByStem.containsKey(key)) mediaByStem.put(key, null);
                else mediaByStem.put(key, url);
            }
            Map<String, String> thumbnails = new HashMap<>();
            for (String url : sidecars) {
                String stem = fileStem(url);
                String mediaUrl = mediaByStem.get(stem.substring(0, stem.length() - "_thm".length()));
                if (mediaUrl == null) continue;
                if (thumbnails.containsKey(mediaUrl)) thumbnails.put(mediaUrl, null);
                else thumbnails.put(mediaUrl, url);
            }
            return thumbnails;
        }

        private static String fileStem(String url) {
            String path = URI.create(url).getPath();
            int slash = path.lastIndexOf('/') + 1;
            return path.substring(0, slash) + path.substring(slash, path.lastIndexOf('.')).toLowerCase(Locale.ROOT);
        }
    }

    private void render() {
        displayed.clear(); displayed.addAll(visible());
        tiles.notifyDataSetChanged();
        showState(); updateSelectionStatus();
    }

    private final class Tiles extends BaseAdapter {
        @Override public int getCount() { return displayed.size(); }
        @Override public String getItem(int position) { return displayed.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            Tile tile;
            if (recycled == null) {
                MaterialCardView card = (MaterialCardView)getLayoutInflater().inflate(R.layout.gallery_media_tile, parent, false);
                tile = new Tile(card);
                card.setTag(tile);
            } else tile = (Tile)recycled.getTag();
            String url = getItem(position);
            String filename = MediaTransfer.name(url);
            boolean checked = selecting && selected.contains(url);
            tile.card.setStrokeWidth(checked ? dp(3) : 0);
            tile.card.setSelected(checked);
            tile.card.setContentDescription(filename + (checked ? ", selected" : ""));
            tile.checked.setVisibility(checked ? View.VISIBLE : View.GONE);
            tile.name.setText(filename);
            String sidecar = cameraThumbnails.get(url);
            String key = sidecar != null ? sidecar : url;
            if (!key.equals(tile.key) || tile.generation != scanGeneration) {
                if (tile.pending != null) tile.pending.cancel(false);
                tile.key = key; tile.generation = scanGeneration;
                tile.icon.setImageResource(MediaTransfer.isVideo(url) ? R.drawable.ic_gallery_video : R.drawable.ic_gallery_photo);
                Bitmap cached = thumbnails.get(key);
                tile.image.setImageBitmap(cached);
                if (cached == null) requestThumbnail(url, sidecar, tile);
            }
            return tile.card;
        }
    }

    private final class Tile {
        final MaterialCardView card;
        final TextView name;
        final ImageView image, icon, checked;
        String key;
        int generation;
        Future<?> pending;
        Tile(MaterialCardView card) {
            this.card = card;
            card.setStrokeColor(color(androidx.appcompat.R.attr.colorPrimary));
            name = card.findViewById(R.id.gallery_filename);
            image = card.findViewById(R.id.gallery_thumbnail);
            icon = card.findViewById(R.id.gallery_placeholder);
            checked = card.findViewById(R.id.gallery_checked);
        }
    }
    private void openVideo(String url) {
        Intent in = new Intent(this, PanoramaVideoActivity.class); in.putExtra("camera_url",url); startActivity(in);
    }
    private void openPhoto(String url) {
        Intent in = new Intent(this, PanoramaPhotoActivity.class); in.putExtra("camera_url",url); startActivity(in);
    }
    private File thumbFile(String url) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(url.getBytes("UTF-8"));
            StringBuilder key = new StringBuilder();
            for (byte b : hash) key.append(String.format(java.util.Locale.US,"%02x",b&255));
            File dir = new File(getCacheDir(), "yi360_thumbs"); if (!dir.exists()) dir.mkdirs();
            return new File(dir,key.toString()+".jpg");
        } catch (Exception ex) { return new File(getCacheDir(),Integer.toHexString(url.hashCode())+".jpg"); }
    }
    private Bitmap readCachedThumbnail(String url) {
        File f = thumbFile(url);
        return f.isFile() ? BitmapFactory.decodeFile(f.getAbsolutePath()) : null;
    }
    private void requestThumbnail(String url, String sidecar, Tile tile) {
        String key = tile.key;
        tile.pending = jobs.submit(() -> {
            Bitmap cached = readCachedThumbnail(key);
            if (cached != null) {
                publishThumbnail(key, cached, tile);
                return;
            }
            Bitmap thumb = null;
            if (sidecar != null) {
                try { thumb = decodeThumbnail(sidecar, 1); } catch (IOException | RuntimeException ignored) {}
            }
            try {
                if (thumb == null && MediaTransfer.isVideo(url)) {
                    MediaMetadataRetriever retriever = new MediaMetadataRetriever();
                    try {
                        retriever.setDataSource(url, new HashMap<String,String>());
                        if (Build.VERSION.SDK_INT >= 27)
                            thumb = retriever.getScaledFrameAtTime(1000000L,
                                MediaMetadataRetriever.OPTION_CLOSEST_SYNC, THUMB_WIDTH, THUMB_HEIGHT);
                        else thumb = retriever.getFrameAtTime(1000000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                    } finally { retriever.release(); }
                } else if (thumb == null) {
                    thumb = decodeThumbnail(url, 24);
                }
                if (thumb != null) {
                    float scale = Math.min(THUMB_WIDTH/(float)thumb.getWidth(), THUMB_HEIGHT/(float)thumb.getHeight());
                    if (scale < 1) {
                        Bitmap small = Bitmap.createScaledBitmap(thumb, Math.max(1,Math.round(thumb.getWidth()*scale)),
                            Math.max(1,Math.round(thumb.getHeight()*scale)), true);
                        if (small != thumb) { thumb.recycle(); thumb = small; }
                    }
                    try (FileOutputStream out = new FileOutputStream(thumbFile(sidecar != null ? sidecar : url))) {
                        thumb.compress(Bitmap.CompressFormat.JPEG,70,out);
                    }
                }
            } catch (Exception ignored) {}
            if (thumb != null) publishThumbnail(key, thumb, tile);
        });
    }
    private void publishThumbnail(String key, Bitmap thumb, Tile tile) {
        runOnUiThread(() -> {
            if (destroyed) { thumb.recycle(); return; }
            thumbnails.put(key, thumb);
            if (key.equals(tile.key)) tile.image.setImageBitmap(thumb);
        });
    }
    private static Bitmap decodeThumbnail(String url, int sampleSize) throws IOException {
        HttpURLConnection c = (HttpURLConnection)new URL(url).openConnection();
        c.setConnectTimeout(3500); c.setReadTimeout(10000); c.setInstanceFollowRedirects(false);
        try {
            if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
            try (InputStream in = c.getInputStream()) {
                BitmapFactory.Options opts = new BitmapFactory.Options(); opts.inSampleSize = sampleSize;
                return BitmapFactory.decodeStream(in, null, opts);
            }
        } finally { c.disconnect(); }
    }
    private void confirmDelete() {
        if (pendingDelete != null || selected.isEmpty()) return;
        // Capture a stable snapshot: gallery selections may span photos and videos.
        List<String> targets = new ArrayList<>(selected);
        java.util.Collections.sort(targets);
        int photos = 0, videos = 0;
        for (String target : targets) {
            if (MediaTransfer.isVideo(target)) videos++; else photos++;
        }
        new MaterialAlertDialogBuilder(this)
            .setTitle("Delete from camera SD card?")
            .setMessage("Permanently delete " + targets.size() + " selected file(s) from the camera?\n"
                + photos + " photo(s), " + videos + " video(s).\n\n"
                + "This cannot be undone. Copies already downloaded to your phone are not affected.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete permanently", (dialog, which) -> deleteSelected(targets))
            .show();
    }
    private void deleteSelected(List<String> targets) {
        if (pendingDelete != null) { attachDelete(pendingDelete); return; }
        DeleteBatch batch = new DeleteBatch(targets);
        pendingDelete = batch;
        attachDelete(batch);
        Context app = getApplicationContext();
        downloads.execute(() -> batch.run(app));
    }

    private static final class DeleteBatch {
        final List<String> targets;
        final Handler ui = new Handler(Looper.getMainLooper());
        WeakReference<GalleryActivity> screen = new WeakReference<>(null);
        int confirmed;
        String progress, error;
        boolean finished;

        DeleteBatch(List<String> targets) {
            this.targets = targets;
            progress = "Deleting " + targets.size() + " file(s) from camera…";
        }

        void run(Context app) {
            int removed = 0;
            String failure = null;
            for (String url : targets) {
                String step = "Deleting " + (removed + 1) + "/" + targets.size() + " • " + MediaTransfer.name(url);
                ui.post(() -> { progress = step; notifyScreen(); });
                try {
                    CameraSdDelete.delete(app, url);
                    removed++;
                } catch (Exception ex) {
                    failure = MediaTransfer.name(url) + ": " + (ex.getMessage() == null ? ex.toString() : ex.getMessage());
                    break;
                }
            }
            int success = removed;
            String problem = failure;
            ui.post(() -> {
                confirmed = success; error = problem; finished = true; notifyScreen();
            });
        }

        void notifyScreen() {
            GalleryActivity owner = screen.get();
            if (owner != null && !owner.isFinishing()) owner.showDelete(this);
        }
    }

    private void attachDelete(DeleteBatch batch) {
        batch.screen = new WeakReference<>(this);
        ++scanGeneration; scanning = false;
        selected.addAll(batch.targets);
        showDelete(batch);
    }

    private void showDelete(DeleteBatch batch) {
        if (pendingDelete != batch) return;
        if (!batch.finished) {
            if (!deleting) {
                deleting = true; selecting = true;
                showState(); updateSelectionStatus();
            }
            operation(batch.progress);
            return;
        }
        if (deleteResult != null) return;
        deleting = false;
        List<String> removed = batch.targets.subList(0, batch.confirmed);
        selected.removeAll(removed); all.removeAll(removed);
        selecting = !selected.isEmpty();
        render();
        operation("SD delete complete • " + batch.confirmed + " confirmed");
        String details = "Confirmed deleted: " + batch.confirmed + " of " + batch.targets.size() + ".";
        if (batch.error != null) details += "\n\nStopped on error:\n" + batch.error;
        deleteResult = new MaterialAlertDialogBuilder(this)
            .setTitle(batch.error == null ? "Camera files deleted" : "SD deletion stopped")
            .setMessage(details)
            .setPositiveButton("OK", (dialog, which) -> acknowledgeDelete(batch))
            .setOnCancelListener(dialog -> acknowledgeDelete(batch))
            .show();
        discover();
    }

    private void acknowledgeDelete(DeleteBatch batch) {
        if (pendingDelete == batch) pendingDelete = null;
        deleteResult = null;
    }
    private void downloadList(List<String> files) {
        if (deleting) return;
        if (files.isEmpty()) { toast("Select some photos or videos first"); return; }
        if (Build.VERSION.SDK_INT < 29) {
            if (files.size() != 1) { toast("Android 8-9 requires saving files individually"); return; }
            pendingLegacyUrl = files.get(0);
            Intent save = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            save.setType(MediaTransfer.mime(pendingLegacyUrl)); save.addCategory(Intent.CATEGORY_OPENABLE);
            save.putExtra(Intent.EXTRA_TITLE, MediaTransfer.name(pendingLegacyUrl));
            startActivityForResult(save,PICK_FILE); return;
        }
        operation("Queued " + files.size() + " files for download...");
        downloads.execute(() -> {
            int saved=0, skipped=0, failed=0;
            for (int i=0;i<files.size();i++) {
                final int index=i+1; String url=files.get(i);
                try {
                    java.util.concurrent.atomic.AtomicInteger reported = new java.util.concurrent.atomic.AtomicInteger(-5);
                    boolean fresh = MediaTransfer.save(this,url,(received,total)->{
                        if (total>0) {
                            int pct=(int)Math.min(100,received*100L/total);
                            int old=reported.get();
                            if (pct>=old+5 && reported.compareAndSet(old,pct))
                                runOnUiThread(() -> { if (!destroyed) operation("File "+index+"/"+files.size()+" • "+pct+"% • "+MediaTransfer.name(url)); });
                        }
                    });
                    if (fresh) saved++; else skipped++;
                } catch (Exception ex) {
                    failed++; String error=ex.getMessage();
                    runOnUiThread(() -> { if (!destroyed) operation("Download error: "+error); });
                }
            }
            final String message="Downloads complete: "+saved+" saved, "+skipped+" already on phone, "+failed+" failed. DCIM/Yi360";
            runOnUiThread(() -> { if (!destroyed) { operation(message); toast(message); } });
        });
    }
    private void toast(String s) { Toast.makeText(this,s,Toast.LENGTH_LONG).show(); }
    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if (request != PICK_FILE) return;
        String url=pendingLegacyUrl; pendingLegacyUrl=null;
        if (result != RESULT_OK || data == null || data.getData() == null || url == null) return;
        Uri destination=data.getData();
        downloads.execute(() -> {
            try (OutputStream out=getContentResolver().openOutputStream(destination)) {
                if (out==null) throw new IOException("Cannot open selected file");
                MediaTransfer.transfer(url,out,null);
                runOnUiThread(() -> toast("Saved "+MediaTransfer.name(url)));
            } catch (Exception ex) { runOnUiThread(() -> toast("Save failed: "+ex.getMessage())); }
        });
    }
    @Override protected void onDestroy() { destroyed=true; jobs.shutdownNow(); downloads.shutdown(); super.onDestroy(); }
}
