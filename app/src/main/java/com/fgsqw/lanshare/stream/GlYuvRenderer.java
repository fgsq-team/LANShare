package com.fgsqw.lanshare.stream;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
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
 * 把解码器输出的 YUV420 ByteBuffer 用 GL 画到界面的 Surface 上。
 *
 * <p>为什么不用 {@code MediaCodec.configure(format, surface, ...)}：在部分 MIUI/高通
 * 120Hz 设备上，厂商的 render 排期会扣住解码器输出缓冲，按 1~2 秒的节奏才吐一帧
 * （{@code DQoutput: 0~1 success out of 60 tries}、{@code Render time interval reaches
 * 1000ms before pts}）。KEY_LOW_LATENCY / vendor 私有开关 / setPreferMinimalPostProcessing /
 * setFrameRate / preferredDisplayModeId 全部无效后，唯一可靠的做法是让解码器
 * <b>不接管任何 Surface</b>（configure 传 null），输出普通 ByteBuffer，由我们自己画。</p>
 *
 * <p>ByteBuffer 模式下 {@code dequeueOutputBuffer} 立即返回、{@code releaseOutputBuffer}
 * 立即归还，厂商排期路径完全不参与。NV12/NV21 半平面 YUV 上传成两张纹理，
 * fragment shader 做 BT.601 limited-range 的 YUV→RGB。</p>
 *
 * @author fgsq
 * @version 1.0
 */
public final class GlYuvRenderer {

    private static final String VERTEX =
            "attribute vec4 aPos;\n"
                    + "attribute vec2 aTex;\n"
                    + "varying vec2 vTex;\n"
                    + "void main() { gl_Position = aPos; vTex = aTex; }\n";

    /** NV12：Y 一张 LUMINANCE，UV 交错一张 LUMINANCE_ALPHA(r=U, a=V) */
    private static final String FRAGMENT =
            "precision mediump float;\n"
                    + "varying vec2 vTex;\n"
                    + "uniform sampler2D sY;\n"
                    + "uniform sampler2D sUv;\n"
                    + "uniform vec2 uScale;\n"
                    + "void main() {\n"
                    + "    vec2 t = vTex * uScale;\n"
                    + "    float y = texture2D(sY, t).r;\n"
                    + "    vec4 uv = texture2D(sUv, t);\n"
                    + "    float u = uv.r - 0.5;\n"
                    + "    float v = uv.a - 0.5;\n"
                    + "    y = 1.164383 * (y - 0.0625);\n"
                    + "    float r = y + 1.596027 * v;\n"
                    + "    float g = y - 0.391762 * u - 0.812968 * v;\n"
                    + "    float b = y + 2.017230 * u;\n"
                    + "    gl_FragColor = vec4(r, g, b, 1.0);\n"
                    + "}\n";

    private static final FloatBuffer QUAD = fb(
            -1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f);
    /** 纹理第一行是图像顶部，GL 纹理 v=0 在下，所以 v 要翻过来 */
    private static final FloatBuffer TEX = fb(
            0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f);

    private final Surface target;
    private final Object frameLock = new Object();

    private HandlerThread thread;
    private Handler handler;
    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private int program;
    private int texY;
    private int texUv;
    private int aPos;
    private int aTex;
    private int uScale;

    private int width;
    private int height;
    private int stride;
    private int sliceHeight;
    private int frameBytes;
    /**
     * EGLSurface（界面 SurfaceTexture）的尺寸，也就是 glViewport 的目标。
     * 必须等于 TextureView 的显示尺寸：解码出的整帧在这里被一次等比缩放到view 大小，
     * 之后 TextureView 只是 1:1 贴出来。若误设成码流尺寸，帧会按原始像素画出 view
     * 之外，右侧/下侧被屏幕裁掉——看起来就是"画面被切了一块"，且怎么调布局都无效。
     */
    private volatile int viewportW;
    private volatile int viewportH;

    /** 只保留最新一帧，慢一拍的帧直接覆盖，避免 GL 线程堆积 */
    private byte[] pending;
    private int pendingSize;
    private volatile boolean hasFrame;
    private volatile boolean running;

    public GlYuvRenderer(Surface target) {
        this.target = target;
    }

    /**
     * 用解码器 {@code getOutputFormat()} 给的真实尺寸/对齐启动 GL。
     *
     * @param w        画面宽
     * @param h        画面高
     * @param stride   Y 平面行跨度（通常为 16/32 对齐，>= w）
     * @param sliceH   Y 平面行高（通常 >= h）
     */
    public boolean start(int w, int h, int stride, int sliceH) {
        return start(w, h, stride, sliceH, w, h);
    }

    public boolean start(int w, int h, int stride, int sliceH, int targetW, int targetH) {
        if (running) {
            return true;
        }
        this.width = w;
        this.height = h;
        this.viewportW = targetW > 0 ? targetW : w;
        this.viewportH = targetH > 0 ? targetH : h;
        this.stride = Math.max(w, stride);
        this.sliceHeight = Math.max(h, sliceH);
        if ((this.stride & 1) != 0) {
            this.stride++;
        }
        if ((this.sliceHeight & 1) != 0) {
            this.sliceHeight++;
        }
        this.frameBytes = this.stride * this.sliceHeight * 3 / 2;
        this.pending = new byte[frameBytes];
        this.spare = new byte[frameBytes];

        thread = new HandlerThread("cast-gl-yuv");
        thread.start();
        handler = new Handler(thread.getLooper());
        final boolean[] ok = new boolean[1];
        final CountDownLatch latch = new CountDownLatch(1);
        handler.post(() -> {
            try {
                ok[0] = initGl();
            } catch (Throwable e) {
                android.util.Log.w("GlYuvRenderer", "EGL init failed: " + e);
                ok[0] = false;
            }
            running = ok[0];
            latch.countDown();
        });
        try {
            latch.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        android.util.Log.d("GlYuvRenderer", "start " + w + "x" + h
                + " -> viewport=" + viewportW + "x" + viewportH
                + " stride=" + this.stride + " slice=" + this.sliceHeight
                + " bytes=" + frameBytes + " ok=" + ok[0]);
        return ok[0];
    }

    /** 界面尺寸变化（旋转、stage 重排）时同步 GL viewport 和 SurfaceTexture buffer 尺寸 */
    public void setViewportSize(int w, int h) {
        if (w <= 0 || h <= 0 || (w == viewportW && h == viewportH)) {
            return;
        }
        viewportW = w;
        viewportH = h;
        Handler hdl = handler;
        if (hdl != null) {
            hdl.post(() -> GLES20.glViewport(0, 0, viewportW, viewportH));
        }
    }

    private byte[] spare;

    /** 解码线程调用：复制一帧后交给 GL 线程，output buffer 可以立刻还给 MediaCodec */
    public void onFrame(ByteBuffer buf, int offset, int size) {
        if (!running || size <= 0 || size > frameBytes) {
            return;
        }
        synchronized (frameLock) {
            ByteBuffer src = buf.duplicate();
            src.position(offset);
            src.limit(offset + Math.min(size, frameBytes));
            byte[] dst = pending == null ? spare : pending;
            int n = Math.min(src.remaining(), dst.length);
            src.get(dst, 0, n);
            pending = dst;
            pendingSize = n;
            hasFrame = true;
        }
        handler.post(this::draw);
    }

    private void draw() {
        if (!running || !hasFrame) {
            return;
        }
        byte[] data;
        int size;
        synchronized (frameLock) {
            if (!hasFrame) {
                return;
            }
            data = pending;
            size = pendingSize;
            hasFrame = false;
        }
        try {
            ByteBuffer all = ByteBuffer.wrap(data, 0, size);
            int ySize = stride * sliceHeight;
            int uvSize = ySize / 2;
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texY);
            if (size >= ySize) {
                GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0,
                        stride, sliceHeight, GLES20.GL_LUMINANCE,
                        GLES20.GL_UNSIGNED_BYTE, all);
            }
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texUv);
            if (size >= ySize + uvSize) {
                ByteBuffer uv = all.duplicate();
                uv.position(ySize);
                GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0,
                        stride / 2, sliceHeight / 2, GLES20.GL_LUMINANCE_ALPHA,
                        GLES20.GL_UNSIGNED_BYTE, uv);
            }
            GLES20.glViewport(0, 0, viewportW, viewportH);
            GLES20.glUseProgram(program);
            GLES20.glUniform2f(uScale, width / (float) stride, height / (float) sliceHeight);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "sY"), 0);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "sUv"), 1);
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0,
                    (FloatBuffer) QUAD.duplicate());
            GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0,
                    (FloatBuffer) TEX.duplicate());
            GLES20.glEnableVertexAttribArray(aPos);
            GLES20.glEnableVertexAttribArray(aTex);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            EGL14.eglSwapBuffers(eglDisplay, eglSurface);
        } catch (Throwable e) {
            android.util.Log.w("GlYuvRenderer", "draw failed: " + e);
        }
    }

    private boolean initGl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            return false;
        }
        int[] ver = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) {
            return false;
        }
        int[] attribs = {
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
            return false;
        }
        int[] ctxAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0],
                EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
        int[] surfAttribs = {EGL14.EGL_NONE};
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], target, surfAttribs, 0);
        if (eglContext == EGL14.EGL_NO_CONTEXT || eglSurface == EGL14.EGL_NO_SURFACE
                || !EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            return false;
        }
        program = createProgram(VERTEX, FRAGMENT);
        if (program == 0) {
            return false;
        }
        aPos = GLES20.glGetAttribLocation(program, "aPos");
        aTex = GLES20.glGetAttribLocation(program, "aTex");
        uScale = GLES20.glGetUniformLocation(program, "uScale");
        int[] tex = new int[2];
        GLES20.glGenTextures(2, tex, 0);
        texY = tex[0];
        texUv = tex[1];
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texY);
        setTexParams();
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE,
                stride, sliceHeight, 0, GLES20.GL_LUMINANCE,
                GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texUv);
        setTexParams();
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE_ALPHA,
                stride / 2, sliceHeight / 2, 0, GLES20.GL_LUMINANCE_ALPHA,
                GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glViewport(0, 0, viewportW, viewportH);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        return GLES20.glGetError() == GLES20.GL_NO_ERROR;
    }

    private static void setTexParams() {
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER,
                GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER,
                GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S,
                GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T,
                GLES20.GL_CLAMP_TO_EDGE);
    }

    private static int compile(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            android.util.Log.w("GlYuvRenderer", "shader: " + GLES20.glGetShaderInfoLog(s));
            GLES20.glDeleteShader(s);
            return 0;
        }
        return s;
    }

    private static int createProgram(String vs, String fs) {
        int v = compile(GLES20.GL_VERTEX_SHADER, vs);
        int f = compile(GLES20.GL_FRAGMENT_SHADER, fs);
        if (v == 0 || f == 0) {
            return 0;
        }
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, v);
        GLES20.glAttachShader(p, f);
        GLES20.glLinkProgram(p);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) {
            android.util.Log.w("GlYuvRenderer", "link: " + GLES20.glGetProgramInfoLog(p));
            GLES20.glDeleteProgram(p);
            return 0;
        }
        return p;
    }

    public void stop() {
        running = false;
        if (handler != null) {
            handler.post(() -> {
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    if (texY != 0 || texUv != 0) {
                        GLES20.glDeleteTextures(2, new int[]{texY, texUv}, 0);
                    }
                    if (program != 0) {
                        GLES20.glDeleteProgram(program);
                    }
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                    if (eglSurface != EGL14.EGL_NO_SURFACE) {
                        EGL14.eglDestroySurface(eglDisplay, eglSurface);
                    }
                    if (eglContext != EGL14.EGL_NO_CONTEXT) {
                        EGL14.eglDestroyContext(eglDisplay, eglContext);
                    }
                    EGL14.eglTerminate(eglDisplay);
                }
            });
        }
        if (thread != null) {
            thread.quitSafely();
            thread = null;
        }
        handler = null;
        pending = null;
        spare = null;
    }

    private static FloatBuffer fb(float... v) {
        ByteBuffer bb = ByteBuffer.allocateDirect(v.length * 4).order(ByteOrder.nativeOrder());
        FloatBuffer f = bb.asFloatBuffer();
        f.put(v);
        f.position(0);
        return f;
    }
}
