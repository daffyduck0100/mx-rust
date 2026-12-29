package com.duffyduck.mxrust;

/** Thin JNI bridge to the Rust core (libmxcore.so). Falls back to Java if the .so fails to load. */
public final class RustCore {
    private static final boolean LOADED;
    static {
        boolean ok;
        try { System.loadLibrary("mxcore"); ok = true; }
        catch (Throwable t) { ok = false; }
        LOADED = ok;
    }
    private RustCore() {}

    public static boolean isLoaded() { return LOADED; }

    public static native String parseSubtitles(String content, String ext);
    public static native long subtitleLookupTime(long videoMs, long offsetMs, double speedPercent);
    public static native int classifyDrag(float dx, float dy, float startXRatio);
    public static native String resumeKey(String path, long size, long mtime);
    public static native int searchScore(String name, String query);
    public static native String formatTime(long ms);
    /** Rust EBML demux + bundled libavcodec decode. Returns RGBA bytes
     *  with 8-byte LE header (width,height), or null. */
    public static native byte[] extractThumbnail(String path, long targetMs, int maxW);
    public static native String thumbDiag();

    // ---- safe wrappers with Java fallbacks ----
    public static String parseSubtitlesSafe(String content, String ext) {
        if (LOADED) { try { return parseSubtitles(content, ext); } catch (Throwable ignored) {} }
        return "";
    }
    public static long subtitleLookupTimeSafe(long videoMs, long offsetMs, double speedPercent) {
        if (LOADED) { try { return subtitleLookupTime(videoMs, offsetMs, speedPercent); } catch (Throwable ignored) {} }
        double s = speedPercent <= 0 ? 100.0 : speedPercent;
        return Math.round((videoMs - offsetMs) * s / 100.0);
    }
    public static int classifyDragSafe(float dx, float dy, float startXRatio) {
        if (LOADED) { try { return classifyDrag(dx, dy, startXRatio); } catch (Throwable ignored) {} }
        float adx = Math.abs(dx), ady = Math.abs(dy);
        if (adx < 24 && ady < 24) return 0;
        if (adx > ady * 1.4f) return 2;
        if (ady > adx * 1.4f) return startXRatio < 0.5f ? 3 : 4;
        return 0;
    }
    public static String resumeKeySafe(String path, long size, long mtime) {
        if (LOADED) { try { return resumeKey(path, size, mtime); } catch (Throwable ignored) {} }
        return "r" + Long.toHexString((path + size + mtime).hashCode());
    }
    public static int searchScoreSafe(String name, String query) {
        if (LOADED) { try { return searchScore(name, query); } catch (Throwable ignored) {} }
        return name.toLowerCase().contains(query.toLowerCase()) ? 100 : -1;
    }
    public static String formatTimeSafe(long ms) {
        if (LOADED) { try { return formatTime(ms); } catch (Throwable ignored) {} }
        long t = Math.max(0, ms) / 1000;
        long h = t / 3600, m = (t % 3600) / 60, s = t % 60;
        return h > 0 ? String.format("%d:%02d:%02d", h, m, s) : String.format("%d:%02d", m, s);
    }
}
