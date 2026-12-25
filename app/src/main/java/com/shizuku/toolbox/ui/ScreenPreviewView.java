package com.shizuku.toolbox.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.ViewConfiguration;

import androidx.annotation.Nullable;

/**
 * 截屏预览视图：
 * - 以 FIT_CENTER 显示截图，并把视图坐标映射回屏幕像素坐标（截图分辨率与屏幕一致）
 * - 支持点按 / 拖动两种手势回调
 * - 绘制点按圆环与滑动轨迹作为反馈
 */
public class ScreenPreviewView extends androidx.appcompat.widget.AppCompatImageView {

    public interface Listener {
        void onTap(int x, int y);

        void onSwipe(int x1, int y1, int x2, int y2);
    }

    private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final RectF imageRect = new RectF();
    private final float density;

    private Bitmap screenBitmap;
    private Listener listener;
    private boolean touchEnabled = true;
    private int touchSlop;

    private int activePointerId = -1;
    private float downX, downY;
    private float curX, curY;
    private boolean dragging;
    private boolean touching;

    /** 上次手势的标记（位图坐标） */
    private float[] tapMarker;
    private float[] swipeMarker;

    public ScreenPreviewView(Context context) {
        this(context, null);
    }

    public ScreenPreviewView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        density = context.getResources().getDisplayMetrics().density;
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        setScaleType(ScaleType.FIT_CENTER);

        haloPaint.setStyle(Paint.Style.STROKE);
        haloPaint.setStrokeWidth(6f * density);
        haloPaint.setColor(0x99FFFFFF);

        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(3f * density);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        strokePaint.setColor(0xFFF59E0B);

        dotPaint.setStyle(Paint.Style.FILL);
        dotPaint.setColor(0xFFF59E0B);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setTouchEnabled(boolean enabled) {
        this.touchEnabled = enabled;
    }

    public boolean isInteracting() {
        return touching;
    }

    public void showBitmap(Bitmap bitmap) {
        screenBitmap = bitmap;
        tapMarker = null;
        swipeMarker = null;
        dragging = false;
        touching = false;
        activePointerId = -1;
        setImageBitmap(bitmap);
        updateImageRect();
        invalidate();
    }

    public Bitmap getScreenBitmap() {
        return screenBitmap;
    }

    public void clearBitmap() {
        screenBitmap = null;
        tapMarker = null;
        swipeMarker = null;
        touching = false;
        dragging = false;
        setImageDrawable(null);
        imageRect.setEmpty();
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        updateImageRect();
    }

    private void updateImageRect() {
        if (screenBitmap == null || getWidth() == 0 || getHeight() == 0) {
            imageRect.setEmpty();
            return;
        }
        float viewW = getWidth() - getPaddingLeft() - getPaddingRight();
        float viewH = getHeight() - getPaddingTop() - getPaddingBottom();
        float bw = screenBitmap.getWidth();
        float bh = screenBitmap.getHeight();
        if (viewW <= 0 || viewH <= 0 || bw <= 0 || bh <= 0) {
            imageRect.setEmpty();
            return;
        }
        float scale = Math.min(viewW / bw, viewH / bh);
        float dw = bw * scale;
        float dh = bh * scale;
        float left = getPaddingLeft() + (viewW - dw) / 2f;
        float top = getPaddingTop() + (viewH - dh) / 2f;
        imageRect.set(left, top, left + dw, top + dh);
    }

    private float toViewX(float bitmapX) {
        return imageRect.left + bitmapX / screenBitmap.getWidth() * imageRect.width();
    }

    private float toViewY(float bitmapY) {
        return imageRect.top + bitmapY / screenBitmap.getHeight() * imageRect.height();
    }

    private int toBitmapX(float viewX) {
        float ratio = (viewX - imageRect.left) / imageRect.width();
        int x = Math.round(ratio * screenBitmap.getWidth());
        return clamp(x, 0, screenBitmap.getWidth() - 1);
    }

    private int toBitmapY(float viewY) {
        float ratio = (viewY - imageRect.top) / imageRect.height();
        int y = Math.round(ratio * screenBitmap.getHeight());
        return clamp(y, 0, screenBitmap.getHeight() - 1);
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (screenBitmap == null || imageRect.isEmpty()) {
            return;
        }
        if (swipeMarker != null && swipeMarker.length == 4) {
            drawSwipe(canvas,
                    toViewX(swipeMarker[0]), toViewY(swipeMarker[1]),
                    toViewX(swipeMarker[2]), toViewY(swipeMarker[3]));
        }
        if (tapMarker != null && tapMarker.length == 2) {
            drawTap(canvas, toViewX(tapMarker[0]), toViewY(tapMarker[1]));
        }
        if (touching) {
            if (dragging) {
                drawSwipe(canvas, downX, downY, curX, curY);
            } else {
                drawTap(canvas, curX, curY);
            }
        }
    }

    private void drawTap(Canvas canvas, float x, float y) {
        float r = 20f * density;
        canvas.drawCircle(x, y, r, haloPaint);
        canvas.drawCircle(x, y, r, strokePaint);
        canvas.drawCircle(x, y, 4f * density, dotPaint);
    }

    private void drawSwipe(Canvas canvas, float x1, float y1, float x2, float y2) {
        canvas.drawLine(x1, y1, x2, y2, haloPaint);
        canvas.drawLine(x1, y1, x2, y2, strokePaint);
        canvas.drawCircle(x1, y1, 9f * density, haloPaint);
        canvas.drawCircle(x1, y1, 6f * density, dotPaint);
        canvas.drawCircle(x2, y2, 9f * density, haloPaint);
        canvas.drawCircle(x2, y2, 6f * density, dotPaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!touchEnabled || screenBitmap == null || imageRect.isEmpty()) {
            return super.onTouchEvent(event);
        }

        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                downX = curX = event.getX();
                downY = curY = event.getY();
                if (!imageRect.contains(downX, downY)) {
                    activePointerId = -1;
                    touching = false;
                    return true;
                }
                activePointerId = event.getPointerId(0);
                dragging = false;
                touching = true;
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (activePointerId < 0) {
                    return true;
                }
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
                if (index >= 0) {
                    curX = event.getX(index);
                    curY = event.getY(index);
                }
                activePointerId = -1;
                touching = false;
                float startX = downX;
                float startY = downY;
                float endX = curX;
                float endY = curY;
                boolean isTap = !dragging;
                dragging = false;
                invalidate();

                if (isTap) {
                    int bx = toBitmapX(startX);
                    int by = toBitmapY(startY);
                    tapMarker = new float[]{bx, by};
                    swipeMarker = null;
                    invalidate();
                    performClick();
                    if (listener != null) {
                        listener.onTap(bx, by);
                    }
                } else {
                    endX = clampFloat(endX, imageRect.left, imageRect.right);
                    endY = clampFloat(endY, imageRect.top, imageRect.bottom);
                    int bx1 = toBitmapX(startX);
                    int by1 = toBitmapY(startY);
                    int bx2 = toBitmapX(endX);
                    int by2 = toBitmapY(endY);
                    swipeMarker = new float[]{bx1, by1, bx2, by2};
                    tapMarker = null;
                    invalidate();
                    if (listener != null) {
                        listener.onSwipe(bx1, by1, bx2, by2);
                    }
                }
                return true;
            }
            case MotionEvent.ACTION_CANCEL: {
                activePointerId = -1;
                touching = false;
                dragging = false;
                invalidate();
                return true;
            }
            default:
                return super.onTouchEvent(event);
        }
    }

    private static float clampFloat(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }
}
