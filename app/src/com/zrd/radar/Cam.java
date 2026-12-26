package com.zrd.radar;

import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Range;
import android.util.Size;

import java.util.Arrays;
import java.util.List;

/**
 * Camera2 取流：YUV_420_888，手动曝光（本机 CONTROL_MODE_AUTO 会让 provider 崩）。
 * 回调里只做"取帧 + 交出去"，重活由调用方拿走后自己处理。
 */
public class Cam {

    public interface Cb { void onImage(Image img); }

    final Context ctx;
    final int reqW, reqH;
    String err;
    boolean started;

    CameraManager cm;
    CameraDevice dev;
    CameraCaptureSession sess;
    ImageReader reader;
    HandlerThread ht;
    Handler h;

    public Cam(Context c, int w, int h) {
        ctx = c;
        reqW = w;
        reqH = h;
    }

    boolean manual = false;

    public boolean start(final Cb cb) {
        if (startOnce(cb, false)) { manual = false; return true; }
        stop();
        if (startOnce(cb, true)) { manual = true; return true; }
        return false;
    }

    public boolean isManual() { return manual; }

    boolean startOnce(final Cb cb, final boolean manualMode) {
        try {
            cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            String id = cm.getCameraIdList()[0];

            CameraCharacteristics cc = cm.getCameraCharacteristics(id);
            StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size[] sizes = map.getOutputSizes(ImageFormat.YUV_420_888);
            Size pick = null;
            for (Size s : sizes)
                if (s.getWidth() == reqW && s.getHeight() == reqH) { pick = s; break; }
            if (pick == null) pick = new Size(reqW, reqH);

            reader = ImageReader.newInstance(pick.getWidth(), pick.getHeight(), ImageFormat.YUV_420_888, 3);
            ht = new HandlerThread("cam");
            ht.start();
            h = new Handler(ht.getLooper());

            reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                public void onImageAvailable(ImageReader r) {
                    Image img = null;
                    try {
                        img = r.acquireLatestImage();
                        if (img != null) cb.onImage(img);
                    } catch (Throwable ignored) {
                    } finally {
                        if (img != null) img.close();
                    }
                }
            }, h);

            final Object lock = new Object();
            final boolean[] opened = {false};
            cm.openCamera(id, new CameraDevice.StateCallback() {
                public void onOpened(CameraDevice d) {
                    dev = d;
                    synchronized (lock) { opened[0] = true; lock.notifyAll(); }
                }
                public void onDisconnected(CameraDevice d) { d.close(); }
                public void onError(CameraDevice d, int e) { d.close(); err = "open error " + e;
                    synchronized (lock) { lock.notifyAll(); } }
            }, h);
            synchronized (lock) { if (!opened[0]) lock.wait(4000); }
            if (dev == null) { err = "camera open timeout"; return false; }

            final Object slock = new Object();
            final boolean[] ok = {false};
            dev.createCaptureSession(Arrays.asList(reader.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                        public void onConfigured(CameraCaptureSession s) {
                            sess = s;
                            try {
                                CaptureRequest.Builder b = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                b.addTarget(reader.getSurface());
                                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
                                b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
                                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<Integer>(30, 30));
                                if (manualMode) {
                                    // 兜底：固定曝光（1 代机上 AUTO 会让 provider 崩）
                                    b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_OFF);
                                    b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
                                    b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, 8000000L);
                                    b.set(CaptureRequest.SENSOR_SENSITIVITY, 500);
                                } else {
                                    // 优先自动曝光：环境明暗变化时能自适应
                                    b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                                    b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                                }
                                s.setRepeatingRequest(b.build(), null, h);
                                synchronized (slock) { ok[0] = true; slock.notifyAll(); }
                            } catch (Throwable t) {
                                err = "request " + t;
                                synchronized (slock) { slock.notifyAll(); }
                            }
                        }
                        public void onConfigureFailed(CameraCaptureSession s) {
                            err = "session failed";
                            synchronized (slock) { slock.notifyAll(); }
                        }
                    }, h);
            synchronized (slock) { if (!ok[0]) slock.wait(4000); }
            started = ok[0];
            return started;
        } catch (Throwable t) {
            err = String.valueOf(t);
            return false;
        }
    }

    public void stop() {
        try { if (sess != null) sess.close(); } catch (Throwable ignored) { }
        try { if (dev != null) dev.close(); } catch (Throwable ignored) { }
        try { if (reader != null) reader.close(); } catch (Throwable ignored) { }
        try { if (ht != null) ht.quitSafely(); } catch (Throwable ignored) { }
        sess = null; dev = null; reader = null; ht = null;
    }
}
