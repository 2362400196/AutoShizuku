package com.shizuku.toolbox.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Build;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

/**
 * 全屏手势拾取视图（用于悬浮操控）：
 * 覆盖在其他应用上方并轻微压暗画面，用户点按或拖动后，
 * 通过 raw 坐标（屏幕绝对坐标）回调目标位置。
 */
public class GesturePickerView extends View {

    public interface Listener {
        void onTap(float x, float y);

        void onSwipe(float x1, float y1, float x2, float y2, int durationMs);
    }

    private static final String HINT = "点按目标位置 · 拖动以滑动";

    private final float density;
    private final int touchSlop;

    private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private Listener listener;

    private int activePointerId = -1;
    private float downX, downY;
    private float curX, curY;
    private float downRawX, downRawY;
    private long downTime;
    private boolean dragging;
    private boolean touched;

    public GesturePickerView(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();

        haloPaint.setStyle(Paint.Style.STROKE);
        haloPaint.setStrokeWidth(6f * density);
        haloPaint.setColor(0x99FFFFFF);

        linePaint.setStyle(Paint.Style.STROKE);
        linePaint.setStrokeWidth(3f * density);
        linePaint.setStrokeCap(Paint.Cap.ROUND);
        linePaint.setColor(0xFFF59E0B);

        dotPaint.setStyle(Paint.Style.FILL);
        dotPaint.setColor(0xFFF59E0B);

        pillPaint.setStyle(Paint.Style.FILL);
        pillPaint.setColor(0xDD0D1117);

        textPaint.setColor(0xFFFFFFFF);
        textPaint.setTextSize(14f * density);
        textPaint.setTextAlign(Paint.Align.CENTER);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        // 轻微压暗，仍能看清底层应用
        canvas.drawColor(0x55000000);

        // 顶部提示
        float top = 56f * density;
        float h = 36f * density;
        float tw = textPaint.measureText(HINT);
        float padH = 16f * density;
        float left = (getWidth() - tw) / 2f - padH;
        float right = (getWidth() + tw) / 2f + padH;
        float radius = h / 2f;
        RectF pill = new RectF(left, top, right, top + h);
        canvas.drawRoundRect(pill, radius, radius, pillPaint);
        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float baseline = top + h / 2f - (fm.ascent + fm.descent) / 2f;
        canvas.drawText(HINT, getWidth() / 2f, baseline, textPaint);

        if (!touched) {
            return;
        }
        if (dragging) {
            canvas.drawLine(downX, downY, curX, curY, haloPaint);
            canvas.drawLine(downX, downY, curX, curY, linePaint);
            canvas.drawCircle(downX, downY, 9f * density, haloPaint);
            canvas.drawCircle(downX, downY, 6f * density, dotPaint);
            canvas.drawCircle(curX, curY, 9f * density, haloPaint);
            canvas.drawCircle(curX, curY, 6f * density, dotPaint);
        } else {
            float r = 20f * density;
            canvas.drawCircle(curX, curY, r, haloPaint);
            canvas.drawCircle(curX, curY, r, linePaint);
            canvas.drawCircle(curX, curY, 4f * density, dotPaint);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                activePointerId = event.getPointerId(0);
                downX = curX = event.getX();
                downY = curY = event.getY();
                downRawX = rawX(event, 0);
                downRawY = rawY(event, 0);
                downTime = event.getEventTime();
                dragging = false;
                touched = true;
                invalidate();
                return true;

            case MotionEvent.ACTION_MOVE: {
                int index = event.findPointerIndex(activePointerId);
                if (index < 0) {
                    return true;
                }
                curX = event.getX(index);
                curY = event.getY(index);
                if (!dragging && Math.hypot(curX - downX, curY - downY) > touchSlop) {
                    dragging = true;
                }
                invalidate();
                return true;
            }

            case MotionEvent.ACTION_UP: {
                if (activePointerId < 0) {
                    return true;
                }
                int index = event.findPointerIndex(activePointerId);
                if (index < 0) {
                    index = 0;
                }
                float upRawX = rawX(event, index);
                float upRawY = rawY(event, index);
                long duration = event.getEventTime() - downTime;
                boolean isTap = !dragging;
                float tapRawX = downRawX;
                float tapRawY = downRawY;
                activePointerId = -1;
                touched = false;
                dragging = false;
                invalidate();

                if (listener != null) {
                    if (isTap) {
                        listener.onTap(tapRawX, tapRawY);
                    } else {
                        int d = (int) Math.max(150, Math.min(duration, 1500));
                        listener.onSwipe(downRawX, downRawY, upRawX, upRawY, d);
                    }
                }
                return true;
            }

            case MotionEvent.ACTION_CANCEL:
                activePointerId = -1;
                touched = false;
                dragging = false;
                invalidate();
                return true;

            default:
                return super.onTouchEvent(event);
        }
    }

    private static float rawX(MotionEvent event, int index) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return event.getRawX(index);
        }
        return event.getRawX() + (event.getX(index) - event.getX(0));
    }

    private static float rawY(MotionEvent event, int index) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return event.getRawY(index);
        }
        return event.getRawY() + (event.getY(index) - event.getY(0));
    }
}
