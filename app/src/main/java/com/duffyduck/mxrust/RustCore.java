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
    // v1.5.0 logic core
    public static native String codecFriendly(String mime, String codecs);
    public static native String containerName(String path);
    public static native int mediaKind(String mime);
    public static native String cleanSubtitle(String text);
    public static native String digitsForLang(String s, int lang);
    public static native String pickLang(int lang, String fa, String en, String ru, String ar);
    public static native int isRtlLang(int lang);
    public static native String normPath(String path);
    public static native String formatSizeParts(long bytes);
    public static native int[] randomTheme(long seed);
    public static native int readableArgb(int fg, int bg, double ratio);
    public static native long[] thumbTimesUs(long durationMs);
    public static native String thumbFileName(String key);
    public static native float clampSpeed(float v);
    public static native float clampZoom(float v);
    public static native long seekTarget(long startMs, float dx, float width, long durationMs);
    public static native float levelFromDrag(float start, float dy, float height);
    public static native int[] aspectSize(int sw, int sh, int vw, int vh, int mode, float zoom);
    public static native int compareNames(String a, String b);
    public static native int classifyExtension(String name);
    public static native int resumeShouldOffer(long posMs, long durMs);
    public static native int progressPermille(long posMs, long durMs);
    public static native String folderGroupKey(String path, String folderName);
    public static native int[] yuv420ToArgb(byte[] y, int yRs, int yPs, byte[] u, int uRs, int uPs,
            byte[] v, int vRs, int vPs, int cropL, int cropT, int w, int h, int sampleBytes);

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

    // Safe wrappers (Java fallback only if .so missing)
    public static String codecFriendlySafe(String m, String c) {
        if (LOADED) { try { return codecFriendly(m == null ? "" : m, c == null ? "" : c); } catch (Throwable ignored) {} }
        return m == null ? "?" : m;
    }
    public static String containerNameSafe(String p) {
        if (LOADED) { try { return containerName(p == null ? "" : p); } catch (Throwable ignored) {} }
        return "?";
    }
    public static int mediaKindSafe(String m) {
        if (LOADED) { try { return mediaKind(m == null ? "" : m); } catch (Throwable ignored) {} }
        return 0;
    }
    public static String cleanSubtitleSafe(String t) {
        if (LOADED) { try { return cleanSubtitle(t == null ? "" : t); } catch (Throwable ignored) {} }
        return t == null ? "" : t;
    }
    public static int compareNamesSafe(String a, String b) {
        if (LOADED) { try { return compareNames(a, b); } catch (Throwable ignored) {} }
        return a.compareToIgnoreCase(b);
    }
}
