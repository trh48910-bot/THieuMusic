package com.monoplay.app;

import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Intent;
import android.net.Uri;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Dialog flow around the Rust link downloader. */
final class LinkImport {
    static final int REQ_COVER = 2005;

    private final MainActivity app;
    private final ExecutorService pool = Executors.newSingleThreadExecutor();
    private File audio, cover;
    private ImageView preview;

    LinkImport(MainActivity app) {
        this.app = app;
    }

    void ask(LinearLayout wrap, EditText input, String playlistId) {
        wrap.addView(input);
        new AlertDialog.Builder(app)
                .setTitle("Thêm từ TikTok / YouTube")
                .setView(wrap)
                .setNegativeButton("Hủy", null)
                .setPositiveButton("Tải MP3", (d, w) -> fetch(input.getText().toString(), playlistId))
                .show();
    }

    private void fetch(String link, String playlistId) {
        ProgressDialog busy = ProgressDialog.show(app, null, "Đang tải nhạc...", true, false);
        pool.execute(() -> {
            String error = null;
            JSONObject info = null;
            try {
                NativeBridge.nativeInit(app.getFilesDir().getAbsolutePath());
                info = ok(NativeBridge.nativeProbeLink(link,
                        app.getString(R.string.cobalt_url), app.getString(R.string.cobalt_key)));
                discard();
                audio = File.createTempFile("link", ".mp3", app.getCacheDir());
                ok(NativeBridge.nativeDownload(info.getString("audio_url"), audio.getPath(), true));
                cover = fetchCover(info.optString("cover_url"));
            } catch (Exception e) {
                error = e.getMessage();
            }
            final String err = error;
            final JSONObject found = info;
            app.runOnUiThread(() -> {
                if (app.isFinishing() || app.isDestroyed()) return;
                busy.dismiss();
                if (err != null) {
                    discard();
                    toast(err);
                } else if ("tiktok".equals(found.optString("source"))) {
                    confirm(found.optString("title"), playlistId);
                } else {
                    save(found.optString("title"), playlistId);
                }
            });
        });
    }

    /** A missing cover never blocks the song. */
    private File fetchCover(String url) {
        if (url.isEmpty()) return null;
        File raw = new File(app.getCacheDir(), "link-cover.raw");
        try {
            ok(NativeBridge.nativeDownload(url, raw.getPath(), false));
            return Covers.importToTemp(app, Uri.fromFile(raw));
        } catch (Exception e) {
            return null;
        } finally {
            raw.delete();
        }
    }

    private void confirm(String title, String playlistId) {
        float dp = app.getResources().getDisplayMetrics().density;
        LinearLayout wrap = new LinearLayout(app);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
        int pad = (int) (18 * dp);
        wrap.setPadding(pad, pad / 2, pad, 0);

        preview = new ImageView(app);
        preview.setScaleType(ImageView.ScaleType.CENTER_CROP);
        showCover();
        wrap.addView(preview, new LinearLayout.LayoutParams((int) (160 * dp), (int) (160 * dp)));

        Button change = new Button(app);
        change.setText("Đổi ảnh bìa");
        change.setOnClickListener(v -> {
            Intent pick = new Intent(Intent.ACTION_GET_CONTENT).setType("image/*");
            app.startActivityForResult(pick, REQ_COVER);
        });
        wrap.addView(change);

        EditText name = new EditText(app);
        name.setText(title);
        name.setHint("Tên bài hát");
        wrap.addView(name, new LinearLayout.LayoutParams(-1, -2));

        new AlertDialog.Builder(app)
                .setTitle("Đặt tên và ảnh bìa")
                .setView(wrap)
                .setCancelable(false)
                .setNegativeButton("Hủy", (d, w) -> discard())
                .setPositiveButton("Thêm vào", (d, w) -> save(name.getText().toString(), playlistId))
                .show();
    }

    void onCoverPicked(Uri uri) {
        try {
            File next = Covers.importToTemp(app, uri);
            if (cover != null) cover.delete();
            cover = next;
            showCover();
        } catch (Exception e) {
            toast("Không đọc được ảnh");
        }
    }

    private void showCover() {
        if (preview == null) return;
        if (cover == null) preview.setImageResource(R.drawable.ic_launcher_fg);
        else preview.setImageBitmap(android.graphics.BitmapFactory.decodeFile(cover.getPath()));
    }

    private void save(String title, String playlistId) {
        try {
            JSONObject slot = ok(NativeBridge.nativeAllocateImportSlot());
            File dst = new File(slot.getString("path"));
            dst.getParentFile().mkdirs();
            if (audio == null || !audio.renameTo(dst)) throw new Exception("Không lưu được file");
            String id = slot.getString("id");
            ok(NativeBridge.nativeFinalizeImport(id, slot.getString("file_name"), title, playlistId));
            // The MP3's own ID3 title wins inside the store, so apply the chosen name afterwards.
            if (!title.trim().isEmpty()) ok(NativeBridge.nativeRenameTrack(id, title.trim()));
            if (cover != null) ok(NativeBridge.nativeSetTrackCover(id, cover.getPath()));
            toast("Đã thêm bài hát!");
        } catch (Exception e) {
            toast(e.getMessage());
        }
        discard();
        app.onLinkImported();
    }

    private void discard() {
        if (audio != null) audio.delete();
        if (cover != null) cover.delete();
        audio = null;
        cover = null;
    }

    private void toast(String message) {
        Toast.makeText(app, message, Toast.LENGTH_LONG).show();
    }

    private static JSONObject ok(String raw) throws Exception {
        JSONObject o = new JSONObject(raw);
        if (!o.optBoolean("ok", false)) throw new Exception(o.optString("error", "Lỗi không rõ"));
        return o;
    }
}
