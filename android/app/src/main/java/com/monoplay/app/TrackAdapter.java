package com.monoplay.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class TrackAdapter extends BaseAdapter {
    public interface Listener {
        void onTrackClick(Models.TrackItem track, int position);
        void onTrackMenu(View anchor, Models.TrackItem track);
        void onTrackCover(Models.TrackItem track);
        void onTrackLongPress(int position);
    }

    private final Context ctx;
    private final Listener listener;
    private final List<Models.TrackItem> items = new ArrayList<>();
    private String playingTrackId = "";
    private boolean isPlaying = false;
    private int dragging = -1;

    public void setDragging(int position) {
        dragging = position;
        notifyDataSetChanged();
    }

    public void move(int from, int to) {
        items.add(to, items.remove(from));
    }

    public TrackAdapter(Context ctx, Listener listener) {
        this.ctx = ctx;
        this.listener = listener;
    }

    public void submit(List<Models.TrackItem> newItems, String currentId, boolean playing) {
        items.clear();
        items.addAll(newItems);
        this.playingTrackId = currentId == null ? "" : currentId;
        this.isPlaying = playing;
        notifyDataSetChanged();
    }

    public void setPlayingState(String currentId, boolean playing) {
        String id = currentId == null ? "" : currentId;
        if (!id.equals(this.playingTrackId) || playing != this.isPlaying) {
            this.playingTrackId = id;
            this.isPlaying = playing;
            notifyDataSetChanged();
        }
    }

    @Override
    public int getCount() {
        return items.size();
    }

    @Override
    public Models.TrackItem getItem(int position) {
        return items.get(position);
    }

    @Override
    public long getItemId(int position) {
        return position;
    }

    private int dp(float v) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, ctx.getResources().getDisplayMetrics()
        );
    }

    private static final class Holder {
        LinearLayout root;
        TextView indexView;
        ImageView coverView;
        TextView titleView;
        TextView metaView;
        ImageButton moreBtn;
    }

    @Override
    public View getView(int position, View convertView, ViewGroup parent) {
        Holder h;
        if (convertView == null) {
            h = new Holder();
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(16), dp(12), dp(8), dp(12));

            TextView idx = new TextView(ctx);
            LinearLayout.LayoutParams idxLp = new LinearLayout.LayoutParams(dp(34), ViewGroup.LayoutParams.WRAP_CONTENT);
            idxLp.rightMargin = dp(8);
            idx.setLayoutParams(idxLp);
            idx.setGravity(Gravity.CENTER);
            idx.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            idx.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);

            LinearLayout textCol = new LinearLayout(ctx);
            textCol.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            textCol.setLayoutParams(colLp);

            TextView title = new TextView(ctx);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);

            TextView meta = new TextView(ctx);
            meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            meta.setTextColor(Color.parseColor("#888888"));
            meta.setSingleLine(true);
            meta.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            metaLp.topMargin = dp(2);
            meta.setLayoutParams(metaLp);

            textCol.addView(title);
            textCol.addView(meta);

            ImageButton more = new ImageButton(ctx);
            LinearLayout.LayoutParams moreLp = new LinearLayout.LayoutParams(dp(40), dp(40));
            more.setLayoutParams(moreLp);
            more.setImageResource(R.drawable.ic_more);
            more.setBackgroundColor(Color.TRANSPARENT);
            more.setContentDescription("Tùy chọn bài hát");

            ImageView cover = new ImageView(ctx);
            LinearLayout.LayoutParams coverLp = new LinearLayout.LayoutParams(dp(44), dp(44));
            coverLp.rightMargin = dp(10);
            cover.setLayoutParams(coverLp);
            cover.setContentDescription("Thêm hoặc đổi ảnh bìa");

            row.addView(idx);
            row.addView(cover);
            row.addView(textCol);
            row.addView(more);

            h.root = row;
            h.indexView = idx;
            h.coverView = cover;
            h.titleView = title;
            h.metaView = meta;
            h.moreBtn = more;
            row.setTag(h);
            convertView = row;
        } else {
            h = (Holder) convertView.getTag();
        }

        final Models.TrackItem item = items.get(position);
        boolean active = !playingTrackId.isEmpty() && playingTrackId.equals(item.id);

        if (active) {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.parseColor("#141414"));
            bg.setStroke(dp(1), Color.parseColor("#333333"));
            h.root.setBackground(bg);
            h.indexView.setText(isPlaying ? "▶" : "❚❚");
            h.indexView.setTextColor(Color.WHITE);
            h.titleView.setTextColor(Color.WHITE);
            h.titleView.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        } else {
            h.root.setBackgroundColor(Color.BLACK);
            h.indexView.setText(String.format(Locale.US, "%02d", position + 1));
            h.indexView.setTextColor(Color.parseColor("#666666"));
            h.titleView.setTextColor(Color.parseColor("#EAEAEA"));
            h.titleView.setTypeface(Typeface.DEFAULT, Typeface.NORMAL);
        }

        Bitmap art = Covers.load(ctx, item.coverFile, dp(44));
        if (art != null) {
            h.coverView.setBackground(null);
            h.coverView.setScaleType(ImageView.ScaleType.CENTER_CROP);
            h.coverView.setImageBitmap(art);
        } else {
            h.coverView.setBackgroundColor(Color.parseColor("#1C1C1C"));
            h.coverView.setScaleType(ImageView.ScaleType.CENTER);
            h.coverView.setImageResource(R.drawable.ic_plus_dark);
            h.coverView.setColorFilter(Color.parseColor("#888888"));
        }
        if (art != null) h.coverView.clearColorFilter();
        h.coverView.setOnClickListener(v -> listener.onTrackCover(item));
        h.titleView.setText(item.title);
        h.metaView.setText(item.artist
                + "  •  " + Models.formatTime(item.durationMs)
                + "  •  " + Models.formatBytes(item.sizeBytes));

        h.root.setOnClickListener(v -> listener.onTrackClick(item, position));
        h.root.setAlpha(position == dragging ? 0.5f : 1f);
        h.root.setOnLongClickListener(v -> {
            listener.onTrackLongPress(position);
            return true;
        });
        h.moreBtn.setOnClickListener(v -> listener.onTrackMenu(v, item));

        return convertView;
    }
}
