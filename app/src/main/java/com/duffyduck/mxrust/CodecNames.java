package com.duffyduck.mxrust;

import java.util.Locale;

/** Pure-Java codec naming for error reports (unit-testable on the JVM). */
final class CodecNames {
    private CodecNames() {}

    /**
     * Friendly codec name from a Media3/MediaExtractor mime type plus the
     * RFC 6381 codecs string (may be null), e.g. video/hevc + hvc1.2.4...
     * -> "HEVC 10-bit (H.265)", audio/vnd.dts -> "DTS".
     */
    static String friendly(String mime, String codecs) {
        if (mime == null) return "?";
        String m = mime.toLowerCase(Locale.US);
        String c = codecs == null ? "" : codecs.toLowerCase(Locale.US);
        switch (m) {
            case "video/avc":
                // avc1.6e.... = profile_idc 110 = High 10 (Hi10P, no HW decoder)
                if (c.startsWith("avc1.6e") || c.startsWith("avc3.6e")) return "H.264 Hi10P (10-bit)";
                return "H.264 (AVC)";
            case "video/hevc":
                // hvc1.2 / hev1.2 = Main 10 profile
                if (c.startsWith("hvc1.2") || c.startsWith("hev1.2")) return "HEVC 10-bit (H.265 Main10)";
                return "HEVC (H.265)";
            case "video/mp4v-es": return "MPEG-4 ASP (DivX/Xvid)";
            case "video/mpeg2": return "MPEG-2";
            case "video/mpeg": return "MPEG-1/2";
            case "video/vc1": return "VC-1";
            case "video/av01": return "AV1";
            case "video/x-vnd.on2.vp9": {
                // RFC 6381: vp09.PP.LL.DD[.CC...] PP=profile, DD=bit depth.
                // Profile 2 = 10-bit (no HW decode on many chips, e.g. A50),
                // Profile 0 = 8-bit 4:2:0, Profile 1 = 8-bit 4:2:2/4:4:4,
                // Profile 3 = 10/12-bit 4:2:2/4:4:4.
                String[] parts = c.split("\\.");
                if (parts.length >= 4 && parts[0].equals("vp09")) {
                    try {
                        int profile = Integer.parseInt(parts[1]);
                        int depth = Integer.parseInt(parts[3]);
                        return "VP9 Profile " + profile + " (" + depth + "-bit)";
                    } catch (NumberFormatException ignored) { }
                }
                return "VP9";
            }
            case "video/x-vnd.on2.vp8": return "VP8";
            case "video/dolby-vision": return "Dolby Vision";
            case "video/h263": return "H.263";
            case "video/mjpeg": return "MJPEG";
            case "audio/vnd.dts": return "DTS";
            case "audio/vnd.dts.hd": return "DTS-HD";
            case "audio/vnd.dts.hd;profile=lbr": return "DTS Express";
            case "audio/vnd.dolby.mlp":
            case "audio/true-hd": return "Dolby TrueHD";
            case "audio/ac3": return "Dolby Digital (AC3)";
            case "audio/eac3": return "Dolby Digital Plus (E-AC3)";
            case "audio/eac3-joc": return "Dolby Atmos (E-AC3 JOC)";
            case "audio/flac":
            case "audio/x-flac": return "FLAC";
            case "audio/opus": return "Opus";
            case "audio/vorbis": return "Vorbis";
            case "audio/mp4a-latm": return "AAC";
            case "audio/mpeg": return "MP3";
            case "audio/alac": return "ALAC";
            case "audio/amr-nb": return "AMR-NB";
            case "audio/amr-wb": return "AMR-WB";
            case "audio/raw": return "PCM";
            case "audio/g711-alaw": return "PCM A-law";
            case "audio/g711-mlaw": return "PCM mu-law";
            default:
                if (m.startsWith("video/")) return "Video " + mime;
                if (m.startsWith("audio/")) return "Audio " + mime;
                return mime;
        }
    }

    /** Container name from file extension, e.g. movie.mkv -> "MKV (Matroska)". */
    static String container(String nameOrPath) {
        if (nameOrPath == null) return "?";
        String n = nameOrPath.toLowerCase(Locale.US);
        int dot = n.lastIndexOf('.');
        String ext = dot >= 0 ? n.substring(dot + 1) : "";
        switch (ext) {
            case "mkv": return "MKV (Matroska)";
            case "mp4": case "m4v": return "MP4";
            case "mov": return "MOV (QuickTime)";
            case "avi": return "AVI";
            case "webm": return "WebM";
            case "ts": case "m2ts": case "mts": return "MPEG-TS";
            case "mp3": return "MP3";
            case "flac": return "FLAC";
            case "m4a": return "M4A (MP4 audio)";
            case "ogg": case "oga": return "Ogg";
            case "opus": return "Opus (Ogg)";
            case "wav": return "WAV";
            case "aac": return "AAC (ADTS)";
            case "wma": return "WMA";
            case "wmv": return "WMV (ASF)";
            case "flv": return "FLV";
            case "3gp": return "3GP";
            default: return ext.isEmpty() ? "?" : ext.toUpperCase(Locale.US);
        }
    }

    static boolean isVideo(String mime) {
        return mime != null && mime.toLowerCase(Locale.US).startsWith("video/");
    }

    static boolean isAudio(String mime) {
        return mime != null && mime.toLowerCase(Locale.US).startsWith("audio/");
    }
}
