package com.monoplay.app;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import java.util.function.IntConsumer;
import java.util.function.IntFunction;

/** The general settings screen and the values it stores. */
final class Settings {
    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("settings", Context.MODE_PRIVATE);
    }

    static int volume(Context c, String trackId) {
        SharedPreferences p = prefs(c);
        return p.getInt("master", 100) * p.getInt("vol_" + trackId, 100) / 100;
    }

    static void show(MainActivity app, String trackId, String title, Runnable addLyrics) {
        LinearLayout box = new LinearLayout(app);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * app.getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, pad / 2);
        SharedPreferences p = prefs(app);

        slider(app, box, 20, Lyrics.leadMs(app) / 500,
                v -> "Lời hiện sớm: " + v / 2f + " giây", v -> Lyrics.setLeadMs(app, v * 500));
        slider(app, box, 40, p.getInt("master", 100) / 5,
                v -> "Âm lượng tất cả bài: " + v * 5 + "%",
                v -> p.edit().putInt("master", v * 5).apply());
        if (!trackId.isEmpty()) {
            slider(app, box, 40, p.getInt("vol_" + trackId, 100) / 5,
                    v -> "Riêng bài \"" + title + "\": " + v * 5 + "%",
                    v -> p.edit().putInt("vol_" + trackId, v * 5).apply());
        }
        toggle(app, box, "Nhạc to dần 2 giây khi qua bài", "fade");
        toggle(app, box, "Tự phát khi kết nối Bluetooth", "bt_auto");

        button(app, box, "Hẹn giờ tắt nhạc", () -> {
            int[] minutes = {0, 15, 30, 45, 60, 90};
            String[] names = {"Tắt hẹn giờ", "15 phút", "30 phút", "45 phút", "60 phút", "90 phút"};
            new AlertDialog.Builder(app).setItems(names, (d, i) -> app.startService(
                    new Intent(app, PlaybackService.class)
                            .setAction(PlaybackService.ACTION_SLEEP)
                            .putExtra("minutes", minutes[i]))).show();
        });
        if (!trackId.isEmpty()) button(app, box, "Thêm lời (.lrc) cho bài đang chọn", addLyrics);
        button(app, box, DiscordSession.isLoggedIn(app) ? "Đăng xuất Discord" : "Đăng nhập Discord", () -> {
            if (DiscordSession.isLoggedIn(app)) DiscordSession.logout(app);
            else DiscordSession.login();
        });

        ScrollView scroll = new ScrollView(app);
        scroll.addView(box);
        new AlertDialog.Builder(app).setTitle("Cài đặt").setView(scroll)
                .setPositiveButton("Xong", null).show();
    }

    private static void slider(Context c, LinearLayout box, int max, int value,
                               IntFunction<String> label, IntConsumer save) {
        TextView text = new TextView(c);
        text.setText(label.apply(value));
        SeekBar bar = new SeekBar(c);
        bar.setMax(max);
        bar.setProgress(value);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int v, boolean user) {
                text.setText(label.apply(v));
                if (user) save.accept(v);
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        box.addView(text);
        box.addView(bar);
    }

    private static void toggle(Context c, LinearLayout box, String name, String key) {
        Switch s = new Switch(c);
        s.setText(name);
        s.setChecked(prefs(c).getBoolean(key, true));
        s.setOnCheckedChangeListener((v, on) -> prefs(c).edit().putBoolean(key, on).apply());
        box.addView(s);
    }

    private static void button(Context c, LinearLayout box, String name, Runnable run) {
        Button b = new Button(c);
        b.setText(name);
        b.setOnClickListener(v -> run.run());
        box.addView(b);
    }
}
