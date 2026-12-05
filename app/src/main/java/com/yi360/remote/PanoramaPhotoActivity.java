package com.yi360.remote;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.opengl.GLUtils;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.widget.FrameLayout;
import androidx.core.view.ViewCompat;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/** Perspective-projected touch panorama from an equirectangular 360 JPEG. */
public class PanoramaPhotoActivity extends PanoramaReaderActivity {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private PanoView viewer;
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (!buildReader(state)) return;
        viewer = new PanoView();
        canvas.addView(viewer, 0, new FrameLayout.LayoutParams(-1, -1));
        action("Reset view", 0, viewer::reset);
        loadMedia();
    }
    @Override protected void loadMedia() {
        loading("Loading photo…");
        worker.execute(() -> {
            try {
                Bitmap bitmap = fetchBitmap(cameraUrl);
                if (bitmap == null) throw new java.io.IOException("Unsupported image format");
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) { bitmap.recycle(); return; }
                    viewer.setImage(bitmap); ready();
                });
            } catch (Exception ex) {
                runOnUiThread(() -> {
                    if (!isDestroyed() && !isFinishing()) error("Could not load this photo. " + ex.getMessage());
                });
            }
        });
    }
    @Override protected void onResume() { super.onResume(); if (viewer != null) viewer.onResume(); }
    @Override protected void onPause() { if (viewer != null) viewer.onPause(); super.onPause(); }
    private Bitmap fetchBitmap(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection)new URL(url).openConnection();
        conn.setConnectTimeout(7000); conn.setReadTimeout(15000);
        try (InputStream in = conn.getInputStream()) {
            BitmapFactory.Options opts = new BitmapFactory.Options(); opts.inSampleSize = 2;
            return BitmapFactory.decodeStream(in, null, opts);
        } finally { conn.disconnect(); }
    }
    private final class PanoView extends GLSurfaceView {
        private final SphereRenderer renderer = new SphereRenderer();
        private final ScaleGestureDetector scale;
        private float lastX, lastY;
        PanoView() {
            super(PanoramaPhotoActivity.this);
            setContentDescription("360 photo. Drag to look around or pinch to zoom.");
            setFocusable(true);
            accessible("Look left", () -> pan(-30, 0));
            accessible("Look right", () -> pan(30, 0));
            accessible("Look up", () -> pan(0, 20));
            accessible("Look down", () -> pan(0, -20));
            accessible("Zoom in", () -> zoom(1.25f));
            accessible("Zoom out", () -> zoom(.8f));
            setEGLContextClientVersion(2); setRenderer(renderer); setRenderMode(RENDERMODE_WHEN_DIRTY);
            scale = new ScaleGestureDetector(PanoramaPhotoActivity.this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScale(ScaleGestureDetector detector) {
                    zoom(detector.getScaleFactor()); return true;
                }
            });
        }
        private void accessible(String label, Runnable action) {
            ViewCompat.addAccessibilityAction(this, label, (view, args) -> { action.run(); return true; });
        }
        private void pan(float horizontal, float vertical) {
            renderer.yaw += horizontal;
            renderer.pitch = Math.max(-88, Math.min(88, renderer.pitch + vertical));
            requestRender();
        }
        private void zoom(float factor) {
            renderer.fov = Math.max(32f, Math.min(95f, renderer.fov / factor));
            requestRender();
        }
        @Override public boolean onKeyDown(int code, KeyEvent event) {
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_LEFT: pan(-15, 0); return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT: pan(15, 0); return true;
                case KeyEvent.KEYCODE_DPAD_UP: pan(0, 15); return true;
                case KeyEvent.KEYCODE_DPAD_DOWN: pan(0, -15); return true;
                case KeyEvent.KEYCODE_PLUS: zoom(1.25f); return true;
                case KeyEvent.KEYCODE_MINUS: zoom(.8f); return true;
                default: return super.onKeyDown(code, event);
            }
        }
        void setImage(Bitmap bitmap) { renderer.bitmap = bitmap; queueEvent(() -> renderer.upload()); requestRender(); }
        void reset() { renderer.yaw = 0; renderer.pitch = 0; renderer.fov = 72; requestRender(); }
        @Override public boolean onTouchEvent(MotionEvent event) {
            scale.onTouchEvent(event);
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                lastX = event.getX(); lastY = event.getY(); return true;
            }
            if (event.getActionMasked() == MotionEvent.ACTION_MOVE && event.getPointerCount() == 1 && !scale.isInProgress()) {
                float dx = event.getX() - lastX, dy = event.getY() - lastY;
                pan(-dx * .28f, dy * .28f);
            }
            if (event.getPointerCount() == 1) { lastX = event.getX(); lastY = event.getY(); }
            return true;
        }
    }
    private static class SphereRenderer implements GLSurfaceView.Renderer {
        private static final String VERT = "attribute vec2 aPosition; varying vec2 vUV; void main(){vUV=aPosition; gl_Position=vec4(aPosition,0.,1.);}";
        private static final String FRAG =
          "precision mediump float; uniform sampler2D uTex; uniform vec2 uSize; uniform float uYaw; uniform float uPitch; uniform float uFov;" +
          "void main(){vec2 pos=(gl_FragCoord.xy/uSize)*2.-1.; float a=uSize.x/uSize.y; float f=tan(radians(uFov)*.5);" +
          "vec3 d=normalize(vec3(pos.x*a*f,pos.y*f,1.)); float p=radians(uPitch), y=radians(uYaw);" +
          "d=vec3(d.x, d.y*cos(p)-d.z*sin(p), d.y*sin(p)+d.z*cos(p));" +
          "d=vec3(d.x*cos(y)+d.z*sin(y),d.y,-d.x*sin(y)+d.z*cos(y));" +
          "vec2 uv=vec2(fract(.5+atan(d.x,d.z)/6.2831853),.5-asin(clamp(d.y,-1.,1.))/3.14159265);" +
          "gl_FragColor=texture2D(uTex,uv);}";
        volatile Bitmap bitmap;
        volatile float yaw = 0, pitch = 0, fov = 72;
        private int program, tex, size, ayaw, apitch, afov, position;
        private int width = 1, height = 1;
        private FloatBuffer quad;
        @Override public void onSurfaceCreated(GL10 unused, EGLConfig config) {
            int v = compile(GLES20.GL_VERTEX_SHADER, VERT);
            int f = compile(GLES20.GL_FRAGMENT_SHADER, FRAG);
            program = GLES20.glCreateProgram(); GLES20.glAttachShader(program,v); GLES20.glAttachShader(program,f); GLES20.glLinkProgram(program);
            position = GLES20.glGetAttribLocation(program,"aPosition");
            size = GLES20.glGetUniformLocation(program,"uSize"); ayaw = GLES20.glGetUniformLocation(program,"uYaw");
            apitch = GLES20.glGetUniformLocation(program,"uPitch"); afov = GLES20.glGetUniformLocation(program,"uFov");
            float[] vertices = {-1,-1, 1,-1, -1,1, 1,1};
            ByteBuffer bytes = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder());
            quad = bytes.asFloatBuffer(); quad.put(vertices).position(0);
            tex = 0; upload(); GLES20.glClearColor(0,0,0,1);
        }
        private int compile(int type,String source) {
            int shader = GLES20.glCreateShader(type);
            GLES20.glShaderSource(shader,source); GLES20.glCompileShader(shader); return shader;
        }
        void upload() {
            if (bitmap == null || program == 0) return;
            if (tex == 0) { int[] id = new int[1]; GLES20.glGenTextures(1,id,0); tex = id[0]; }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,tex);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_MIN_FILTER,GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_MAG_FILTER,GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_WRAP_S,GLES20.GL_REPEAT);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D,GLES20.GL_TEXTURE_WRAP_T,GLES20.GL_CLAMP_TO_EDGE);
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D,0,bitmap,0);
        }
        @Override public void onSurfaceChanged(GL10 unused,int w,int h) {
            width=w; height=h; GLES20.glViewport(0,0,w,h);
        }
        @Override public void onDrawFrame(GL10 unused) {
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            if (tex == 0) return;
            GLES20.glUseProgram(program); GLES20.glUniform2f(size,width,height);
            GLES20.glUniform1f(ayaw,yaw); GLES20.glUniform1f(apitch,pitch); GLES20.glUniform1f(afov,fov);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,tex);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program,"uTex"),0);
            GLES20.glEnableVertexAttribArray(position);
            GLES20.glVertexAttribPointer(position,2,GLES20.GL_FLOAT,false,0,quad);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP,0,4);
            GLES20.glDisableVertexAttribArray(position);
        }
    }
    @Override protected void onDestroy() { worker.shutdownNow(); super.onDestroy(); }
}
