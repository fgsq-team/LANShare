package com.fgsqw.lanshare.widget;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Rect;
import android.graphics.Shader;
import android.util.AttributeSet;

import androidx.core.content.ContextCompat;

import com.fgsqw.lanshare.R;
import com.google.zxing.ResultPoint;
import com.journeyapps.barcodescanner.ViewfinderView;

import java.util.ArrayList;
import java.util.List;

/**
 * 自定义扫描界面
 */

public class QrView extends ViewfinderView {

    private static final int LASER_HEIGHT_DP = 4;
    private static final int CORNER_ARM_DP = 22;
    private static final int CORNER_THICKNESS_DP = 3;

    public int laserLinePosition = 0;
    public float[] position = new float[]{0f, 0.5f, 1f};
    public int[] colors = new int[]{0x0027B14D, 0xff27B14D, 0x0027B14D};
    private LinearGradient linearGradient;
    private Rect gradientFrame;
    private final int screenRate;
    private final int cornerThickness;
    private final int laserHeight;
    private final int cornerColor;

    public QrView(Context context, AttributeSet attrs) {
        super(context, attrs);
        float density = context.getResources().getDisplayMetrics().density;
        screenRate = (int) (CORNER_ARM_DP * density);
        cornerThickness = (int) (CORNER_THICKNESS_DP * density);
        laserHeight = (int) (LASER_HEIGHT_DP * density);
        cornerColor = ContextCompat.getColor(context, R.color.colorPrimary);
    }

    @Override
    public void onDraw(Canvas canvas) {
        refreshSizes();

        if (framingRect == null || previewFramingRect == null) {
            return;
        }

        Rect frame = framingRect;
        Rect previewFrame = previewFramingRect;

        int width = getWidth();
        int height = getHeight();

        // 绘制4个角
        paint.setColor(cornerColor);
        canvas.drawRect(frame.left, frame.top, frame.left + screenRate, frame.top + cornerThickness, paint);
        canvas.drawRect(frame.left, frame.top, frame.left + cornerThickness, frame.top + screenRate, paint);

        canvas.drawRect(frame.right - screenRate, frame.top, frame.right, frame.top + cornerThickness, paint);
        canvas.drawRect(frame.right - cornerThickness, frame.top, frame.right, frame.top + screenRate, paint);

        canvas.drawRect(frame.left, frame.bottom - cornerThickness, frame.left + screenRate, frame.bottom, paint);
        canvas.drawRect(frame.left, frame.bottom - screenRate, frame.left + cornerThickness, frame.bottom, paint);

        canvas.drawRect(frame.right - screenRate, frame.bottom - cornerThickness, frame.right, frame.bottom, paint);
        canvas.drawRect(frame.right - cornerThickness, frame.bottom - screenRate, frame.right, frame.bottom, paint);

        // 画出外部（即构图矩形之外）变暗
        paint.setColor(resultBitmap != null ? resultColor : maskColor);
        canvas.drawRect(0, 0, width, frame.top, paint);
        canvas.drawRect(0, frame.top, frame.left, frame.bottom, paint);
        canvas.drawRect(frame.right, frame.top, width, frame.bottom, paint);
        canvas.drawRect(0, frame.bottom, width, height, paint);

        if (resultBitmap != null) {
            // Draw the opaque result bitmap over the scanning rectangle
            paint.setAlpha(CURRENT_POINT_OPACITY);
            canvas.drawBitmap(resultBitmap, null, frame, paint);
        } else {
            laserLinePosition = laserLinePosition + 8;
            if (laserLinePosition >= frame.height()) {
                laserLinePosition = 0;
            }
            // 渐变只跟框宽有关，框没变就复用，扫描线靠 canvas 平移；每帧新建 shader 会持续触发 GC
            if (linearGradient == null || !frame.equals(gradientFrame)) {
                linearGradient = new LinearGradient(frame.left + 1, 0, frame.right - 1, 0, colors, position,
                        Shader.TileMode.CLAMP);
                gradientFrame = new Rect(frame);
            }
            paint.setShader(linearGradient);
            canvas.save();
            canvas.translate(0, frame.top + laserLinePosition);
            canvas.drawRect(frame.left + 1, 0, frame.right - 1, laserHeight, paint);
            canvas.restore();
            paint.setShader(null);
            float scaleX = frame.width() / (float) previewFrame.width();
            float scaleY = frame.height() / (float) previewFrame.height();

            List<ResultPoint> currentPossible = possibleResultPoints;
            List<ResultPoint> currentLast = lastPossibleResultPoints;
            int frameLeft = frame.left;
            int frameTop = frame.top;
            if (currentPossible.isEmpty()) {
                lastPossibleResultPoints = null;
            } else {
                possibleResultPoints = new ArrayList<>(5);
                lastPossibleResultPoints = currentPossible;
                paint.setAlpha(CURRENT_POINT_OPACITY);
                paint.setColor(resultPointColor);
                for (ResultPoint point : currentPossible) {
                    canvas.drawCircle(frameLeft + (int) (point.getX() * scaleX), frameTop + (int) (point.getY() * scaleY), POINT_SIZE, paint);
                }
            }
            if (currentLast != null) {
                paint.setAlpha(CURRENT_POINT_OPACITY / 2);
                paint.setColor(resultPointColor);
                float radius = POINT_SIZE / 2.0f;
                for (ResultPoint point : currentLast) {
                    canvas.drawCircle(frameLeft + (int) (point.getX() * scaleX), frameTop + (int) (point.getY() * scaleY), radius, paint);
                }
            }
            postInvalidateDelayed(16, frame.left, frame.top, frame.right, frame.bottom);
        }
    }
}
