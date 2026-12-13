package com.fgsqw.lanshare.stream;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 采集限帧中继：VirtualDisplay → SurfaceTexture → GL → 编码器输入 Surface。
 * <p>为什么需要它：MediaProjection 会按屏幕刷新率（120Hz 屏就是 120fps）往 Surface 灌帧，
 * 而 Android 没有公开 API 让 VirtualDisplay 降刷新率（VirtualDisplayConfig 是 @SystemApi，
 * max-fps-to-encoder / Surface.setFrameRate 很多 ROM 直接忽略）。编码器不会自己丢帧，
 * 于是 8Mbps 被摊成每帧几十 kbps（糊），发送队列也跟着满（卡）。
 * <p>这里把虚拟屏的输出接到 SurfaceTexture，GL 线程只按目标帧率 {@code eglSwapBuffers}，
 * 多出来的帧在纹理更新时就被覆盖掉了——编码器稳定拿到 60fps，画质和发热都正常。
 * <p>额外代价是 1 帧延迟（约 16ms），相比省下来的码率与抖动完全值得。
 *
 * @author fgsq
 * @version 1.0
 */
public final class GlScreenRelay {

    /** EGL_RECORDABLE_ANDROID：给 MediaCodec 输入 Surface 用的私有属性，部分驱动要求 */
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    private static final String VERTEX_SHADER =
            "attribute vec4 aPos;\n"
                    + "attribute vec4 aTex;\n"
                    + "uniform mat4 uMatrix;\n"
                    + "varying vec2 vTex;\n"
                    + "void main() {\n"
                    + "    gl_Position = aPos;\n"
                    + "    vTex = (uMatrix * aTex).xy;\n"
                    + "}\n";

    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n"
                    + "precision mediump float;\n"
                    + "varying vec2 vTex;\n"
                    + "uniform samplerExternalOES sTex;\n"
                    + "void main() {\n"
                    + "    gl_FragColor = texture2D(sTex, vTex);\n"
                    + "}\n";

    private static final FloatBuffer QUAD = floatBuffer(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f);
    /** 纹理坐标带齐 4 个分量，直接喂给 getTransformMatrix 返回的 4x4 矩阵 */
    private static final FloatBuffer TEX_COORD = floatBuffer(
            0f, 0f, 0f, 1f,
            1f, 0f, 0f, 1f,
            0f, 1f, 0f, 1f,
            1f, 1f, 0f, 1f);

    /** 编码器输入 Surface 的尺寸（GL viewport 按它，决定最终码流分辨率） */
    private final int width;
    private final int height;
    /** VirtualDisplay / SurfaceTexture 的尺寸：必须等于物理屏，AUTO_MIRROR 才不会裁画面 */
    private final int captureWidth;
    private final int captureHeight;
    private final long framePeriodNs;
    private final Surface outputSurface;

    private HandlerThread thread;
    private Handler handler;

    private SurfaceTexture texture;
    private Surface inputSurface;

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private int program;
    private int textureId;
    private int aPos;
    private int aTex;
    private int uMatrix;

    private final float[] texMatrix = new float[16];
    private long nextDrawNs;
    private volatile boolean running;

    /**
     * @param captureWidth  VirtualDisplay 宽度（物理屏宽度）
     * @param captureHeight VirtualDisplay 高度（物理屏高度）
     * @param width         编码宽度（编码器输入 Surface 的宽度）
     * @param height        编码高度（编码器输入 Surface 的高度）
     * @param fps           目标出帧上限，实际由 {@code now + 1/fps} 排队控制
     * @param outputSurface 编码器 {@code createInputSurface()} 返回的 Surface
     */
    public GlScreenRelay(int captureWidth, int captureHeight, int width, int height,
                         int fps, Surface outputSurface) {
        this.captureWidth = Math.max(2, captureWidth & ~1);
        this.captureHeight = Math.max(2, captureHeight & ~1);
        this.width = Math.max(2, width & ~1);
        this.height = Math.max(2, height & ~1);
        this.framePeriodNs = 1_000_000_000L / Math.max(1, fps);
        this.outputSurface = outputSurface;
        android.opengl.Matrix.setIdentityM(texMatrix, 0);
    }

    /** 给 VirtualDisplay 用的 Surface（producer 写这里，我们做消费者） */
    public Surface getInputSurface() {
        return inputSurface;
    }

    /**
     * 启动中继并同步等待 EGL 就绪。
     *
     * @return false 表示 GL 初始化失败，调用方应回退为“虚拟屏直连编码器”
     */
    public boolean start() {
        if (running) {
            return true;
        }
        thread = new HandlerThread("screen-gl");
        thread.start();
        handler = new Handler(thread.getLooper());
        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] ok = new boolean[1];
        handler.post(() -> {
            // 先置 running：onFrameAvailable 里会判断它，否则虚拟屏头几帧（甚至静止画面
            // 唯一的首帧）会被丢掉，接收端就一直是黑的
            running = true;
            try {
                ok[0] = initEgl();
            } catch (Throwable e) {
                android.util.Log.w("GlScreenRelay", "EGL 初始化失败: " + e);
                releaseEgl();
                ok[0] = false;
            }
            if (!ok[0]) {
                running = false;
            }
            latch.countDown();
        });
        try {
            if (!latch.await(3, TimeUnit.SECONDS)) {
                stop();
                return false;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            stop();
            return false;
        }
        if (!ok[0]) {
            stop();
            return false;
        }
        android.util.Log.d("GlScreenRelay", "relay start capture=" + captureWidth + "x"
                + captureHeight + " encode=" + width + "x" + height
                + "@" + (1_000_000_000L / framePeriodNs));
        return true;
    }

    public void stop() {
        running = false;
        Handler h = handler;
        if (h != null) {
            h.removeCallbacksAndMessages(null);
            final CountDownLatch latch = new CountDownLatch(1);
            h.post(() -> {
                releaseEgl();
                latch.countDown();
            });
            try {
                latch.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (thread != null) {
            thread.quitSafely();
            try {
                thread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            thread = null;
        }
        handler = null;
    }

    private boolean initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            android.util.Log.w("GlScreenRelay", "eglGetDisplay 失败");
            return false;
        }
        int[] version = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            android.util.Log.w("GlScreenRelay", "eglInitialize 失败");
            return false;
        }
        int[] attribs = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
        };
        // 部分驱动不认 EGL_RECORDABLE_ANDROID，整条 chooseConfig 会直接失败，去掉再选一次
        int[] fallback = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        if (!EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, count, 0)
                || count[0] <= 0) {
            count[0] = 0;
            if (!EGL14.eglChooseConfig(eglDisplay, fallback, 0, configs, 0, 1, count, 0)
                    || count[0] <= 0) {
                android.util.Log.w("GlScreenRelay", "eglChooseConfig 失败");
                return false;
            }
        }
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        if (eglContext == null || eglContext == EGL14.EGL_NO_CONTEXT) {
            android.util.Log.w("GlScreenRelay", "eglCreateContext 失败");
            return false;
        }
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], outputSurface,
                new int[]{EGL14.EGL_NONE}, 0);
        if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
            android.util.Log.w("GlScreenRelay", "eglCreateWindowSurface 失败");
            return false;
        }
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            android.util.Log.w("GlScreenRelay", "eglMakeCurrent 失败");
            return false;
        }

        program = buildProgram();
        if (program == 0) {
            return false;
        }
        aPos = GLES20.glGetAttribLocation(program, "aPos");
        aTex = GLES20.glGetAttribLocation(program, "aTex");
        uMatrix = GLES20.glGetUniformLocation(program, "uMatrix");
        GLES20.glViewport(0, 0, width, height);
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glDisable(GLES20.GL_BLEND);

        int[] ids = new int[1];
        GLES20.glGenTextures(1, ids, 0);
        textureId = ids[0];
        if (textureId == 0) {
            return false;
        }
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        texture = new SurfaceTexture(textureId);
        // 纹理按物理屏尺寸：VirtualDisplay 用同一尺寸，AUTO_MIRROR 才能 1:1 镜像整块屏。
        // GL 采样整张纹理、viewport 用编码尺寸，缩放由 GL 一次完成（比例已等比约束）。
        texture.setDefaultBufferSize(captureWidth, captureHeight);
        texture.setOnFrameAvailableListener(this::onFrameAvailable, handler);
        inputSurface = new Surface(texture);
        return true;
    }

    private static int buildProgram() {
        int vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER);
        int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER);
        if (vs == 0 || fs == 0) {
            return 0;
        }
        int program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vs);
        GLES20.glAttachShader(program, fs);
        GLES20.glLinkProgram(program);
        int[] status = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0);
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        if (status[0] != GLES20.GL_TRUE) {
            android.util.Log.w("GlScreenRelay", "shader link 失败: "
                    + GLES20.glGetProgramInfoLog(program));
            GLES20.glDeleteProgram(program);
            return 0;
        }
        return program;
    }

    private static int compileShader(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] status = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0);
        if (status[0] != GLES20.GL_TRUE) {
            android.util.Log.w("GlScreenRelay", "shader 编译失败: "
                    + GLES20.glGetShaderInfoLog(shader));
            GLES20.glDeleteShader(shader);
            return 0;
        }
        return shader;
    }

    /**
     * 新帧到达：立刻 updateTexImage 把帧吃进来（不消费的话 120fps 生产会把 BufferQueue
     * 顶满、反过来卡住虚拟屏合成），然后按目标帧率决定是马上画还是排到下一拍。
     */
    private void onFrameAvailable(SurfaceTexture st) {
        if (!running) {
            return;
        }
        try {
            st.updateTexImage();
            // 矩阵跟随这一帧，避免 draw 时取到下一帧的变换
            st.getTransformMatrix(texMatrix);
        } catch (Throwable e) {
            return;
        }
        long now = System.nanoTime();
        if (now - nextDrawNs >= 0) {
            draw(now);
        } else {
            scheduleDraw(now);
        }
    }

    private volatile boolean drawScheduled;

    private void scheduleDraw(long now) {
        if (drawScheduled) {
            return;
        }
        drawScheduled = true;
        handler.postDelayed(drawTask, Math.max(1L, (nextDrawNs - now) / 1_000_000L));
    }

    private final Runnable drawTask = new Runnable() {
        @Override
        public void run() {
            long now = System.nanoTime();
            long wait = nextDrawNs - now;
            if (wait > 2_000_000L) {
                // postDelayed 精度不足，还差 2ms 以上就重排，别提前出帧
                handler.postDelayed(this, wait / 1_000_000L);
                return;
            }
            drawScheduled = false;
            draw(System.nanoTime());
        }
    };

    private void draw(long now) {
        if (eglSurface == EGL14.EGL_NO_SURFACE || program == 0) {
            return;
        }
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
        GLES20.glUniformMatrix4fv(uMatrix, 1, false, texMatrix, 0);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, QUAD);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glVertexAttribPointer(aTex, 4, GLES20.GL_FLOAT, false, 0, TEX_COORD);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPos);
        GLES20.glDisableVertexAttribArray(aTex);
        // swap 在编码器缓冲满时会阻塞：这正是我们要的背压，多出来的帧直接丢在纹理层
        EGL14.eglSwapBuffers(eglDisplay, eglSurface);
        nextDrawNs = now + framePeriodNs;
    }

    private void releaseEgl() {
        if (texture != null) {
            try {
                texture.setOnFrameAvailableListener(null);
            } catch (Throwable ignored) {
            }
            texture.release();
            texture = null;
        }
        if (inputSurface != null) {
            inputSurface.release();
            inputSurface = null;
        }
        if (program != 0) {
            GLES20.glDeleteProgram(program);
            program = 0;
        }
        if (textureId != 0) {
            GLES20.glDeleteTextures(1, new int[]{textureId}, 0);
            textureId = 0;
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT);
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglSurface);
                eglSurface = EGL14.EGL_NO_SURFACE;
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext);
                eglContext = EGL14.EGL_NO_CONTEXT;
            }
            EGL14.eglTerminate(eglDisplay);
            eglDisplay = EGL14.EGL_NO_DISPLAY;
        }
    }

    private static FloatBuffer floatBuffer(float... values) {
        FloatBuffer buffer = ByteBuffer.allocateDirect(values.length * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer();
        buffer.put(values).position(0);
        return buffer;
    }
}
