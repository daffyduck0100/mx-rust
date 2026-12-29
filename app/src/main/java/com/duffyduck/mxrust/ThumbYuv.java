package com.duffyduck.mxrust;

import java.nio.ByteBuffer;

/** YUV420 -> ARGB conversion — logic in Rust core (logic.rs). */
final class ThumbYuv {
    private ThumbYuv() {}

    private static byte[] bytes(ByteBuffer b) {
        ByteBuffer d = b.duplicate(); d.position(0);
        byte[] out = new byte[d.remaining()];
        d.get(out);
        return out;
    }

    static int[] toArgb(ByteBuffer y, int yRowStride, int yPixelStride,
                        ByteBuffer u, int uRowStride, int uPixelStride,
                        ByteBuffer v, int vRowStride, int vPixelStride,
                        int cropLeft, int cropTop, int w, int h, int sampleBytes) {
        if (RustCore.isLoaded()) {
            try {
                return RustCore.yuv420ToArgb(bytes(y), yRowStride, yPixelStride,
                        bytes(u), uRowStride, uPixelStride,
                        bytes(v), vRowStride, vPixelStride,
                        cropLeft, cropTop, w, h, sampleBytes);
            } catch (Throwable ignored) {}
        }
        return new int[w * h];
    }
}
