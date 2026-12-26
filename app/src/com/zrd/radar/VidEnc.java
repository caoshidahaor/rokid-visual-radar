package com.zrd.radar;

import android.graphics.Bitmap;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.File;
import java.nio.ByteBuffer;

/**
 * 极简 H.264 编码器：Bitmap → YUV420 → MediaCodec(硬件) → mp4。
 * 用真实时间戳（微秒）写帧，所以两路视频（hud / cam）天然对齐，后期直接 screen 混合。
 */
public class VidEnc {

    MediaCodec codec;
    MediaMuxer muxer;
    int trackIndex = -1;
    boolean muxerStarted = false;
    long baseUs = -1;
    final int w, h;
    int[] argb;
    boolean failed = false;

    public VidEnc(String path, int w, int h, int bitrate, int fps) {
        this.w = w;
        this.h = h;
        try {
            new File(path).getParentFile().mkdirs();
            MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            muxer = new MediaMuxer(path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            argb = new int[w * h];
        } catch (Throwable t) {
            failed = true;
            release();
        }
    }

    public boolean ok() { return !failed && codec != null; }

    /** 压一帧；bmp 会被缩放到 (w,h)（同一尺寸则直接取像素） */
    public void encode(Bitmap bmp, long nowUs) {
        if (!ok()) return;
        try {
            if (baseUs < 0) baseUs = nowUs;
            long pts = nowUs - baseUs;

            // 取像素
            if (bmp.getWidth() == w && bmp.getHeight() == h) {
                bmp.getPixels(argb, 0, w, 0, 0, w, h);
            } else {
                Bitmap s = Bitmap.createScaledBitmap(bmp, w, h, true);
                s.getPixels(argb, 0, w, 0, 0, w, h);
                if (s != bmp) s.recycle();
            }

            int idx = codec.dequeueInputBuffer(20000);
            if (idx < 0) return;
            Image img = codec.getInputImage(idx);
            if (img == null) { codec.queueInputBuffer(idx, 0, 0, pts, 0); drain(false); return; }
            fillYuv(img, argb, w, h);
            int size = w * h * 3 / 2;   // YUV420 8bit
            codec.queueInputBuffer(idx, 0, size, pts, 0);
            drain(false);
        } catch (Throwable t) {
            failed = true;
        }
    }

    static void fillYuv(Image img, int[] argb, int w, int h) {
        Image.Plane[] planes = img.getPlanes();
        ByteBuffer yb = planes[0].getBuffer();
        ByteBuffer ub = planes[1].getBuffer();
        ByteBuffer vb = planes[2].getBuffer();
        int yRow = planes[0].getRowStride();
        int uRow = planes[1].getRowStride();
        int vRow = planes[2].getRowStride();
        int uPix = planes[1].getPixelStride();
        int vPix = planes[2].getPixelStride();

        byte[] line = new byte[w];
        for (int y = 0; y < h; y++) {
            int base = y * w;
            for (int x = 0; x < w; x++) {
                int c = argb[base + x];
                int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
                line[x] = (byte) clamp(((66 * r + 129 * g + 25 * b + 128) >> 8) + 16);
            }
            int pos = y * yRow;
            if (pos >= 0 && pos + w <= yb.capacity()) {
                yb.position(pos);
                yb.put(line, 0, w);
            } else {
                for (int x = 0; x < w; x++) yb.put(pos + x, line[x]);
            }
        }

        boolean inter = ub.capacity() >= w * h / 2 && vb.capacity() >= w * h / 2;
        int hw = w / 2;
        if (inter) {
            byte[] row = new byte[hw * 2];
            for (int y = 0; y < h / 2; y++) {
                int base = (y * 2) * w;
                for (int x = 0; x < hw; x++) {
                    int c = argb[base + x * 2];
                    int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
                    row[x * 2] = (byte) clamp(((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128);
                    row[x * 2 + 1] = (byte) clamp(((112 * r - 94 * g - 18 * b + 128) >> 8) + 128);
                }
                int pos = y * uRow;
                if (pos >= 0 && pos + row.length <= ub.capacity()) {
                    ub.position(pos);
                    ub.put(row, 0, row.length);
                } else {
                    for (int k = 0; k < row.length; k++) ub.put(pos + k, row[k]);
                }
            }
        } else {
            byte[] ul = new byte[hw], vl = new byte[hw];
            for (int y = 0; y < h / 2; y++) {
                int base = (y * 2) * w;
                for (int x = 0; x < hw; x++) {
                    int c = argb[base + x * 2];
                    int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
                    ul[x] = (byte) clamp(((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128);
                    vl[x] = (byte) clamp(((112 * r - 94 * g - 18 * b + 128) >> 8) + 128);
                }
                int up = y * uRow, vp = y * vRow;
                for (int x = 0; x < hw; x++) {
                    ub.put(up + x * uPix, ul[x]);
                    vb.put(vp + x * vPix, vl[x]);
                }
            }
        }
    }
    static int clamp(int v) { return v < 0 ? 0 : (v > 255 ? 255 : v); }

    void drain(boolean endOfStream) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            int idx = codec.dequeueOutputBuffer(info, endOfStream ? 20000 : 0);
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) return;
            } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (!muxerStarted) {
                    trackIndex = muxer.addTrack(codec.getOutputFormat());
                    muxer.start();
                    muxerStarted = true;
                }
            } else if (idx >= 0) {
                ByteBuffer buf = codec.getOutputBuffer(idx);
                if (buf != null && info.size > 0 && muxerStarted) {
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0;
                    if (info.size > 0) {
                        buf.position(info.offset);
                        buf.limit(info.offset + info.size);
                        muxer.writeSampleData(trackIndex, buf, info);
                    }
                }
                codec.releaseOutputBuffer(idx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
            } else {
                return;
            }
        }
    }

    public void stop() {
        if (!ok()) { release(); return; }
        try {
            codec.queueInputBuffer(codec.dequeueInputBuffer(20000), 0, 0, 0,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            drain(true);
        } catch (Throwable ignored) { }
        release();
    }

    void release() {
        try { if (codec != null) { codec.stop(); codec.release(); } } catch (Throwable ignored) { }
        try { if (muxer != null) { if (muxerStarted) muxer.stop(); muxer.release(); } } catch (Throwable ignored) { }
        codec = null;
        muxer = null;
    }
}
