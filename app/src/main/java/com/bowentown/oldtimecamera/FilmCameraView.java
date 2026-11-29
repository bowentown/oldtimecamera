package com.bowentown.oldtimecamera;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.opengl.GLSurfaceView;
import android.os.Looper;
import android.util.AttributeSet;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * A GLSurfaceView that owns the camera SurfaceTexture, film renderer, and
 * viewfinder touch gestures (tap-to-focus, pinch-to-zoom, swipe-film, and hold-to-compare).
 */
public final class FilmCameraView extends GLSurfaceView {

    public interface OnSurfaceReadyListener {
        void onReady(SurfaceTexture surfaceTexture);
    }

    public interface OnGestureListener {
        void onTapFocus(float viewX, float viewY, int viewWidth, int viewHeight);
        void onPinchZoom(float scaleFactor);
        default void onDoubleTapFlip() {}
        default void onSwipeFilm(int direction) {}
        default void onCompareOriginalChanged(boolean comparing) {}
        default void onVerticalEvDragStart(float viewX, float viewY) {}
        default void onVerticalEvDrag(float totalDyPx, int viewHeight) {}
        default void onVerticalEvDragEnd() {}
    }

    public interface OnRendererErrorListener {
        void onRendererError(String message);
    }

    private final GLFilmRenderer renderer;
    private final GestureDetector tapDetector;
    private final ScaleGestureDetector scaleDetector;

    private OnSurfaceReadyListener surfaceListener;
    private OnGestureListener gestureListener;
    private OnRendererErrorListener rendererErrorListener;
    private volatile SurfaceTexture readyTexture;
    private int ratioW = 3, ratioH = 4;
    private boolean pinching = false;
    private boolean comparingOriginal = false;
    private boolean draggingEv = false;
    private float evDragStartX = 0f;
    private float evDragStartY = 0f;
    private final float evTouchSlopPx;

    public FilmCameraView(Context context, AttributeSet attrs) {
        super(context, attrs);
        evTouchSlopPx = Math.max(24f, android.view.ViewConfiguration.get(context).getScaledTouchSlop() * 1.4f);
        setEGLContextClientVersion(2);
        setEGLConfigChooser(8, 8, 8, 8, 0, 0);
        setPreserveEGLContextOnPause(true);
        renderer = new GLFilmRenderer(this, FilmPresets.all()[0]);
        setRenderer(renderer);
        setRenderMode(GLSurfaceView.RENDERMODE_WHEN_DIRTY);

        tapDetector = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                if (!pinching && !comparingOriginal && gestureListener != null
                        && getWidth() > 0 && getHeight() > 0) {
                    gestureListener.onTapFocus(e.getX(), e.getY(), getWidth(), getHeight());
                }
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                if (!pinching && !comparingOriginal && gestureListener != null) {
                    gestureListener.onDoubleTapFlip();
                }
                return true;
            }

            @Override
            public void onLongPress(MotionEvent e) {
                if (!pinching && !comparingOriginal && !draggingEv) {
                    comparingOriginal = true;
                    renderer.setBypassFilm(true);
                    if (gestureListener != null) {
                        gestureListener.onCompareOriginalChanged(true);
                    }
                }
            }

            @Override
            public boolean onScroll(MotionEvent e1, MotionEvent e2, float distanceX, float distanceY) {
                if (pinching || comparingOriginal || e1 == null || e2 == null || gestureListener == null) {
                    return false;
                }
                if (e2.getPointerCount() > 1) return false;
                float dx = e2.getX() - e1.getX();
                float dy = e2.getY() - e1.getY();
                if (!draggingEv) {
                    if (Math.abs(dy) > evTouchSlopPx && Math.abs(dy) > Math.abs(dx) * 1.65f) {
                        draggingEv = true;
                        evDragStartX = e1.getX();
                        evDragStartY = e2.getY();
                        gestureListener.onVerticalEvDragStart(evDragStartX, evDragStartY);
                        return true;
                    }
                    return false;
                }
                gestureListener.onVerticalEvDrag(e2.getY() - evDragStartY, Math.max(1, getHeight()));
                return true;
            }

            @Override
            public boolean onFling(MotionEvent e1, MotionEvent e2, float velocityX, float velocityY) {
                if (pinching || comparingOriginal || draggingEv || gestureListener == null
                        || e1 == null || e2 == null || getWidth() <= 0) {
                    return false;
                }
                float dx = e2.getX() - e1.getX();
                float dy = e2.getY() - e1.getY();
                float minDist = Math.max(80f, getWidth() * 0.14f);
                if (Math.abs(dx) > minDist && Math.abs(dx) > Math.abs(dy) * 1.5f && Math.abs(velocityX) > 300f) {
                    gestureListener.onSwipeFilm(dx < 0 ? 1 : -1);
                    return true;
                }
                return false;
            }
        });

        scaleDetector = new ScaleGestureDetector(context,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScaleBegin(ScaleGestureDetector detector) {
                        pinching = true;
                        stopComparingOriginal();
                        stopEvDrag();
                        return true;
                    }

                    @Override
                    public boolean onScale(ScaleGestureDetector detector) {
                        if (gestureListener != null) {
                            gestureListener.onPinchZoom(detector.getScaleFactor());
                        }
                        return true;
                    }

                    @Override
                    public void onScaleEnd(ScaleGestureDetector detector) {
                        postDelayed(() -> pinching = false, 120);
                    }
                });
    }

    private void stopComparingOriginal() {
        if (comparingOriginal) {
            comparingOriginal = false;
            renderer.setBypassFilm(false);
            if (gestureListener != null) {
                gestureListener.onCompareOriginalChanged(false);
            }
        }
    }

    private void stopEvDrag() {
        if (draggingEv) {
            draggingEv = false;
            if (gestureListener != null) {
                gestureListener.onVerticalEvDragEnd();
            }
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (comparingOriginal) {
                stopComparingOriginal();
                scaleDetector.onTouchEvent(event);
                return true;
            }
            if (draggingEv) {
                stopEvDrag();
                scaleDetector.onTouchEvent(event);
                return true;
            }
        }
        boolean handled = scaleDetector.onTouchEvent(event);
        if (!scaleDetector.isInProgress()) {
            handled |= tapDetector.onTouchEvent(event);
        }
        return handled || super.onTouchEvent(event);
    }

    public void setOnSurfaceReadyListener(OnSurfaceReadyListener l) {
        surfaceListener = l;
        SurfaceTexture st = readyTexture;
        if (l != null && st != null) {
            post(() -> l.onReady(st));
        }
    }

    public void setOnGestureListener(OnGestureListener l) {
        gestureListener = l;
    }

    public void setOnRendererErrorListener(OnRendererErrorListener l) {
        rendererErrorListener = l;
    }

    void notifyRendererError(String message) {
        OnRendererErrorListener l = rendererErrorListener;
        if (l != null) l.onRendererError(message);
    }

    public void releaseResources() {
        stopComparingOriginal();
        renderer.setHostResumed(false);
        try {
            queueEvent(renderer::releaseGlObjects);
        } catch (RuntimeException ignored) {
        }
    }

    @Override
    public void onPause() {
        stopComparingOriginal();
        renderer.setHostResumed(false);
        super.onPause();
    }

    @Override
    public void onResume() {
        renderer.setHostResumed(true);
        super.onResume();
    }

    public void notifySurfaceReady(SurfaceTexture st) {
        readyTexture = st;
        OnSurfaceReadyListener l = surfaceListener;
        if (l != null) l.onReady(st);
    }

    public SurfaceTexture getSurfaceTexture() {
        return readyTexture;
    }

    public void setPreset(FilmPreset preset) {
        renderer.setPreset(preset);
    }

    public void setGrainBoost(boolean enabled) {
        renderer.setGrainBoost(enabled);
    }

    public void setLightLeakEnabled(boolean enabled) {
        renderer.setLightLeakEnabled(enabled);
    }

    public void setBlackMistEnabled(boolean enabled) {
        renderer.setBlackMistEnabled(enabled);
    }

    public void setStarburstEnabled(boolean enabled) {
        renderer.setStarburstEnabled(enabled);
    }

    public void setFisheyeEnabled(boolean enabled) {
        renderer.setFisheyeEnabled(enabled);
    }

    public void setSceneWbShift(float wbShift) {
        renderer.setSceneWbShift(wbShift);
    }

    public void setFlashActive(boolean active) {
        renderer.setFlashActive(active);
    }

    public void setLeakSeed(float seed) {
        renderer.setLeakSeed(seed);
    }

    public void setFrameScale(float scaleX, float scaleY) {
        renderer.setFrameScale(scaleX, scaleY);
    }

    public void setOnAxisSwapListener(GLFilmRenderer.OnAxisSwapListener listener) {
        renderer.setOnAxisSwapListener(listener);
    }

    public void setOnPreviewStatsListener(GLFilmRenderer.OnPreviewStatsListener listener) {
        renderer.setOnPreviewStatsListener(listener);
    }

    public void setTelemetryEnabled(boolean enabled) {
        renderer.setTelemetryEnabled(enabled);
    }

    public void setCameraTransform(
            boolean hasCameraTransform,
            int infoRotationDegrees,
            boolean infoMirroring,
            float cropLeftNorm,
            float cropTopNorm,
            float cropRightNorm,
            float cropBottomNorm,
            int displayRotationDegrees,
            int manualOffsetDegrees,
            boolean extraMirrorFlip) {
        renderer.setTransform(
                hasCameraTransform,
                infoRotationDegrees,
                infoMirroring,
                cropLeftNorm,
                cropTopNorm,
                cropRightNorm,
                cropBottomNorm,
                displayRotationDegrees,
                manualOffsetDegrees,
                extraMirrorFlip);
    }

    public float getSensorAspectRatio() {
        return ratioH > 0 ? (float) ratioW / (float) ratioH : 0.75f;
    }

    public void setAspectRatio(int width, int height) {
        if (width <= 0 || height <= 0) return;
        Runnable apply = () -> {
            if (ratioW != width || ratioH != height) {
                ratioW = width;
                ratioH = height;
                requestLayout();
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            apply.run();
        } else {
            post(apply);
        }
    }

    public Bitmap renderPhoto(Bitmap source, FilmPreset preset, boolean grainBoost,
                              boolean leakEnabled, boolean blackMistEnabled,
                              float leakSeed) throws Exception {
        return renderPhoto(source, preset, grainBoost, leakEnabled, blackMistEnabled,
                0f, false, leakSeed);
    }

    public Bitmap renderPhoto(Bitmap source, FilmPreset preset, boolean grainBoost,
                              boolean leakEnabled, boolean blackMistEnabled,
                              float wbShift, boolean usedFlash, float leakSeed) throws Exception {
        return renderPhoto(source, preset, grainBoost, leakEnabled, blackMistEnabled,
                false, false, wbShift, usedFlash, leakSeed);
    }

    public Bitmap renderPhoto(Bitmap source, FilmPreset preset, boolean grainBoost,
                              boolean leakEnabled, boolean blackMistEnabled,
                              boolean starburstEnabled, boolean fisheyeEnabled,
                              float wbShift, boolean usedFlash, float leakSeed) throws Exception {
        if (!isAttachedToWindow()) {
            throw new IllegalStateException("Viewfinder is not attached");
        }
        if (renderer.initError() != null) {
            throw new IllegalStateException("GL init failed: " + renderer.initError());
        }
        final Bitmap[] result = new Bitmap[1];
        final Throwable[] failure = new Throwable[1];
        final CountDownLatch latch = new CountDownLatch(1);
        renderer.postTask(() -> {
            try {
                result[0] = renderer.renderPhoto(source, preset, grainBoost, leakEnabled,
                        blackMistEnabled, starburstEnabled, fisheyeEnabled,
                        wbShift, usedFlash, leakSeed);
            } catch (Throwable t) {
                failure[0] = t;
            } finally {
                latch.countDown();
            }
        });
        if (!latch.await(12, TimeUnit.SECONDS)) {
            throw new TimeoutException("GL render thread did not respond");
        }
        if (failure[0] != null) {
            throw new RuntimeException(failure[0]);
        }
        if (result[0] == null) {
            throw new IllegalStateException("Renderer produced no bitmap");
        }
        return result[0];
    }

    public Bitmap capturePreviewSnapshot(int maxEdge) {
        if (!isAttachedToWindow() || renderer.initError() != null) {
            return null;
        }
        final Bitmap[] result = new Bitmap[1];
        final CountDownLatch latch = new CountDownLatch(1);
        renderer.postTask(() -> {
            try {
                result[0] = renderer.capturePreviewBitmap(maxEdge);
            } catch (Throwable ignored) {
                result[0] = null;
            } finally {
                latch.countDown();
            }
        });
        try {
            if (!latch.await(3, TimeUnit.SECONDS)) {
                return null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        return result[0];
    }

    public int getMaxRenderEdge() {
        return renderer.maxRenderEdge();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        int height = MeasureSpec.getSize(heightMeasureSpec);
        if (ratioW <= 0 || ratioH <= 0 || width <= 0 || height <= 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            return;
        }
        float ratio = (float) ratioW / (float) ratioH;
        if ((float) width / (float) height > ratio) {
            width = Math.max(1, Math.round(height * ratio));
        } else {
            height = Math.max(1, Math.round(width / ratio));
        }
        setMeasuredDimension(width, height);
    }
}
