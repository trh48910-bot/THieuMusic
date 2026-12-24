package com.monoplay.app;

import android.content.Context;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.widget.ListView;

/** Long-press a row, then drag it up or down. */
final class DragListView extends ListView {
    interface OnDrop {
        void onDrop(String trackId, int toIndex);
    }

    private final TrackAdapter rows;
    private final OnDrop onDrop;
    private int dragPos = -1;
    private int startPos = -1;
    private float lastY;

    DragListView(Context c, TrackAdapter adapter, OnDrop onDrop) {
        super(c);
        this.rows = adapter;
        this.onDrop = onDrop;
    }

    void startDrag(int position) {
        startPos = dragPos = position;
        rows.setDragging(position);
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        lastY = e.getY();
        if (dragPos < 0) return super.dispatchTouchEvent(e);
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_MOVE) {
            int edge = getHeight() / 8;
            if (lastY < edge) scrollListBy(-edge / 4);
            else if (lastY > getHeight() - edge) scrollListBy(edge / 4);
            int over = pointToPosition(getWidth() / 2, (int) lastY);
            if (over != INVALID_POSITION && over != dragPos) {
                rows.move(dragPos, over);
                dragPos = over;
                rows.setDragging(over);
            }
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            int to = dragPos;
            dragPos = -1;
            rows.setDragging(-1);
            // Release the pressed child without firing its click.
            MotionEvent cancel = MotionEvent.obtain(e);
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            super.dispatchTouchEvent(cancel);
            cancel.recycle();
            if (to != startPos) onDrop.onDrop(rows.getItem(to).id, to);
        }
        return true;
    }
}
