package com.simple.camera;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

public class OverlayView extends View {

    private boolean showGrid = false;
    private final Paint gridPaint = new Paint();
    private final Paint focusPaint = new Paint();
    private float focusX = -1f;
    private float focusY = -1f;
    private long focusShowUntil = 0L;

    public OverlayView(Context context) {
        super(context);
        init();
    }

    public OverlayView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public OverlayView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        float density = getResources().getDisplayMetrics().density;
        gridPaint.setColor(0x55FFFFFF);
        gridPaint.setStrokeWidth(1f * density);

        focusPaint.setColor(0xFFFFD600);
        focusPaint.setStyle(Paint.Style.STROKE);
        focusPaint.setStrokeWidth(2f * density);
        focusPaint.setAntiAlias(true);
    }

    public void setShowGrid(boolean show) {
        this.showGrid = show;
        postInvalidate();
    }

    public boolean isShowGrid() {
        return showGrid;
    }

    public void showFocusRing(float x, float y) {
        this.focusX = x;
        this.focusY = y;
        this.focusShowUntil = System.currentTimeMillis() + 1200L;
        postInvalidate();
        postDelayed(this::invalidate, 1250L);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) return;

        if (showGrid) {
            float tw = w / 3f;
            float th = h / 3f;
            canvas.drawLine(tw, 0, tw, h, gridPaint);
            canvas.drawLine(2 * tw, 0, 2 * tw, h, gridPaint);
            canvas.drawLine(0, th, w, th, gridPaint);
            canvas.drawLine(0, 2 * th, w, 2 * th, gridPaint);
        }

        if (focusX >= 0 && System.currentTimeMillis() < focusShowUntil) {
            float r = 34f * getResources().getDisplayMetrics().density;
            canvas.drawRect(focusX - r, focusY - r, focusX + r, focusY + r, focusPaint);
        }
    }
}
