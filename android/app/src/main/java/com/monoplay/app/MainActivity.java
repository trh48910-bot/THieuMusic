package com.monoplay.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Debug;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity implements TrackAdapter.Listener {
    private static final int REQ_PICK_MP3 = 2001;
    private static final int REQ_NOTIF_PERM = 2002;
    private static final int REQ_PICK_COVER = 2003;
    private static final String STATE_COVER_TRACK = "cover_track_id";

    private String pendingCoverTrackId;
    private ImageView miniCover;
    private ImageView fullCover;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private ExecutorService ioPool = Executors.newSingleThreadExecutor();

    private final List<Models.PlaylistItem> playlists = new ArrayList<>();
    private final List<Models.TrackItem> currentTracks = new ArrayList<>();
    private String selectedPlaylistId = Models.ALL_PLAYLIST_ID;
    private Models.Snapshot latestSnap = new Models.Snapshot();

    private TrackAdapter adapter;
    private DragListView dragList;
    private static final int REQ_PICK_LRC = 2004;
    private String pendingLyricTrackId = "";
    private LinearLayout playlistStrip;
    private TextView summaryText;
    private TextView emptyText;

    // Bottom dock views
    private ProgressBar miniProgress;
    private TextView miniTitle;
    private TextView miniSub;
    private ImageButton miniRepeatBtn;
    private ImageButton miniPlayBtn;

    // Expanded player dialog references
    private Dialog playerDialog;
    private TextView fullTitle;
    private TextView fullSub;
    private TextView fullCurTime;
    private TextView fullTotalTime;
    private SeekBar fullSeek;
    private ImageButton fullPlayBtn;
    private Button fullRepeatBtn;
    private boolean userSeeking = false;

    private final Runnable pollTask = new Runnable() {
        @Override
        public void run() {
            refreshSnapshotUI();
            try {
                DiscordSession.tick(MainActivity.this);
            } catch (Throwable ignored) {
                // Discord is optional.
            }
            handler.postDelayed(this, 450);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        com.discord.socialsdk.DiscordSocialSdkInit.setEngineActivity(this);
        if (savedInstanceState != null) {
            pendingCoverTrackId = savedInstanceState.getString(STATE_COVER_TRACK);
            pendingLyricTrackId = savedInstanceState.getString("lyric_track", "");
        }
        NativeBridge.nativeInit(getFilesDir().getAbsolutePath());

        buildUi();
        requestNotifPermissionIfNeeded();
        reloadLibrary(true);
        refreshSnapshotUI();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString(STATE_COVER_TRACK, pendingCoverTrackId);
        outState.putString("lyric_track", pendingLyricTrackId);
    }

    @Override
    protected void onResume() {
        super.onResume();
        reloadLibrary(false);
        handler.removeCallbacks(pollTask);
        handler.post(pollTask);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(pollTask);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(pollTask);
        if (ioPool != null && !ioPool.isShutdown()) {
            ioPool.shutdown();
        }
        if (playerDialog != null && playerDialog.isShowing()) {
            playerDialog.dismiss();
        }
        super.onDestroy();
    }

    private void ensureIoPool() {
        if (ioPool == null || ioPool.isShutdown() || ioPool.isTerminated()) {
            ioPool = Executors.newSingleThreadExecutor();
        }
    }

    private void requestNotifPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(
                        new String[]{Manifest.permission.POST_NOTIFICATIONS},
                        REQ_NOTIF_PERM
                );
            }
        }
    }

    private int dp(float v) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()
        );
    }

    private GradientDrawable box(int fill, int stroke, float radiusDp, int strokeWidthDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (strokeWidthDp > 0) {
            d.setStroke(dp(strokeWidthDp), stroke);
        }
        return d;
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xFF2A0F45, 0xFF0B0714, 0xFF000000}));
        root.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ));

        // --- Header ---
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(16), dp(14), dp(12), dp(12));
        header.setBackgroundColor(Color.TRANSPARENT);

        LinearLayout brand = new LinearLayout(this);
        brand.setOrientation(LinearLayout.HORIZONTAL);
        brand.setGravity(Gravity.CENTER_VERTICAL);
        brand.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView appTitle = new TextView(this);
        appTitle.setText("HIEUMUSIC");
        appTitle.setTextColor(Color.WHITE);
        appTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        appTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        appTitle.setLetterSpacing(0.12f);
        appTitle.getPaint().setShader(new android.graphics.LinearGradient(0, 0, dp(150), 0,
                0xFFFF5FA2, 0xFF8A7BFF, android.graphics.Shader.TileMode.CLAMP));

        TextView rustPill = new TextView(this);
        rustPill.setText("RUST");
        rustPill.setTextColor(Color.BLACK);
        rustPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9);
        rustPill.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        rustPill.setPadding(dp(6), dp(2), dp(6), dp(2));
        rustPill.setBackground(box(Color.WHITE, Color.WHITE, 4, 0));
        LinearLayout.LayoutParams rpLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rpLp.leftMargin = dp(8);
        rustPill.setLayoutParams(rpLp);

        brand.addView(appTitle);
        brand.addView(rustPill);

        ImageButton storageBtn = new ImageButton(this);
        storageBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(40)));
        storageBtn.setImageResource(R.drawable.ic_storage);
        storageBtn.setBackgroundColor(Color.TRANSPARENT);
        storageBtn.setContentDescription("RAM & Bộ nhớ");
        storageBtn.setOnClickListener(v -> showStatsDialog());

        header.addView(brand);
        header.addView(storageBtn);
        root.addView(header);

        root.addView(hairline("#1F1F1F"));

        // --- Playlist Horizontal Strip ---
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setPadding(dp(12), dp(10), dp(12), dp(8));
        playlistStrip = new LinearLayout(this);
        playlistStrip.setOrientation(LinearLayout.HORIZONTAL);
        playlistStrip.setGravity(Gravity.CENTER_VERTICAL);
        scroll.addView(playlistStrip);
        root.addView(scroll);

        // --- Summary + Add MP3 Bar ---
        LinearLayout subBar = new LinearLayout(this);
        subBar.setOrientation(LinearLayout.HORIZONTAL);
        subBar.setGravity(Gravity.CENTER_VERTICAL);
        subBar.setPadding(dp(16), dp(4), dp(16), dp(10));

        summaryText = new TextView(this);
        summaryText.setText("0 bài • 0 B");
        summaryText.setTextColor(Color.parseColor("#999999"));
        summaryText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        summaryText.setTypeface(Typeface.MONOSPACE);
        summaryText.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView addMp3Btn = new TextView(this);
        addMp3Btn.setText("+ THÊM MP3");
        addMp3Btn.setTextColor(Color.BLACK);
        addMp3Btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        addMp3Btn.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        addMp3Btn.setLetterSpacing(0.06f);
        addMp3Btn.setPadding(dp(14), dp(8), dp(14), dp(8));
        addMp3Btn.setBackground(box(Color.WHITE, Color.WHITE, 18, 0));
        addMp3Btn.setOnClickListener(v -> launchMp3Picker());

        subBar.addView(summaryText);
        subBar.addView(linkButton());
        subBar.addView(addMp3Btn);
        root.addView(subBar);

        root.addView(hairline("#1A1A1A"));

        // --- Track List Area ---
        FrameLayout listWrap = new FrameLayout(this);
        listWrap.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        adapter = new TrackAdapter(this, this);
        DragListView listView = new DragListView(this, adapter, (trackId, to) -> {
            NativeBridge.nativeMoveTrack(selectedPlaylistId, trackId, to);
            reloadTracksForSelectedPlaylist();
            refreshSnapshotUI();
        });
        dragList = listView;
        listView.setDivider(new ColorDrawable(Color.parseColor("#181818")));
        listView.setDividerHeight(dp(1));
        listView.setCacheColorHint(Color.BLACK);
        listView.setAdapter(adapter);

        emptyText = new TextView(this);
        emptyText.setText("Chưa có bài hát nào.\nBấm \"+ THÊM MP3\" để thêm nhạc.");
        emptyText.setTextColor(Color.parseColor("#666666"));
        emptyText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        emptyText.setGravity(Gravity.CENTER);
        emptyText.setLineSpacing(dp(4), 1f);
        emptyText.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        listWrap.addView(listView);
        listWrap.addView(emptyText);
        root.addView(listWrap);

        // --- Bottom Now Playing Dock ---
        LinearLayout dock = new LinearLayout(this);
        dock.setOrientation(LinearLayout.VERTICAL);
        dock.setBackgroundColor(Color.parseColor("#0B0B0B"));

        miniProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        miniProgress.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(2)));
        miniProgress.setMax(1000);
        miniProgress.setProgressTintList(android.content.res.ColorStateList.valueOf(Color.WHITE));
        miniProgress.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.parseColor("#242424")));
        dock.addView(miniProgress);

        LinearLayout dockRow = new LinearLayout(this);
        dockRow.setOrientation(LinearLayout.HORIZONTAL);
        dockRow.setGravity(Gravity.CENTER_VERTICAL);
        dockRow.setPadding(dp(14), dp(10), dp(12), dp(12));

        LinearLayout infoTap = new LinearLayout(this);
        infoTap.setOrientation(LinearLayout.VERTICAL);
        infoTap.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        infoTap.setOnClickListener(v -> showFullPlayerDialog());

        miniTitle = new TextView(this);
        miniTitle.setText("Chưa phát bài hát");
        miniTitle.setTextColor(Color.WHITE);
        miniTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        miniTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        miniTitle.setSingleLine(true);
        miniTitle.setEllipsize(TextUtils.TruncateAt.END);

        miniSub = new TextView(this);
        miniSub.setText("Chọn bài để phát tới hết playlist");
        miniSub.setTextColor(Color.parseColor("#888888"));
        miniSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        miniSub.setSingleLine(true);
        miniSub.setEllipsize(TextUtils.TruncateAt.END);

        infoTap.addView(miniTitle);
        infoTap.addView(miniSub);

        miniRepeatBtn = new ImageButton(this);
        miniRepeatBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(36), dp(36)));
        miniRepeatBtn.setBackgroundColor(Color.TRANSPARENT);
        miniRepeatBtn.setImageResource(R.drawable.ic_repeat);
        miniRepeatBtn.setOnClickListener(v -> cycleRepeat());

        ImageButton prevBtn = new ImageButton(this);
        prevBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(38), dp(38)));
        prevBtn.setBackgroundColor(Color.TRANSPARENT);
        prevBtn.setImageResource(R.drawable.ic_prev);
        prevBtn.setOnClickListener(v -> sendServiceAction(PlaybackService.ACTION_PREV));

        miniPlayBtn = new ImageButton(this);
        LinearLayout.LayoutParams mpLp = new LinearLayout.LayoutParams(dp(44), dp(44));
        mpLp.leftMargin = dp(4);
        mpLp.rightMargin = dp(4);
        miniPlayBtn.setLayoutParams(mpLp);
        miniPlayBtn.setBackground(box(Color.WHITE, Color.WHITE, 22, 0));
        miniPlayBtn.setImageResource(R.drawable.ic_play_dark);
        miniPlayBtn.setOnClickListener(v -> sendServiceAction(PlaybackService.ACTION_TOGGLE));

        ImageButton nextBtn = new ImageButton(this);
        nextBtn.setLayoutParams(new LinearLayout.LayoutParams(dp(38), dp(38)));
        nextBtn.setBackgroundColor(Color.TRANSPARENT);
        nextBtn.setImageResource(R.drawable.ic_next);
        nextBtn.setOnClickListener(v -> sendServiceAction(PlaybackService.ACTION_NEXT));

        miniCover = new ImageView(this);
        LinearLayout.LayoutParams mcLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        mcLp.rightMargin = dp(10);
        miniCover.setLayoutParams(mcLp);
        miniCover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        miniCover.setVisibility(View.GONE);
        miniCover.setOnClickListener(v -> showFullPlayerDialog());

        dockRow.addView(miniCover);
        dockRow.addView(infoTap);
        dockRow.addView(miniRepeatBtn);
        dockRow.addView(prevBtn);
        dockRow.addView(miniPlayBtn);
        dockRow.addView(nextBtn);
        dock.addView(dockRow);
        root.addView(dock);

        setContentView(root);
    }

    private View hairline(String hex) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        v.setBackgroundColor(Color.parseColor(hex));
        return v;
    }

    private void reloadLibrary(boolean useSavedPlaylist) {
        try {
            String raw = NativeBridge.nativeGetLibraryJson();
            JSONObject obj = new JSONObject(raw);
            JSONArray arr = obj.optJSONArray("playlists");
            playlists.clear();
            boolean selectedStillExists = false;
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject p = arr.optJSONObject(i);
                    if (p == null) continue;
                    String id = p.optString("id", Models.ALL_PLAYLIST_ID);
                    if (id.equals(selectedPlaylistId)) selectedStillExists = true;
                    playlists.add(new Models.PlaylistItem(
                            id,
                            p.optString("name", "Playlist"),
                            p.optInt("count", 0),
                            p.optBoolean("builtin", false)
                    ));
                }
            }
            if (useSavedPlaylist) {
                selectedPlaylistId = obj.optString("last_playlist_id", Models.ALL_PLAYLIST_ID);
                selectedStillExists = true;
            }
            if (!selectedStillExists) {
                selectedPlaylistId = Models.ALL_PLAYLIST_ID;
            }
        } catch (Exception ignored) {
        }

        renderPlaylistStrip();
        reloadTracksForSelectedPlaylist();
    }

    private void renderPlaylistStrip() {
        playlistStrip.removeAllViews();
        for (Models.PlaylistItem p : playlists) {
            boolean active = p.id.equals(selectedPlaylistId);
            TextView chip = new TextView(this);
            chip.setText(p.name + " (" + p.count + ")");
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            chip.setTypeface(Typeface.DEFAULT, active ? Typeface.BOLD : Typeface.NORMAL);
            chip.setTextColor(active ? Color.BLACK : Color.parseColor("#CCCCCC"));
            chip.setPadding(dp(12), dp(7), dp(12), dp(7));
            chip.setBackground(active
                    ? box(Color.WHITE, Color.WHITE, 16, 0)
                    : box(Color.parseColor("#0D0D0D"), Color.parseColor("#2A2A2A"), 16, 1));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(8);
            chip.setLayoutParams(lp);

            chip.setOnClickListener(v -> {
                selectedPlaylistId = p.id;
                reloadTracksForSelectedPlaylist();
                renderPlaylistStrip();
            });
            if (!p.builtin) {
                chip.setOnLongClickListener(v -> {
                    showPlaylistManageDialog(p);
                    return true;
                });
            }
            playlistStrip.addView(chip);
        }

        TextView addChip = new TextView(this);
        addChip.setText("+ Playlist");
        addChip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        addChip.setTextColor(Color.WHITE);
        addChip.setPadding(dp(12), dp(7), dp(12), dp(7));
        addChip.setBackground(box(Color.BLACK, Color.parseColor("#555555"), 16, 1));
        addChip.setOnClickListener(v -> showCreatePlaylistDialog());
        playlistStrip.addView(addChip);
    }

    private void reloadTracksForSelectedPlaylist() {
        String json = NativeBridge.nativeGetPlaylistTracksJson(selectedPlaylistId);
        currentTracks.clear();
        currentTracks.addAll(Models.TrackItem.parseList(json));

        long bytes = 0;
        for (Models.TrackItem t : currentTracks) bytes += t.sizeBytes;
        summaryText.setText(currentTracks.size() + " bài  •  " + Models.formatBytes(bytes));
        emptyText.setVisibility(currentTracks.isEmpty() ? View.VISIBLE : View.GONE);
        adapter.submit(currentTracks, latestSnap.currentTrackId, latestSnap.isPlaying);
    }

    private void refreshSnapshotUI() {
        latestSnap = Models.Snapshot.parse(NativeBridge.nativeGetSnapshotJson());
        adapter.setPlayingState(latestSnap.currentTrackId, latestSnap.isPlaying);

        if (latestSnap.currentTitle.isEmpty()) {
            miniTitle.setText("Chưa phát bài hát");
            miniSub.setText("Chọn bài để phát tới hết playlist");
        } else {
            miniTitle.setText(latestSnap.currentTitle);
            String pos = (latestSnap.currentIndex >= 0 && latestSnap.queueLen > 0)
                    ? (latestSnap.currentIndex + 1) + "/" + latestSnap.queueLen + " • "
                    : "";
            miniSub.setText(pos + latestSnap.activePlaylistName);
        }

        miniPlayBtn.setImageResource(latestSnap.isPlaying ? R.drawable.ic_pause_dark : R.drawable.ic_play_dark);
        updateRepeatVisuals(latestSnap.repeatMode);
        showCover(miniCover, latestSnap.currentCoverFile, 40);

        if (latestSnap.durationMs > 0) {
            int p = (int) Math.min(1000, (latestSnap.positionMs * 1000L) / latestSnap.durationMs);
            miniProgress.setProgress(p);
        } else {
            miniProgress.setProgress(0);
        }

        // Update expanded player sheet if open
        if (playerDialog != null && playerDialog.isShowing()) {
            showCover(fullCover, latestSnap.currentCoverFile, 240);
            fullTitle.setText(latestSnap.currentTitle.isEmpty() ? "Chưa phát nhạc" : latestSnap.currentTitle);
            String qInfo = (latestSnap.currentIndex >= 0 && latestSnap.queueLen > 0)
                    ? "Bài " + (latestSnap.currentIndex + 1) + "/" + latestSnap.queueLen + " • "
                    : "";
            fullSub.setText(qInfo + latestSnap.activePlaylistName);
            fullPlayBtn.setImageResource(latestSnap.isPlaying ? R.drawable.ic_pause_dark : R.drawable.ic_play_dark);
            fullRepeatBtn.setText("Lặp: " + Models.repeatLabel(latestSnap.repeatMode));
            if (!userSeeking) {
                fullSeek.setMax((int) Math.max(1000, latestSnap.durationMs));
                fullSeek.setProgress((int) Math.min(fullSeek.getMax(), latestSnap.positionMs));
                fullCurTime.setText(Models.formatTime(latestSnap.positionMs));
                fullTotalTime.setText(Models.formatTime(latestSnap.durationMs));
            }
        }
    }

    private void updateRepeatVisuals(int mode) {
        if (mode == Models.REPEAT_ONE) {
            miniRepeatBtn.setImageResource(R.drawable.ic_repeat_one);
            miniRepeatBtn.setAlpha(1.0f);
        } else if (mode == Models.REPEAT_ALL) {
            miniRepeatBtn.setImageResource(R.drawable.ic_repeat);
            miniRepeatBtn.setAlpha(1.0f);
        } else {
            miniRepeatBtn.setImageResource(R.drawable.ic_repeat);
            miniRepeatBtn.setAlpha(0.32f);
        }
    }

    private void cycleRepeat() {
        int next = NativeBridge.nativeCycleRepeat();
        Toast.makeText(this, "Chế độ: " + Models.repeatLabel(next), Toast.LENGTH_SHORT).show();
        refreshSnapshotUI();
    }

    private void sendServiceAction(String action) {
        Intent i = new Intent(this, PlaybackService.class);
        i.setAction(action);
        if (PlaybackService.ACTION_REFRESH_NOTIF.equals(action)) {
            startService(i);
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(i);
        } else {
            startService(i);
        }
        handler.postDelayed(this::refreshSnapshotUI, 120);
    }

    @Override
    public void onTrackClick(Models.TrackItem track, int position) {
        Intent i = new Intent(this, PlaybackService.class);
        i.setAction(PlaybackService.ACTION_PLAY_TRACK);
        i.putExtra(PlaybackService.EXTRA_PLAYLIST_ID, selectedPlaylistId);
        i.putExtra(PlaybackService.EXTRA_TRACK_ID, track.id);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(i);
        } else {
            startService(i);
        }
        handler.postDelayed(this::refreshSnapshotUI, 120);
    }

    @Override
    public void onTrackMenu(View anchor, Models.TrackItem track) {
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add(0, 1, 0, "Phát từ bài này");
        menu.getMenu().add(0, 2, 1, "Đổi tên bài hát");
        menu.getMenu().add(0, 3, 2, "Thêm vào playlist...");
        if (!Models.ALL_PLAYLIST_ID.equals(selectedPlaylistId)) {
            menu.getMenu().add(0, 4, 3, "Gỡ khỏi playlist này");
        }
        menu.getMenu().add(0, 5, 4, "Xóa vĩnh viễn (.mp3)");
        boolean hasCover = !track.coverFile.isEmpty();
        menu.getMenu().add(0, 6, 2, hasCover ? "Đổi ảnh bìa" : "Thêm ảnh bìa");
        if (hasCover) {
            menu.getMenu().add(0, 7, 2, "Gỡ ảnh bìa");
            menu.getMenu().add(0, 8, 2, "Hiện bìa trên Discord")
                    .setCheckable(true)
                    .setChecked(DiscordCover.isShared(this, track.coverFile));
        }

        menu.getMenu().add(0, 9, 5, "Thêm lời (.lrc)");
        menu.getMenu().add(0, 11, 5, "Lời hiện sớm bao nhiêu giây");
        menu.getMenu().add(0, 10, 6, DiscordSession.isLoggedIn(this)
                ? "Đăng xuất Discord" : "Đăng nhập Discord");

        menu.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 11:
                    showLyricLeadDialog();
                    return true;
                case 9:
                    pendingLyricTrackId = track.id;
                    startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                            .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQ_PICK_LRC);
                    return true;
                case 10:
                    if (DiscordSession.isLoggedIn(this)) DiscordSession.logout(this);
                    else DiscordSession.login();
                    return true;
                case 1:
                    onTrackClick(track, 0);
                    return true;
                case 2:
                    showRenameTrackDialog(track);
                    return true;
                case 3:
                    showAddToPlaylistDialog(track);
                    return true;
                case 4:
                    NativeBridge.nativeRemoveTrackFromPlaylist(selectedPlaylistId, track.id);
                    reloadLibrary(false);
                    refreshSnapshotUI();
                    return true;
                case 5:
                    confirmDeleteTrack(track);
                    return true;
                case 6:
                    launchCoverPicker(track.id);
                    return true;
                case 7:
                    removeCover(track.id);
                    return true;
                case 8:
                    toggleDiscordCover(track.coverFile);
                    return true;
                default:
                    return false;
            }
        });
        menu.show();
    }

    @Override
    public void onTrackLongPress(int position) {
        dragList.startDrag(position);
    }

    @Override
    public void onTrackCover(Models.TrackItem track) {
        launchCoverPicker(track.id);
    }

    private void showCover(ImageView view, String coverFile, int sizeDp) {
        Bitmap art = Covers.load(this, coverFile, dp(sizeDp));
        view.setImageBitmap(art);
        view.setVisibility(art != null ? View.VISIBLE : View.GONE);
    }

    private void toggleDiscordCover(String coverFile) {
        boolean shared = !DiscordCover.isShared(this, coverFile);
        DiscordCover.setShared(this, coverFile, shared);
        Toast.makeText(this, shared
                ? "Ảnh này sẽ được tải lên link công khai tạm thời"
                : "Ảnh này chỉ còn lưu trong máy", Toast.LENGTH_LONG).show();
        if (!latestSnap.currentTrackId.isEmpty()) {
            sendServiceAction(PlaybackService.ACTION_REFRESH_NOTIF);
        }
    }

    private void launchCoverPicker(String trackId) {
        pendingCoverTrackId = trackId;
        Intent intent;
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            intent = new Intent(android.provider.MediaStore.ACTION_PICK_IMAGES);
            intent.setType("image/*");
            intent.putExtra(android.provider.MediaStore.EXTRA_PICK_IMAGES_MAX, 50);
            intent.putExtra("android.provider.extra.PICK_IMAGES_IN_ORDER", true);
        } else {
            intent = new Intent(Intent.ACTION_PICK,
                    android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI);
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        }
        try {
            startActivityForResult(intent, REQ_PICK_COVER);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "Không tìm thấy trình chọn ảnh trên máy", Toast.LENGTH_LONG).show();
        }
    }

    private void showLyricLeadDialog() {
        final String[] labels = new String[13];
        for (int i = 0; i < labels.length; i++) labels[i] = (i / 2.0) + " giây";
        new AlertDialog.Builder(this)
                .setTitle("Lời còn chậm thì tăng lên")
                .setSingleChoiceItems(labels, Math.min(12, Lyrics.leadMs(this) / 500), (d, which) -> {
                    Lyrics.setLeadMs(this, which * 500);
                    d.dismiss();
                })
                .show();
    }

    /** First picture goes to the chosen track, the rest to the following tracks without a cover. */
    private void importCovers(Intent data) {
        final String first = pendingCoverTrackId;
        pendingCoverTrackId = null;
        if (first == null) return;

        List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                uris.add(data.getClipData().getItemAt(i).getUri());
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) return;

        importCover(first, uris.get(0));
        int next = 1;
        boolean after = false;
        for (Models.TrackItem t : currentTracks) {
            if (next >= uris.size()) break;
            if (t.id.equals(first)) {
                after = true;
            } else if (after && t.coverFile.isEmpty()) {
                importCover(t.id, uris.get(next++));
            }
        }
        if (next < uris.size()) {
            Toast.makeText(this, "Dư " + (uris.size() - next) + " ảnh, hết bài chưa có bìa",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void importCover(String trackId, Uri uri) {
        ensureIoPool();
        ioPool.execute(() -> {
            String error = null;
            File tmp = null;
            try {
                tmp = Covers.importToTemp(this, uri);
                JSONObject o = new JSONObject(
                        NativeBridge.nativeSetTrackCover(trackId, tmp.getAbsolutePath()));
                if (!o.optBoolean("ok", false)) error = o.optString("error", "Lỗi lưu ảnh bìa");
            } catch (Throwable t) {
                error = t.getMessage() != null ? t.getMessage() : "Lỗi đọc ảnh";
            } finally {
                // Already renamed into covers/ on success.
                if (tmp != null && tmp.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            }
            final String err = error;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (err != null) Toast.makeText(this, err, Toast.LENGTH_LONG).show();
                onCoverChanged();
            });
        });
    }

    private void removeCover(String trackId) {
        NativeBridge.nativeRemoveTrackCover(trackId);
        onCoverChanged();
    }

    private void onCoverChanged() {
        reloadLibrary(false);
        refreshSnapshotUI();
        if (!latestSnap.currentTrackId.isEmpty()) {
            sendServiceAction(PlaybackService.ACTION_REFRESH_NOTIF);
        }
    }

    private final LinkImport linkImport = new LinkImport(this);

    void onLinkImported() {
        reloadLibrary(false);
        refreshSnapshotUI();
    }

    private Button linkButton() {
        Button b = new Button(this);
        b.setText("✨ LINK");
        b.setTextColor(Color.WHITE);
        b.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0xFFFF2D75, 0xFF7B2FF7});
        bg.setCornerRadius(dp(20));
        b.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(92), dp(40));
        lp.rightMargin = dp(8);
        b.setLayoutParams(lp);
        b.setOnTouchListener((v, e) -> {
            float scale = e.getAction() == android.view.MotionEvent.ACTION_DOWN ? 0.92f : 1f;
            v.animate().scaleX(scale).scaleY(scale).setDuration(90).start();
            return false;
        });
        b.setOnClickListener(v -> linkImport.ask(dialogContainer(),
                styledInput("", "Dán link TikTok / YouTube"), selectedPlaylistId));
        return b;
    }

    private void launchMp3Picker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("audio/mpeg");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"audio/mpeg", "audio/mp3", "audio/*"});
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQ_PICK_MP3);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "Không tìm thấy trình chọn file trên máy", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_LRC) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                boolean ok = Lyrics.importFile(this, pendingLyricTrackId, data.getData());
                Toast.makeText(this, ok ? "Đã thêm lời bài hát" : "File không có mốc thời gian .lrc",
                        Toast.LENGTH_SHORT).show();
            }
            return;
        }
        if (requestCode == LinkImport.REQ_COVER) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                linkImport.onCoverPicked(data.getData());
            }
            return;
        }
        if (requestCode == REQ_PICK_COVER) {
            if (resultCode == RESULT_OK && data != null) importCovers(data);
            return;
        }
        if (requestCode != REQ_PICK_MP3 || resultCode != RESULT_OK || data == null) return;

        final List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                Uri u = data.getClipData().getItemAt(i).getUri();
                if (u != null) uris.add(u);
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) return;

        final String filesDirPath = getFilesDir().getAbsolutePath();
        final String targetPid = selectedPlaylistId;
        Toast.makeText(this, "Đang thêm " + uris.size() + " file MP3...", Toast.LENGTH_SHORT).show();

        ensureIoPool();
        ioPool.execute(() -> {
            NativeBridge.nativeInit(filesDirPath);
            int okCount = 0;
            String lastErr = "";
            byte[] buf = new byte[16 * 1024]; // 16 KB streaming copy buffer

            for (Uri uri : uris) {
                File dst = null;
                try {
                    String displayName = queryDisplayName(uri);
                    String slotJson = NativeBridge.nativeAllocateImportSlot();
                    JSONObject slot = new JSONObject(slotJson);
                    if (!slot.optBoolean("ok", false)) {
                        lastErr = slot.optString("error", "Lỗi cấp phát file");
                        continue;
                    }
                    String trackId = slot.getString("id");
                    String fileName = slot.getString("file_name");
                    dst = new File(slot.getString("path"));
                    File parent = dst.getParentFile();
                    if (parent != null && !parent.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        parent.mkdirs();
                    }

                    try (InputStream in = getContentResolver().openInputStream(uri);
                         FileOutputStream out = new FileOutputStream(dst)) {
                        if (in == null) {
                            lastErr = "Không mở được file đã chọn";
                            continue;
                        }
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                        }
                        out.flush();
                    }

                    String finRaw = NativeBridge.nativeFinalizeImport(trackId, fileName, displayName, targetPid);
                    JSONObject fin = new JSONObject(finRaw);
                    if (fin.optBoolean("ok", false)) {
                        okCount++;
                        dst = null; // committed
                    } else {
                        lastErr = fin.optString("error", "Lỗi nhập MP3");
                    }
                } catch (Throwable t) {
                    lastErr = t.getMessage() != null ? t.getMessage() : "Lỗi đọc file";
                } finally {
                    if (dst != null && dst.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        dst.delete();
                    }
                }
            }

            final int added = okCount;
            final String err = lastErr;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                reloadLibrary(false);
                refreshSnapshotUI();
                if (added > 0) {
                    Toast.makeText(this, "Đã thêm " + added + " bài hát!", Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, "Không thêm được: " + err, Toast.LENGTH_LONG).show();
                }
            });
        });
    }

    private String queryDisplayName(Uri uri) {
        String name = "bai_hat.mp3";
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String s = c.getString(idx);
                    if (s != null && !s.trim().isEmpty()) return s.trim();
                }
            }
        } catch (Exception ignored) {
        }
        return name;
    }

    private EditText styledInput(String initial, String hint) {
        EditText et = new EditText(this);
        et.setText(initial);
        et.setHint(hint);
        et.setTextColor(Color.WHITE);
        et.setHintTextColor(Color.parseColor("#666666"));
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        et.setBackground(box(Color.parseColor("#161616"), Color.parseColor("#3A3A3A"), 6, 1));
        return et;
    }

    private LinearLayout dialogContainer() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(12), dp(18), dp(8));
        return box;
    }

    private void showRenameTrackDialog(Models.TrackItem track) {
        LinearLayout wrap = dialogContainer();
        EditText input = styledInput(track.title, "Tên bài hát mới");
        wrap.addView(input);

        new AlertDialog.Builder(this)
                .setTitle("Đổi tên bài hát")
                .setView(wrap)
                .setNegativeButton("Hủy", null)
                .setPositiveButton("Lưu", (d, w) -> {
                    String raw = NativeBridge.nativeRenameTrack(track.id, input.getText().toString());
                    try {
                        JSONObject o = new JSONObject(raw);
                        if (!o.optBoolean("ok", false)) {
                            Toast.makeText(this, o.optString("error", "Lỗi đổi tên"), Toast.LENGTH_SHORT).show();
                            return;
                        }
                    } catch (Exception ignored) {
                    }
                    reloadLibrary(false);
                    refreshSnapshotUI();
                    sendServiceAction(PlaybackService.ACTION_REFRESH_NOTIF);
                })
                .show();
    }

    private void confirmDeleteTrack(Models.TrackItem track) {
        new AlertDialog.Builder(this)
                .setTitle("Xóa vĩnh viễn?")
                .setMessage("Xóa \"" + track.title + "\" khỏi mọi playlist và giải phóng "
                        + Models.formatBytes(track.sizeBytes) + " bộ nhớ?")
                .setNegativeButton("Hủy", null)
                .setPositiveButton("Xóa", (d, w) -> {
                    NativeBridge.nativeDeleteTrack(track.id);
                    reloadLibrary(false);
                    refreshSnapshotUI();
                    sendServiceAction(PlaybackService.ACTION_REFRESH_NOTIF);
                })
                .show();
    }

    private void showCreatePlaylistDialog() {
        LinearLayout wrap = dialogContainer();
        EditText input = styledInput("", "Ví dụ: Nhạc chill đêm");
        wrap.addView(input);

        new AlertDialog.Builder(this)
                .setTitle("Tạo playlist mới")
                .setView(wrap)
                .setNegativeButton("Hủy", null)
                .setPositiveButton("Tạo", (d, w) -> {
                    String raw = NativeBridge.nativeCreatePlaylist(input.getText().toString());
                    try {
                        JSONObject o = new JSONObject(raw);
                        if (o.optBoolean("ok", false)) {
                            JSONObject pl = o.optJSONObject("playlist");
                            if (pl != null) selectedPlaylistId = pl.optString("id", Models.ALL_PLAYLIST_ID);
                        } else {
                            Toast.makeText(this, o.optString("error", "Lỗi tạo playlist"), Toast.LENGTH_SHORT).show();
                        }
                    } catch (Exception ignored) {
                    }
                    reloadLibrary(false);
                })
                .show();
    }

    private void showPlaylistManageDialog(Models.PlaylistItem pl) {
        String[] actions = new String[]{"Đổi tên playlist", "Xóa playlist"};
        new AlertDialog.Builder(this)
                .setTitle(pl.name)
                .setItems(actions, (d, which) -> {
                    if (which == 0) {
                        LinearLayout wrap = dialogContainer();
                        EditText input = styledInput(pl.name, "Tên mới");
                        wrap.addView(input);
                        new AlertDialog.Builder(this)
                                .setTitle("Đổi tên playlist")
                                .setView(wrap)
                                .setNegativeButton("Hủy", null)
                                .setPositiveButton("Lưu", (d2, w2) -> {
                                    NativeBridge.nativeRenamePlaylist(pl.id, input.getText().toString());
                                    reloadLibrary(false);
                                    sendServiceAction(PlaybackService.ACTION_REFRESH_NOTIF);
                                })
                                .show();
                    } else {
                        NativeBridge.nativeDeletePlaylist(pl.id);
                        reloadLibrary(false);
                        refreshSnapshotUI();
                    }
                })
                .show();
    }

    private void showAddToPlaylistDialog(Models.TrackItem track) {
        List<Models.PlaylistItem> custom = new ArrayList<>();
        for (Models.PlaylistItem p : playlists) {
            if (!p.builtin) custom.add(p);
        }
        if (custom.isEmpty()) {
            Toast.makeText(this, "Hãy bấm \"+ Playlist\" để tạo playlist trước", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] names = new String[custom.size()];
        for (int i = 0; i < custom.size(); i++) names[i] = custom.get(i).name;

        new AlertDialog.Builder(this)
                .setTitle("Thêm \"" + track.title + "\" vào:")
                .setItems(names, (d, which) -> {
                    NativeBridge.nativeAddTrackToPlaylist(custom.get(which).id, track.id);
                    reloadLibrary(false);
                    Toast.makeText(this, "Đã thêm vào " + custom.get(which).name, Toast.LENGTH_SHORT).show();
                })
                .show();
    }

    private void showFullPlayerDialog() {
        playerDialog = new Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);
        root.setPadding(dp(24), dp(20), dp(24), dp(28));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView closeBtn = new TextView(this);
        closeBtn.setText("▼  ĐÓNG");
        closeBtn.setTextColor(Color.parseColor("#BBBBBB"));
        closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        closeBtn.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        closeBtn.setPadding(dp(4), dp(8), dp(12), dp(8));
        closeBtn.setOnClickListener(v -> playerDialog.dismiss());

        TextView renameQuick = new TextView(this);
        renameQuick.setText("ĐỔI TÊN");
        renameQuick.setTextColor(Color.WHITE);
        renameQuick.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        renameQuick.setPadding(dp(12), dp(6), dp(12), dp(6));
        renameQuick.setBackground(box(Color.BLACK, Color.parseColor("#444444"), 16, 1));
        renameQuick.setOnClickListener(v -> {
            if (latestSnap.currentTrackId.isEmpty()) return;
            Models.TrackItem tmp = new Models.TrackItem(
                    latestSnap.currentTrackId, latestSnap.currentTitle,
                    latestSnap.currentArtist, latestSnap.durationMs, 0,
                    latestSnap.currentCoverFile);
            showRenameTrackDialog(tmp);
        });

        View spacer = new View(this);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 1f));
        top.addView(closeBtn);
        TextView coverQuick = new TextView(this);
        coverQuick.setText("ẢNH BÌA");
        coverQuick.setTextColor(Color.WHITE);
        coverQuick.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        coverQuick.setPadding(dp(12), dp(6), dp(12), dp(6));
        coverQuick.setBackground(box(Color.BLACK, Color.parseColor("#444444"), 16, 1));
        LinearLayout.LayoutParams cqLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cqLp.rightMargin = dp(8);
        coverQuick.setLayoutParams(cqLp);
        coverQuick.setOnClickListener(v -> {
            final String trackId = latestSnap.currentTrackId;
            if (trackId.isEmpty()) return;
            if (latestSnap.currentCoverFile.isEmpty()) {
                launchCoverPicker(trackId);
                return;
            }
            final String coverFile = latestSnap.currentCoverFile;
            String discordItem = DiscordCover.isShared(this, coverFile)
                    ? "Ẩn bìa khỏi Discord" : "Hiện bìa trên Discord";
            new AlertDialog.Builder(this)
                    .setTitle("Ảnh bìa")
                    .setItems(new String[]{"Đổi ảnh bìa", "Gỡ ảnh bìa", discordItem}, (d, which) -> {
                        if (which == 0) launchCoverPicker(trackId);
                        else if (which == 1) removeCover(trackId);
                        else toggleDiscordCover(coverFile);
                    })
                    .show();
        });

        top.addView(spacer);
        top.addView(coverQuick);
        top.addView(renameQuick);
        root.addView(top);

        // Minimalist monochrome disc emblem
        FrameLayout artWrap = new FrameLayout(this);
        artWrap.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        View outerDisc = new View(this);
        outerDisc.setLayoutParams(new FrameLayout.LayoutParams(dp(220), dp(220), Gravity.CENTER));
        outerDisc.setBackground(box(Color.parseColor("#0A0A0A"), Color.WHITE, 110, 2));

        View midRing = new View(this);
        midRing.setLayoutParams(new FrameLayout.LayoutParams(dp(140), dp(140), Gravity.CENTER));
        midRing.setBackground(box(Color.BLACK, Color.parseColor("#333333"), 70, 1));

        View innerDot = new View(this);
        innerDot.setLayoutParams(new FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER));
        innerDot.setBackground(box(Color.WHITE, Color.WHITE, 28, 0));

        View hole = new View(this);
        hole.setLayoutParams(new FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER));
        hole.setBackground(box(Color.BLACK, Color.BLACK, 7, 0));

        artWrap.addView(outerDisc);
        artWrap.addView(midRing);
        artWrap.addView(innerDot);
        artWrap.addView(hole);
        fullCover = new ImageView(this);
        fullCover.setLayoutParams(new FrameLayout.LayoutParams(dp(240), dp(240), Gravity.CENTER));
        fullCover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        fullCover.setVisibility(View.GONE);
        artWrap.addView(fullCover);
        root.addView(artWrap);

        fullTitle = new TextView(this);
        fullTitle.setTextColor(Color.WHITE);
        fullTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        fullTitle.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        fullTitle.setSingleLine(true);
        fullTitle.setEllipsize(TextUtils.TruncateAt.END);

        fullSub = new TextView(this);
        fullSub.setTextColor(Color.parseColor("#999999"));
        fullSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams fsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fsLp.topMargin = dp(4);
        fullSub.setLayoutParams(fsLp);

        root.addView(fullTitle);
        root.addView(fullSub);

        fullSeek = new SeekBar(this);
        fullSeek.setProgressTintList(android.content.res.ColorStateList.valueOf(Color.WHITE));
        fullSeek.setThumbTintList(android.content.res.ColorStateList.valueOf(Color.WHITE));
        fullSeek.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.parseColor("#333333")));
        LinearLayout.LayoutParams skLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        skLp.topMargin = dp(20);
        fullSeek.setLayoutParams(skLp);
        fullSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) fullCurTime.setText(Models.formatTime(progress));
            }
            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                userSeeking = true;
            }
            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                userSeeking = false;
                Intent i = new Intent(MainActivity.this, PlaybackService.class);
                i.setAction(PlaybackService.ACTION_SEEK);
                i.putExtra(PlaybackService.EXTRA_SEEK_MS, (long) seekBar.getProgress());
                startService(i);
            }
        });
        root.addView(fullSeek);

        LinearLayout times = new LinearLayout(this);
        times.setOrientation(LinearLayout.HORIZONTAL);
        fullCurTime = new TextView(this);
        fullCurTime.setTextColor(Color.parseColor("#888888"));
        fullCurTime.setTypeface(Typeface.MONOSPACE);
        fullCurTime.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        fullCurTime.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        fullTotalTime = new TextView(this);
        fullTotalTime.setTextColor(Color.parseColor("#888888"));
        fullTotalTime.setTypeface(Typeface.MONOSPACE);
        fullTotalTime.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        times.addView(fullCurTime);
        times.addView(fullTotalTime);
        root.addView(times);

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams ctLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ctLp.topMargin = dp(24);
        controls.setLayoutParams(ctLp);

        ImageButton prev = new ImageButton(this);
        prev.setLayoutParams(new LinearLayout.LayoutParams(dp(56), dp(56)));
        prev.setBackgroundColor(Color.TRANSPARENT);
        prev.setImageResource(R.drawable.ic_prev);
        prev.setOnClickListener(v -> sendServiceAction(PlaybackService.ACTION_PREV));

        fullPlayBtn = new ImageButton(this);
        LinearLayout.LayoutParams fpLp = new LinearLayout.LayoutParams(dp(72), dp(72));
        fpLp.leftMargin = dp(24);
        fpLp.rightMargin = dp(24);
        fullPlayBtn.setLayoutParams(fpLp);
        fullPlayBtn.setBackground(box(Color.WHITE, Color.WHITE, 36, 0));
        fullPlayBtn.setImageResource(R.drawable.ic_play_dark);
        fullPlayBtn.setOnClickListener(v -> sendServiceAction(PlaybackService.ACTION_TOGGLE));

        ImageButton next = new ImageButton(this);
        next.setLayoutParams(new LinearLayout.LayoutParams(dp(56), dp(56)));
        next.setBackgroundColor(Color.TRANSPARENT);
        next.setImageResource(R.drawable.ic_next);
        next.setOnClickListener(v -> sendServiceAction(PlaybackService.ACTION_NEXT));

        controls.addView(prev);
        controls.addView(fullPlayBtn);
        controls.addView(next);
        root.addView(controls);

        fullRepeatBtn = new Button(this);
        fullRepeatBtn.setTextColor(Color.WHITE);
        fullRepeatBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        fullRepeatBtn.setAllCaps(false);
        fullRepeatBtn.setBackground(box(Color.parseColor("#111111"), Color.parseColor("#3A3A3A"), 20, 1));
        LinearLayout.LayoutParams rblp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(40));
        rblp.gravity = Gravity.CENTER_HORIZONTAL;
        rblp.topMargin = dp(22);
        fullRepeatBtn.setLayoutParams(rblp);
        fullRepeatBtn.setPadding(dp(20), 0, dp(20), 0);
        fullRepeatBtn.setOnClickListener(v -> cycleRepeat());
        root.addView(fullRepeatBtn);

        playerDialog.setContentView(root);
        Window w = playerDialog.getWindow();
        if (w != null) {
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
        }
        playerDialog.show();
        refreshSnapshotUI();
    }

    private void showStatsDialog() {
        String raw = NativeBridge.nativeCleanupAndGetStatsJson();
        int trackCount = 0;
        int plCount = 0;
        long tracksBytes = 0;
        long metaBytes = 0;
        int orphans = 0;
        long freed = 0;
        int decBuf = 0;
        try {
            JSONObject o = new JSONObject(raw);
            trackCount = o.optInt("track_count", 0);
            plCount = o.optInt("playlist_count", 0);
            tracksBytes = o.optLong("tracks_bytes", 0);
            metaBytes = o.optLong("metadata_bytes", 0);
            orphans = o.optInt("orphan_files_removed", 0);
            freed = o.optLong("orphan_bytes_freed", 0);
            decBuf = o.optInt("pcm_buffer_bytes", 0);
        } catch (Exception ignored) {
        }

        Debug.MemoryInfo mi = new Debug.MemoryInfo();
        Debug.getMemoryInfo(mi);
        long pssKb = mi.getTotalPss();
        long javaUsedBytes = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();

        String discord;
        try {
            discord = DiscordBridge.nativeStatus();
        } catch (Throwable t) {
            discord = "không tải được SDK";
        }

        String msg = "• Discord: " + discord + "\n"
                + "• Ảnh bìa Discord: " + DiscordCover.status() + "\n"
                + "• RAM tiến trình (PSS): " + String.format(Locale.US, "%.1f MB", pssKb / 1024.0) + "\n"
                + "• Heap Java/UI: " + Models.formatBytes(javaUsedBytes) + "\n"
                + "• Buffer giải mã Rust: " + Models.formatBytes(decBuf) + "\n"
                + "• AudioTrack buffer: 8.0 KB (tái sử dụng)\n\n"
                + "• Số bài hát: " + trackCount + "\n"
                + "• Playlist tùy chỉnh: " + plCount + "\n"
                + "• Dung lượng MP3: " + Models.formatBytes(tracksBytes) + "\n"
                + "• Dữ liệu thư viện: " + Models.formatBytes(metaBytes) + "\n"
                + "• File rác đã dọn: " + orphans + " (" + Models.formatBytes(freed) + ")";

        new AlertDialog.Builder(this)
                .setTitle("Tối ưu RAM & Storage")
                .setMessage(msg)
                .setPositiveButton("Đóng", null)
                .show();
    }
}
