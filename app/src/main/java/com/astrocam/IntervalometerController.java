package com.astrocam;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.Locale;

public class IntervalometerController {

    public enum State {
        IDLE,
        COUNTDOWN,
        EXPOSING,
        SAVING,
        INTERVAL_WAIT,
        STOPPING
    }

    public interface IntervalometerListener {
        void onStateChanged(State state);
        void onProgressUpdate(int currentFrame, int totalFrames, long elapsedMs, long estimatedRemainingMs, String statusMessage);
        void onSequenceFinished(int completedFrames, boolean cancelled);
        void onWarning(String warning);
    }

    private final CameraController cameraController;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private IntervalometerListener listener;

    private State currentState = State.IDLE;
    private int totalFrames = 10; // -1 for unlimited
    private int intervalSeconds = 2; // delay between shots
    private int countdownSeconds = 3; // initial start countdown

    private int framesCaptured = 0;
    private long sequenceStartTimeMs = 0;
    private long lastFrameStartMs = 0;
    private long averageFrameDurationMs = 0;

    private boolean isRunning = false;
    private boolean isStopping = false;

    private Runnable countdownRunnable;
    private Runnable intervalWaitRunnable;
    private Runnable retryCaptureRunnable;
    private long intervalEndElapsedMs = 0L;

    public IntervalometerController(CameraController cameraController) {
        this.cameraController = cameraController;
    }

    public void setListener(IntervalometerListener listener) {
        this.listener = listener;
    }

    public State getState() {
        return currentState;
    }

    public boolean isRunning() {
        return isRunning;
    }

    public void setTotalFrames(int frames) {
        this.totalFrames = frames;
    }

    public int getTotalFrames() {
        return totalFrames;
    }

    public void setIntervalSeconds(int seconds) {
        this.intervalSeconds = Math.max(1, seconds);
    }

    public int getIntervalSeconds() {
        return intervalSeconds;
    }

    public void setCountdownSeconds(int seconds) {
        this.countdownSeconds = Math.max(0, seconds);
    }

    public int getCountdownSeconds() {
        return countdownSeconds;
    }

    public String validateSettings() {
        long exposureNs = cameraController.getCurrentExposureNs();
        long exposureMs = (exposureNs > 0) ? (exposureNs / 1_000_000L) : 250L;

        if (intervalSeconds < 1) {
            return "Interval must be at least 1 second.";
        }
        if (intervalSeconds * 1000L < 1500L && cameraController.getCaptureFormat() != CameraController.CaptureFormat.JPEG) {
            return "Notice: RAW capture requires ~1.5-2s between exposures for DNG creation.";
        }
        return null;
    }

    public void startSequence() {
        if (isRunning) return;

        isRunning = true;
        isStopping = false;
        framesCaptured = 0;
        sequenceStartTimeMs = System.currentTimeMillis();

        if (countdownSeconds > 0) {
            startCountdown(countdownSeconds);
        } else {
            executeNextFrame();
        }
    }

    private void startCountdown(final int secondsLeft) {
        setState(State.COUNTDOWN);
        if (listener != null) {
            listener.onProgressUpdate(0, totalFrames, 0, 0,
                    "Starting in " + secondsLeft + "s… (Keep phone still)");
        }

        countdownRunnable = new Runnable() {
            @Override
            public void run() {
                if (!isRunning || isStopping) {
                    finishSequence(true);
                    return;
                }
                if (secondsLeft > 1) {
                    startCountdown(secondsLeft - 1);
                } else {
                    executeNextFrame();
                }
            }
        };
        handler.postDelayed(countdownRunnable, 1000);
    }

    private void executeNextFrame() {
        if (!isRunning || isStopping) {
            finishSequence(true);
            return;
        }

        if (totalFrames > 0 && framesCaptured >= totalFrames) {
            finishSequence(false);
            return;
        }

        // Never start next exposure while previous RAW/JPEG write or capture is still active
        if (cameraController.isCapturing()) {
            setState(State.SAVING);
            if (listener != null) {
                long elapsedMs = System.currentTimeMillis() - sequenceStartTimeMs;
                listener.onProgressUpdate(framesCaptured, totalFrames, elapsedMs,
                        calculateEstimatedRemainingTime(elapsedMs),
                        "Waiting for previous DNG save to finish…");
            }
            if (retryCaptureRunnable != null) {
                handler.removeCallbacks(retryCaptureRunnable);
            }
            retryCaptureRunnable = new Runnable() {
                @Override
                public void run() {
                    executeNextFrame();
                }
            };
            handler.postDelayed(retryCaptureRunnable, 500L);
            return;
        }

        if (!cameraController.isCameraReady()) {
            if (listener != null) {
                listener.onWarning("Camera unavailable. Intervalometer stopped safely.");
            }
            finishSequence(true);
            return;
        }

        setState(State.EXPOSING);
        lastFrameStartMs = System.currentTimeMillis();

        long elapsedMs = System.currentTimeMillis() - sequenceStartTimeMs;
        long estimatedRemainingMs = calculateEstimatedRemainingTime(elapsedMs);

        int currentTargetFrame = framesCaptured + 1;
        String frameStr = (totalFrames > 0) ? (currentTargetFrame + " / " + totalFrames) : (currentTargetFrame + " / ∞");

        long exposureNs = cameraController.getCurrentExposureNs();
        String expStr = (exposureNs > 0) ? String.format(Locale.US, " (%.1fs)", exposureNs / 1_000_000_000.0) : "";

        if (listener != null) {
            listener.onProgressUpdate(currentTargetFrame, totalFrames, elapsedMs, estimatedRemainingMs,
                    "Frame " + frameStr + expStr);
        }

        boolean started = cameraController.takePicture();
        if (!started && isRunning) {
            if (cameraController.isCapturing()) {
                executeNextFrame();
            } else {
                finishSequence(true);
            }
        }
    }

    /**
     * Called by MainActivity when CameraController finishes saving all images for the current frame.
     */
    public void onCameraCaptureFinished() {
        if (!isRunning) return;

        framesCaptured++;
        long frameDuration = System.currentTimeMillis() - lastFrameStartMs;
        if (averageFrameDurationMs == 0) {
            averageFrameDurationMs = frameDuration + (intervalSeconds * 1000L);
        } else {
            averageFrameDurationMs = (averageFrameDurationMs + frameDuration + (intervalSeconds * 1000L)) / 2;
        }

        if (isStopping) {
            finishSequence(true);
            return;
        }

        if (totalFrames > 0 && framesCaptured >= totalFrames) {
            finishSequence(false);
            return;
        }

        // Wait interval before next shot
        startIntervalWait(intervalSeconds);
    }

    private void startIntervalWait(final int secondsLeft) {
        setState(State.INTERVAL_WAIT);
        intervalEndElapsedMs = SystemClock.elapsedRealtime() + (secondsLeft * 1000L);

        updateIntervalWaitProgress(secondsLeft);

        if (intervalWaitRunnable != null) {
            handler.removeCallbacks(intervalWaitRunnable);
        }
        intervalWaitRunnable = new Runnable() {
            @Override
            public void run() {
                if (!isRunning || isStopping) {
                    finishSequence(true);
                    return;
                }

                long remainingMs = intervalEndElapsedMs - SystemClock.elapsedRealtime();
                if (remainingMs > 100L) {
                    int secLeft = (int) Math.ceil(remainingMs / 1000.0);
                    updateIntervalWaitProgress(secLeft);
                    handler.postDelayed(this, Math.min(1000L, remainingMs));
                } else {
                    executeNextFrame();
                }
            }
        };
        handler.postDelayed(intervalWaitRunnable, Math.min(1000L, secondsLeft * 1000L));
    }

    private void updateIntervalWaitProgress(int remainingSec) {
        long elapsedMs = System.currentTimeMillis() - sequenceStartTimeMs;
        long estimatedRemainingMs = calculateEstimatedRemainingTime(elapsedMs);

        String frameStr = (totalFrames > 0) ? (framesCaptured + " / " + totalFrames) : (framesCaptured + " / ∞");
        if (listener != null) {
            listener.onProgressUpdate(framesCaptured, totalFrames, elapsedMs, estimatedRemainingMs,
                    "Captured " + frameStr + " • Next in " + remainingSec + "s");
        }
    }

    private long calculateEstimatedRemainingTime(long elapsedMs) {
        if (totalFrames <= 0) return 0;
        int remainingFrames = totalFrames - framesCaptured;
        if (remainingFrames <= 0) return 0;

        if (averageFrameDurationMs > 0) {
            return remainingFrames * averageFrameDurationMs;
        } else {
            long expMs = (cameraController.getCurrentExposureNs() > 0) ? (cameraController.getCurrentExposureNs() / 1_000_000L) : 250L;
            return remainingFrames * (expMs + (intervalSeconds * 1000L) + 1000L);
        }
    }

    public void stopSequence() {
        if (!isRunning) return;

        isStopping = true;
        setState(State.STOPPING);

        cancelPendingCallbacks();

        // If camera is not currently exposing, finish right away
        if (!cameraController.isCapturing()) {
            finishSequence(true);
        } else {
            if (listener != null) {
                listener.onProgressUpdate(framesCaptured, totalFrames,
                        System.currentTimeMillis() - sequenceStartTimeMs, 0,
                        "Stopping safely… finishing current frame");
            }
        }
    }

    private void cancelPendingCallbacks() {
        if (countdownRunnable != null) {
            handler.removeCallbacks(countdownRunnable);
            countdownRunnable = null;
        }
        if (intervalWaitRunnable != null) {
            handler.removeCallbacks(intervalWaitRunnable);
            intervalWaitRunnable = null;
        }
        if (retryCaptureRunnable != null) {
            handler.removeCallbacks(retryCaptureRunnable);
            retryCaptureRunnable = null;
        }
    }

    private void finishSequence(boolean cancelled) {
        isRunning = false;
        isStopping = false;
        setState(State.IDLE);

        cancelPendingCallbacks();

        if (listener != null) {
            listener.onSequenceFinished(framesCaptured, cancelled);
        }
    }

    private void setState(State state) {
        this.currentState = state;
        if (listener != null) {
            listener.onStateChanged(state);
        }
    }

    public int getFramesCaptured() {
        return framesCaptured;
    }
}
