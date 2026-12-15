package com.fgsqw.lanshare.widget;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.util.SparseArray;
import android.view.MotionEvent;
import android.view.View;

/**
 * 投屏观看页的手指回声层。
 * <p>被控端的画面要走完"采集 → 编码 → 网络 → 解码 → 上屏"才看得见，手指按下之后
 * 画面总要有几十到上百毫秒才动。这一层在本机立刻把每根手指的位置画出来，
 * "摸到哪"这件事变成零延迟可见；画的是自己的手指轨迹，不是远端光标，
 * 所以不会和画面里真正的指针混淆成两个东西（和系统"显示点按操作"同理）。</p>
 * <p>只负责画，不吃事件：事件仍然由上层回传给被控端。</p>
 *
 * @author fgsq
 * @version 1.0
 */
public class TouchEchoView extends View {

    /** 每根手指保留最近多少个采样点做拖尾 */
    private static final int TRAIL = 16;
    /** 拖尾点的存活时间：再老的点已经和当前动作无关，画出来只会糊成一片 */
    private static final long TRAIL_AGE_MS = 150L;
    /** 抬手之后圆环再停留一会儿，让"我确实点到了这里"有个收尾 */
    private static final long LIFT_HOLD_MS = 130L;
    /** 圆环描边 / 内部填充的基准透明度，淡出时按它等比缩 */
    private static final int RING_ALPHA = 204;
    private static final int FILL_ALPHA = 51;

    private static final class Trace {
        final float[] x = new float[TRAIL];
        final float[] y = new float[TRAIL];
        final long[] at = new long[TRAIL];
        /** 已写入的点数（还没写满环形缓冲时小于 TRAIL） */
        int count;
        /** 下一个写入位置 */
        int head;
        float lastX;
        float lastY;
        long lastAt;
        /** 已经抬手：圆环淡出后就整体删除 */
        boolean lifted;

        void add(float px, float py, long t) {
            x[head] = px;
            y[head] = py;
            at[head] = t;
            head = (head + 1) % TRAIL;
            if (count < TRAIL) {
                count++;
            }
            lastX = px;
            lastY = py;
            lastAt = t;
            lifted = false;
        }
    }

    private final SparseArray<Trace> traces = new SparseArray<>();
    /**
     * 回声开关。
     * <p>不能靠 setVisibility(GONE) 关：这个 View 同时是触摸层，非 VISIBLE 的 View
     * 收不到事件，关了回声等于把远程触控一起关掉。所以只停绘制。</p>
     */
    private boolean echoEnabled = true;
    private final Paint ringStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trailPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float ringRadius;
    /** 淡出期间持续重绘的间隔 */
    private static final long FADE_STEP_MS = 16L;

    public TouchEchoView(Context context) {
        this(context, null);
    }

    public TouchEchoView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setWillNotDraw(false);
        float density = context.getResources().getDisplayMetrics().density;
        ringRadius = 13f * density;
        ringStroke.setStyle(Paint.Style.STROKE);
        ringStroke.setStrokeWidth(2f * density);
        ringStroke.setColor(Color.WHITE);
        ringStroke.setAlpha(RING_ALPHA);
        ringFill.setStyle(Paint.Style.FILL);
        ringFill.setColor(Color.WHITE);
        ringFill.setAlpha(FILL_ALPHA);
        trailPaint.setStyle(Paint.Style.STROKE);
        trailPaint.setStrokeWidth(4f * density);
        trailPaint.setStrokeCap(Paint.Cap.ROUND);
        trailPaint.setColor(0xFF9BE8FF);
    }

    /** 开关回声层；关掉时顺手清空，免得再打开时旧轨迹闪一下 */
    public void setEchoEnabled(boolean enabled) {
        echoEnabled = enabled;
        if (!enabled) {
            clearEcho();
        } else {
            invalidate();
        }
    }

    /**
     * 记录一帧触摸事件的全部采样点，包括系统为了省电合并进 history 的那些。
     * <p>history 不画的话，快速滑动时回声本身就只剩三五个折点，比真实手指还粗糙，
     * "跟手"的意义就没了。</p>
     */
    public void track(MotionEvent event) {
        if (event == null || !echoEnabled) {
            return;
        }
        int n = event.getPointerCount();
        int hist = event.getHistorySize();
        for (int k = 0; k < hist; k++) {
            long t = event.getHistoricalEventTime(k);
            for (int i = 0; i < n; i++) {
                trace(event.getPointerId(i)).add(event.getHistoricalX(i, k),
                        event.getHistoricalY(i, k), t);
            }
        }
        long t = event.getEventTime();
        for (int i = 0; i < n; i++) {
            trace(event.getPointerId(i)).add(event.getX(i), event.getY(i), t);
        }
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP) {
            Trace lifted = traces.get(event.getPointerId(event.getActionIndex()));
            if (lifted != null) {
                lifted.lifted = true;
            }
        } else if (action == MotionEvent.ACTION_CANCEL) {
            for (int i = 0, m = traces.size(); i < m; i++) {
                traces.valueAt(i).lifted = true;
            }
        }
        invalidate();
    }

    /** 关掉回声时清空，避免重新打开时旧轨迹闪一下 */
    public void clearEcho() {
        traces.clear();
        invalidate();
    }

    private Trace trace(int pointerId) {
        Trace t = traces.get(pointerId);
        if (t == null) {
            t = new Trace();
            traces.put(pointerId, t);
        }
        return t;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        long now = SystemClock.uptimeMillis();
        boolean fading = false;
        for (int i = traces.size() - 1; i >= 0; i--) {
            Trace tr = traces.valueAt(i);
            if (tr.lifted && now - tr.lastAt > LIFT_HOLD_MS) {
                traces.delete(traces.keyAt(i));
                continue;
            }
            int oldest = (tr.head - tr.count + TRAIL * 2) % TRAIL;
            for (int j = 1; j < tr.count; j++) {
                int b = (oldest + j) % TRAIL;
                int a = (oldest + j - 1) % TRAIL;
                long age = now - tr.at[b];
                if (age > TRAIL_AGE_MS) {
                    continue;
                }
                int alpha = (int) (140L * (TRAIL_AGE_MS - age) / TRAIL_AGE_MS
                        * j / tr.count);
                trailPaint.setAlpha(alpha);
                canvas.drawLine(tr.x[a], tr.y[a], tr.x[b], tr.y[b], trailPaint);
                fading = true;
            }
            if (!tr.lifted) {
                canvas.drawCircle(tr.lastX, tr.lastY, ringRadius, ringFill);
                canvas.drawCircle(tr.lastX, tr.lastY, ringRadius, ringStroke);
                fading = true;
            } else {
                // 抬手：圆环淡出，位置不再更新
                int alpha = (int) (RING_ALPHA * (LIFT_HOLD_MS - (now - tr.lastAt)) / LIFT_HOLD_MS);
                if (alpha < 0) {
                    alpha = 0;
                }
                ringStroke.setAlpha(alpha);
                ringFill.setAlpha(alpha * FILL_ALPHA / RING_ALPHA);
                canvas.drawCircle(tr.lastX, tr.lastY, ringRadius, ringFill);
                canvas.drawCircle(tr.lastX, tr.lastY, ringRadius, ringStroke);
                ringStroke.setAlpha(RING_ALPHA);
                ringFill.setAlpha(FILL_ALPHA);
                fading = true;
            }
        }
        if (fading) {
            postInvalidateDelayed(FADE_STEP_MS);
        }
    }
}
