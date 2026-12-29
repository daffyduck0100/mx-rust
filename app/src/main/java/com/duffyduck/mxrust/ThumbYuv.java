package com.duffyduck.mxrust;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Pure YUV420 -> ARGB conversion for thumbnails, no Android dependencies
 * so it is unit-testable on the JVM.
 *
 * Handles both 8-bit planes (pixelStride 1) and 10-bit planes stored in
 * 16-bit samples (pixelStride 2), which is what HEVC Main10 / VP9
 * Profile 2 decoders produce (P010-style: the 10-bit value is MSB-aligned
 * in a little-endian uint16, so value >> 8 is the 8-bit component; some
 * vendor formats store it LSB-aligned, value & 0x3FF, handled by the
 * heuristic in sample8()).
 */
final class ThumbYuv {
    private ThumbYuv() {}

    /** One plane sample as 8-bit. sampleBytes is bytes per sample (1 or
     *  2), NOT pixelStride: semi-planar 8-bit chroma also has
     *  pixelStride 2 (interleaved U/V) but 1-byte samples. */
    static int sample8(ByteBuffer plane, int index, int sampleBytes) {
        if (sampleBytes >= 2) {
            int v = plane.getShort(index) & 0xFFFF;
            // P010: 10 bits in the top of the uint16 (low 6 bits zero).
            // LSB-aligned vendor format: value < 1024 with low bits used.
            if ((v & 0x3F) == 0 && v >= 0x400) return (v >> 8) & 0xFF;
            if (v < 1024) return (v >> 2) & 0xFF;
            return (v >> 8) & 0xFF;
        }
        return plane.get(index) & 0xFF;
    }

    /**
     * Convert cropped YUV420 planes to ARGB pixels (row-major, w*h).
     * Chroma is 2x2 subsampled; crop offsets apply to luma, chroma uses
     * crop/2. Planes may be direct or heap buffers; byte order is forced
     * little-endian for 16-bit samples.
     */
    static int[] toArgb(ByteBuffer y, int yRowStride, int yPixelStride,
                        ByteBuffer u, int uRowStride, int uPixelStride,
                        ByteBuffer v, int vRowStride, int vPixelStride,
                        int cropLeft, int cropTop, int w, int h, int sampleBytes) {
        y = y.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        u = u.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        v = v.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int[] out = new int[w * h];
        int cLeft = cropLeft / 2, cTop = cropTop / 2;
        for (int row = 0; row < h; row++) {
            int yBase = (cropTop + row) * yRowStride + cropLeft * yPixelStride;
            int uBase = (cTop + row / 2) * uRowStride + cLeft * uPixelStride;
            int vBase = (cTop + row / 2) * vRowStride + cLeft * vPixelStride;
            int oBase = row * w;
            for (int col = 0; col < w; col++) {
                int yy = sample8(y, yBase + col * yPixelStride, sampleBytes);
                int uu = sample8(u, uBase + (col / 2) * uPixelStride, sampleBytes);
                int vv = sample8(v, vBase + (col / 2) * vPixelStride, sampleBytes);
                out[oBase + col] = yuvToArgb(yy, uu, vv);
            }
        }
        return out;
    }

    /** BT.601 limited-range YUV -> ARGB. */
    static int yuvToArgb(int y, int u, int v) {
        int yy = Math.max(0, y - 16);
        int uu = u - 128, vv = v - 128;
        int r = (298 * yy + 409 * vv + 128) >> 8;
        int g = (298 * yy - 100 * uu - 208 * vv + 128) >> 8;
        int b = (298 * yy + 516 * uu + 128) >> 8;
        r = Math.max(0, Math.min(255, r));
        g = Math.max(0, Math.min(255, g));
        b = Math.max(0, Math.min(255, b));
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }
}
