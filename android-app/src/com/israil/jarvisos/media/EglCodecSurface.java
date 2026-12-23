package com.israil.jarvisos.media;

import android.graphics.Bitmap;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Hardware OpenGL ES 2.0 EGL input surface for MediaCodec COLOR_FormatSurface.
 * Uploads rendered 3D scene frames via GPU texture + subtle optical glow shader,
 * eliminating slow CPU ARGB->YUV conversion loops and fixing A/V timestamps via eglPresentationTimeANDROID.
 */
public class EglCodecSurface {

    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    private static final String VERT_SHADER =
        "attribute vec2 aPos;\n" +
        "attribute vec2 aTex;\n" +
        "varying vec2 vTex;\n" +
        "void main() {\n" +
        "  gl_Position = vec4(aPos, 0.0, 1.0);\n" +
        "  vTex = aTex;\n" +
        "}\n";

    private static final String FRAG_SHADER =
        "precision mediump float;\n" +
        "varying vec2 vTex;\n" +
        "uniform sampler2D uTex;\n" +
        "uniform float uGlow;\n" +
        "void main() {\n" +
        "  vec4 col = texture2D(uTex, vTex);\n" +
        "  vec2 dv = vTex - vec2(0.5, 0.5);\n" +
        "  float dist = dot(dv, dv);\n" +
        "  float vig = clamp(1.0 - dist * 0.42, 0.65, 1.0);\n" +
        "  vec3 lit = col.rgb * (vig + uGlow * 0.08 * (1.0 - dist));\n" +
        "  gl_FragColor = vec4(clamp(lit, 0.0, 1.0), 1.0);\n" +
        "}\n";

    private final Surface inputSurface;
    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;

    private int programId = 0;
    private int textureId = 0;
    private int aPosLoc = -1;
    private int aTexLoc = -1;
    private int uTexLoc = -1;
    private int uGlowLoc = -1;
    private boolean textureAllocated = false;
    private int texW = 0;
    private int texH = 0;

    private final FloatBuffer quadBuf;

    public EglCodecSurface(Surface inputSurface) {
        this.inputSurface = inputSurface;
        // Interleaved X, Y, U, V for triangle strip (Android Bitmap top-down -> UVs inverted vertically)
        float[] quad = {
            -1f, -1f,  0f, 1f,
             1f, -1f,  1f, 1f,
            -1f,  1f,  0f, 0f,
             1f,  1f,  1f, 0f
        };
        quadBuf = ByteBuffer.allocateDirect(quad.length * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer();
        quadBuf.put(quad).position(0);
        initEglAndGl();
    }

    private void initEglAndGl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            throw new RuntimeException("Unable to get EGL14 display");
        }
        int[] version = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw new RuntimeException("Unable to initialize EGL14");
        }

        int[] attribList = {
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        if (!EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, configs.length, numConfigs, 0) || numConfigs[0] <= 0) {
            throw new RuntimeException("Unable to choose RGB888 EGLConfig");
        }

        int[] ctxAttribs = { EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE };
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
        if (eglContext == null || eglContext == EGL14.EGL_NO_CONTEXT) {
            throw new RuntimeException("eglCreateContext failed");
        }

        int[] surfAttribs = { EGL14.EGL_NONE };
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], inputSurface, surfAttribs, 0);
        if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) {
            throw new RuntimeException("eglCreateWindowSurface failed");
        }

        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw new RuntimeException("eglMakeCurrent failed");
        }

        programId = createProgram(VERT_SHADER, FRAG_SHADER);
        aPosLoc = GLES20.glGetAttribLocation(programId, "aPos");
        aTexLoc = GLES20.glGetAttribLocation(programId, "aTex");
        uTexLoc = GLES20.glGetUniformLocation(programId, "uTex");
        uGlowLoc = GLES20.glGetUniformLocation(programId, "uGlow");

        int[] texs = new int[1];
        GLES20.glGenTextures(1, texs, 0);
        textureId = texs[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    }

    public void uploadBitmapAndSwap(Bitmap frame, long ptsNs, float audioEnergy) {
        int w = frame.getWidth();
        int h = frame.getHeight();
        GLES20.glViewport(0, 0, w, h);
        GLES20.glUseProgram(programId);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId);
        if (!textureAllocated || texW != w || texH != h) {
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, frame, 0);
            textureAllocated = true;
            texW = w;
            texH = h;
        } else {
            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, frame);
        }

        GLES20.glUniform1i(uTexLoc, 0);
        GLES20.glUniform1f(uGlowLoc, Math.max(0f, Math.min(1f, audioEnergy)));

        quadBuf.position(0);
        GLES20.glEnableVertexAttribArray(aPosLoc);
        GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuf);

        quadBuf.position(2);
        GLES20.glEnableVertexAttribArray(aTexLoc);
        GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuf);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs);
        EGL14.eglSwapBuffers(eglDisplay, eglSurface);
    }

    public void release() {
        try {
            if (textureId != 0) {
                GLES20.glDeleteTextures(1, new int[]{textureId}, 0);
                textureId = 0;
            }
            if (programId != 0) {
                GLES20.glDeleteProgram(programId);
                programId = 0;
            }
        } catch (Throwable ignored) {}
        try {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface);
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext);
                EGL14.eglReleaseThread();
                EGL14.eglTerminate(eglDisplay);
            }
        } catch (Throwable ignored) {}
        eglDisplay = EGL14.EGL_NO_DISPLAY;
        eglContext = EGL14.EGL_NO_CONTEXT;
        eglSurface = EGL14.EGL_NO_SURFACE;
        try { if (inputSurface != null) inputSurface.release(); } catch (Throwable ignored) {}
    }

    private static int loadShader(int type, String src) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, src);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            String err = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new RuntimeException("Shader compile failed: " + err);
        }
        return shader;
    }

    private static int createProgram(String vSrc, String fSrc) {
        int vs = loadShader(GLES20.GL_VERTEX_SHADER, vSrc);
        int fs = loadShader(GLES20.GL_FRAGMENT_SHADER, fSrc);
        int prog = GLES20.glCreateProgram();
        GLES20.glAttachShader(prog, vs);
        GLES20.glAttachShader(prog, fs);
        GLES20.glLinkProgram(prog);
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        return prog;
    }
}
