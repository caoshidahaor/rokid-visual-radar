package com.zrd.radar;

import android.graphics.Bitmap;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 异步录像：主线程只负责"递帧"，缩放/转YUV/编码全在独立线程做。
 * 队列满了就丢帧（并回收 Bitmap），保证检测主循环不被拖慢。
 * 队列里的 Bitmap 由本类负责 recycle。
 *
 * 分段保存：每 SEG_MS 毫秒换一个新文件，这样即使进程被杀，
 * 已经写完的分段仍然是合法 mp4（moov 已写入），最多丢最后一段。
 */
public class VideoRecorder {

    public static final long SEG_MS = 20000;

    final ArrayBlockingQueue<Item> q = new ArrayBlockingQueue<Item>(2);
    final AtomicReference<VidEnc> enc = new AtomicReference<VidEnc>();
    final String pathPrefix;      // 例如 .../cam-20261207-182527
    final int w, h, bitrate, fps;
    Thread worker;
    volatile boolean running = true;
    volatile long segStart;
    volatile int segIdx = 1;
    int fed = 0, dropped = 0, encoded = 0;

    static class Item {
        Bitmap bmp;
        long us;
        Item(Bitmap b, long t) { bmp = b; us = t; }
    }

    public VideoRecorder(String path, int w, int h, int bitrate, int fps) {
        this.w = w; this.h = h; this.bitrate = bitrate; this.fps = fps;
        String base = path;
        if (base.toLowerCase().endsWith(".mp4")) base = base.substring(0, base.length() - 4);
        pathPrefix = base;
        VidEnc e = new VidEnc(segName(1), w, h, bitrate, fps);
        enc.set(e);
        segStart = System.currentTimeMillis();
        if (!e.ok()) { running = false; return; }
        worker = new Thread(new Runnable() {
            public void run() { loop(); }
        }, "vidrec");
        worker.setPriority(Thread.NORM_PRIORITY - 1);
        worker.start();
    }

    private String segName(int idx) {
        return idx <= 1 ? pathPrefix + ".mp4" : pathPrefix + "-p" + idx + ".mp4";
    }

    public boolean ok() {
        VidEnc e = enc.get();
        return running && e != null && e.ok();
    }

    /** 主线程调用：把这一帧交给录像线程（所有权转移） */
    public void feed(Bitmap bmp, long nowUs) {
        if (!ok()) { if (bmp != null) bmp.recycle(); return; }
        if (!q.offer(new Item(bmp, nowUs))) {
            dropped++;
            if (bmp != null) bmp.recycle();
        } else {
            fed++;
        }
        // 到时间就切下一段（在调用线程做，工作线程只管编码）
        if (System.currentTimeMillis() - segStart > SEG_MS) {
            rotate();
        }
    }

    /** 切分段：先换引用再收尾旧编码器，保证旧文件 moov 写入 */
    synchronized void rotate() {
        VidEnc old = enc.get();
        if (old == null) return;
        segIdx++;
        VidEnc ne = new VidEnc(segName(segIdx), w, h, bitrate, fps);
        enc.set(ne);
        segStart = System.currentTimeMillis();
        try { old.stop(); } catch (Throwable ignored) { }
    }

    void loop() {
        while (running) {
            try {
                Item it = q.poll(100, TimeUnit.MILLISECONDS);
                if (it == null) continue;
                VidEnc e = enc.get();
                try {
                    if (e != null && e.ok()) { e.encode(it.bmp, it.us); encoded++; }
                } catch (Throwable ignored) {
                } finally {
                    if (it.bmp != null) it.bmp.recycle();
                }
            } catch (InterruptedException e) {
                break;
            }
        }
        // 收尾：把剩下的写完
        Item it;
        while ((it = q.poll()) != null) {
            VidEnc e = enc.get();
            try { if (e != null) { e.encode(it.bmp, it.us); encoded++; } } catch (Throwable ignored) { }
            if (it.bmp != null) it.bmp.recycle();
        }
        VidEnc e = enc.get();
        if (e != null) e.stop();
    }

    public void stop() {
        running = false;
        if (worker != null) {
            try { worker.join(4000); } catch (InterruptedException ignored) { }
        }
    }

    public String stats() {
        return "fed=" + fed + " enc=" + encoded + " drop=" + dropped + " seg=" + segIdx;
    }
}
