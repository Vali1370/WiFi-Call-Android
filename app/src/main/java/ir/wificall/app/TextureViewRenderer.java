/*
 * Based on the WebRTC project's TextureView renderer implementation
 * from Piasy/VideoCRE (MIT repository; original WebRTC code is BSD-style).
 * Adapted to the modern VideoSink/VideoFrame API used by this project.
 */
package ir.wificall.app;

import android.content.Context;
import android.graphics.Point;
import android.graphics.SurfaceTexture;
import android.util.AttributeSet;
import android.util.Log;
import android.view.TextureView;

import org.webrtc.EglBase;
import org.webrtc.EglRenderer;
import org.webrtc.GlRectDrawer;
import org.webrtc.RendererCommon;
import org.webrtc.VideoFrame;
import org.webrtc.VideoSink;

import java.util.concurrent.CountDownLatch;

/**
 * WebRTC renderer backed by TextureView rather than SurfaceView.
 * Frames are composed in Android's normal View hierarchy, avoiding
 * the independent SurfaceView overlay plane on affected devices.
 */
public final class TextureViewRenderer extends TextureView
        implements VideoSink, TextureView.SurfaceTextureListener {
    private static final String TAG = "WiFiCallTextureRenderer";

    private final EglRenderer eglRenderer;
    private volatile RendererCommon.RendererEvents rendererEvents;
    private volatile boolean initialized;
    private volatile int frameWidth;
    private volatile int frameHeight;
    private final RendererCommon.VideoLayoutMeasure videoLayoutMeasure = new RendererCommon.VideoLayoutMeasure();
    private int frameRotation;
    private boolean firstFrameReported;

    public TextureViewRenderer(Context context) {
        super(context);
        eglRenderer = new EglRenderer(resourceName());
        setSurfaceTextureListener(this);
    }

    public TextureViewRenderer(Context context, AttributeSet attrs) {
        super(context, attrs);
        eglRenderer = new EglRenderer(resourceName());
        setSurfaceTextureListener(this);
    }

    private String resourceName() {
        try {
            return getResources().getResourceEntryName(getId()) + ": ";
        } catch (Exception ignored) {
            return TAG + ": ";
        }
    }

    public void init(EglBase.Context sharedContext,
                     RendererCommon.RendererEvents events) {
        if (initialized) return;
        rendererEvents = events;
        frameWidth = 0;
        frameHeight = 0;
        frameRotation = 0;
        firstFrameReported = false;
        eglRenderer.init(sharedContext, EglBase.CONFIG_PLAIN, new GlRectDrawer());
        initialized = true;
        SurfaceTexture surface = getSurfaceTexture();
        if (surface != null) {
            eglRenderer.createEglSurface(surface);
            post(this::updateLayoutAspectRatio);
        }
    }

    public void release() {
        if (!initialized) return;
        initialized = false;
        eglRenderer.release();
        rendererEvents = null;
    }

    public void addFrameListener(EglRenderer.FrameListener listener, float scale) {
        eglRenderer.addFrameListener(listener, scale);
    }

    public void removeFrameListener(EglRenderer.FrameListener listener) {
        eglRenderer.removeFrameListener(listener);
    }

    public void setMirror(boolean mirror) {
        eglRenderer.setMirror(mirror);
    }

    public void setScalingType(RendererCommon.ScalingType scalingType) {
        videoLayoutMeasure.setScalingType(scalingType);
        requestLayout();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        Point size = videoLayoutMeasure.measure(widthMeasureSpec, heightMeasureSpec, frameWidth, frameHeight);
        setMeasuredDimension(size.x, size.y);
    }

    /** TextureView is GPU-scaled in the draw pass; retained for API parity. */
    public void setEnableHardwareScaler(boolean enabled) {
        // Intentionally no-op.
    }

    public void clearImage() {
        eglRenderer.clearImage();
    }

    @Override
    public void onFrame(VideoFrame frame) {
        if (!initialized) return;
        if (!firstFrameReported) {
            firstFrameReported = true;
            RendererCommon.RendererEvents events = rendererEvents;
            if (events != null) events.onFirstFrameRendered();
        }
        int rotation = frame.getRotation();
        int width = (rotation % 180 == 0)
                ? frame.getBuffer().getWidth() : frame.getBuffer().getHeight();
        int height = (rotation % 180 == 0)
                ? frame.getBuffer().getHeight() : frame.getBuffer().getWidth();

        if (width != frameWidth || height != frameHeight || rotation != frameRotation) {
            frameWidth = width;
            frameHeight = height;
            frameRotation = rotation;
            RendererCommon.RendererEvents events = rendererEvents;
            if (events != null) {
                events.onFrameResolutionChanged(
                        frame.getBuffer().getWidth(),
                        frame.getBuffer().getHeight(),
                        rotation);
            }
            post(this::updateLayoutAspectRatio);
        }
        eglRenderer.onFrame(frame);
    }

    private void updateLayoutAspectRatio() {
        if (!initialized) return;
        int width = getWidth();
        int height = getHeight();
        eglRenderer.setLayoutAspectRatio(
                width > 0 && height > 0 ? (float) width / (float) height : 0f);
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        int width = right - left;
        int height = bottom - top;
        if (initialized && width > 0 && height > 0) {
            eglRenderer.setLayoutAspectRatio((float) width / (float) height);
        }
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
        if (initialized) {
            eglRenderer.createEglSurface(surface);
            updateLayoutAspectRatio();
        }
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
        updateLayoutAspectRatio();
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
        if (initialized) {
            CountDownLatch latch = new CountDownLatch(1);
            eglRenderer.releaseEglSurface(latch::countDown);
            boolean interrupted = false;
            while (true) {
                try {
                    latch.await();
                    break;
                } catch (InterruptedException error) {
                    interrupted = true;
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture surface) {
        // No-op.
    }
}
