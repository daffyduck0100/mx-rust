package com.duffyduck.mxrust;

import androidx.media3.common.C;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.SeekPoint;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;

/**
 * Self-built seek index for Matroska/WebM files whose Cues element is
 * malformed or incomplete.
 *
 * Why this exists: a long livestream/yt-dlp WebM can carry a Cues element
 * whose declared size ends after the first CuePoint. Stock Media3 then
 * builds a seek map with exactly ONE point (the first cue, e.g. raw
 * 30:00 at byte ~700), so every seek — to 10 minutes, to 4:38, forward
 * from anywhere — lands back at the beginning of the file, exactly as
 * the user reported on 5.webm. MX Player/FFmpeg seek fine because they
 * scan clusters themselves.
 *
 * This scanner walks only EBML element headers at Segment level,
 * skipping cluster payloads with channel seeks, and records each
 * Cluster's byte position and Timestamp. A 14-hour file has on the
 * order of 10k clusters, so the scan is a few thousand small header
 * reads and finishes in well under a second; no media data is read.
 * Orphan cue elements left at Segment level by a truncated Cues size
 * are skipped by their own declared sizes like any unknown element.
 *
 * Pure Java (FileChannel in, SeekMap out) so it is JVM-testable.
 */
public final class MatroskaClusterIndex {
    private static final long ID_SEGMENT = 0x18538067L;
    private static final long ID_SEEKHEAD = 0x114D9B74L;
    private static final long ID_INFO = 0x1549A966L;
    private static final long ID_TRACKS = 0x1654AE6BL;
    private static final long ID_CLUSTER = 0x1F43B675L;
    private static final long ID_CUES = 0x1C53BB6BL;
    private static final long ID_ATTACHMENTS = 0x1941A469L;
    private static final long ID_CHAPTERS = 0x1043A770L;
    private static final long ID_TAGS = 0x1254C367L;
    private static final long ID_TIMESTAMP = 0xE7L;
    private static final long ID_TIMESTAMP_SCALE = 0x2AD7B1L;
    private static final long ID_DURATION = 0x4489L;
    private static final long ID_SIMPLE_BLOCK = 0xA3L;
    private static final long ID_BLOCK_GROUP = 0xA0L;

    /** Raw (unnormalized) cluster times in microseconds, ascending. */
    public final long[] timesUs;
    /** Byte position of each cluster element. */
    public final long[] positions;
    /** Raw duration in microseconds, or C.TIME_UNSET. */
    public final long durationUs;

    private MatroskaClusterIndex(long[] timesUs, long[] positions, long durationUs) {
        this.timesUs = timesUs;
        this.positions = positions;
        this.durationUs = durationUs;
    }

    public int size() { return timesUs.length; }
    public long firstTimeUs() { return timesUs.length > 0 ? timesUs[0] : 0; }
    public long firstPosition() { return positions.length > 0 ? positions[0] : 0; }
    public long lastTimeUs() { return timesUs.length > 0 ? timesUs[timesUs.length - 1] : 0; }

    // ---------------- EBML header reading ----------------

    private static class Header {
        long id; long size; long contentPos; boolean unknownSize;
        long end(long limit) { return unknownSize ? limit : contentPos + size; }
    }

    private static int vintLength(int firstByte) {
        if (firstByte == 0) return -1;
        int len = 1;
        int mask = 0x80;
        while ((firstByte & mask) == 0) { len++; mask >>= 1; }
        return len;
    }

    private static byte[] readAt(FileChannel ch, long pos, int len) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(len);
        int got = 0;
        while (got < len) {
            int n = ch.read(buf, pos + got);
            if (n < 0) break;
            got += n;
        }
        if (got < len) return null;
        return buf.array();
    }

    /** Read an EBML element header at pos; null if not parseable. */
    private static Header readHeader(FileChannel ch, long pos, long limit)
            throws IOException {
        if (pos < 0 || pos + 2 > limit) return null;
        byte[] head = readAt(ch, pos, (int) Math.min(16, limit - pos));
        if (head == null) return null;
        int idLen = vintLength(head[0] & 0xFF);
        if (idLen < 1 || idLen > 4 || pos + idLen >= limit) return null;
        long id = 0;
        for (int i = 0; i < idLen; i++) id = (id << 8) | (head[i] & 0xFF);
        if (idLen >= head.length) return null;
        int sizeLen = vintLength(head[idLen] & 0xFF);
        if (sizeLen < 1 || sizeLen > 8 || idLen + sizeLen > head.length) return null;
        long size = head[idLen] & (0xFF >> sizeLen);
        for (int i = 1; i < sizeLen; i++) size = (size << 8) | (head[idLen + i] & 0xFF);
        Header h = new Header();
        h.id = id;
        h.contentPos = pos + idLen + sizeLen;
        long allOnes = (1L << (7 * sizeLen)) - 1;
        h.unknownSize = size == allOnes;
        h.size = h.unknownSize ? -1 : size;
        if (!h.unknownSize && (size < 0 || h.contentPos + size > limit + (1L << 20))) {
            // Declared size runs far past EOF: treat as unknown so the
            // caller can still scan children until a sibling appears.
            h.unknownSize = true;
            h.size = -1;
        }
        return h;
    }

    private static long readUint(FileChannel ch, Header h) throws IOException {
        if (h.unknownSize || h.size < 1 || h.size > 8) return -1;
        byte[] b = readAt(ch, h.contentPos, (int) h.size);
        if (b == null) return -1;
        long v = 0;
        for (byte x : b) v = (v << 8) | (x & 0xFF);
        return v;
    }

    private static double readFloat(FileChannel ch, Header h) throws IOException {
        if (h.unknownSize || (h.size != 4 && h.size != 8)) return -1;
        byte[] b = readAt(ch, h.contentPos, (int) h.size);
        if (b == null) return -1;
        ByteBuffer buf = ByteBuffer.wrap(b);
        return h.size == 4 ? buf.getFloat() : buf.getDouble();
    }

    private static boolean isSegmentLevel(long id) {
        return id == ID_CLUSTER || id == ID_CUES || id == ID_SEEKHEAD
                || id == ID_INFO || id == ID_TRACKS || id == ID_TAGS
                || id == ID_CHAPTERS || id == ID_ATTACHMENTS;
    }

    /**
     * Scan a Matroska/WebM file and build the cluster index, or return
     * null if this is not Matroska or no clusters were found.
     */
    public static MatroskaClusterIndex scan(FileChannel ch, long length) {
        try {
            return scanOrThrow(ch, length);
        } catch (Throwable t) {
            return null;
        }
    }

    private static MatroskaClusterIndex scanOrThrow(FileChannel ch, long length)
            throws IOException {
        if (ch == null || length < 16) return null;
        // Find the Segment (usually right after the EBML header).
        long pos = 0;
        long segmentContent = -1, segmentEnd = length;
        for (int i = 0; i < 8 && pos < length; i++) {
            Header h = readHeader(ch, pos, length);
            if (h == null) return null;
            if (h.id == ID_SEGMENT) {
                segmentContent = h.contentPos;
                segmentEnd = Math.min(length, h.end(length));
                break;
            }
            if (h.unknownSize) return null;
            pos = h.contentPos + h.size;
        }
        if (segmentContent < 0) return null;

        long timestampScale = 1_000_000L; // ns per timestamp unit (default ms)
        double durationUnits = -1;
        List<Long> times = new ArrayList<>();
        List<Long> positions = new ArrayList<>();
        // Cluster timestamps are in TimestampScale units; Info usually
        // precedes clusters, but collect raw units and convert at the end
        // in case it does not.
        List<Long> rawTimestamps = new ArrayList<>();

        pos = segmentContent;
        int guard = 0;
        while (pos < segmentEnd && guard++ < 2_000_000) {
            Header h = readHeader(ch, pos, segmentEnd);
            if (h == null) break;
            long end = Math.min(segmentEnd, h.end(segmentEnd));
            if (h.id == ID_INFO && !h.unknownSize) {
                long p = h.contentPos;
                while (p < end) {
                    Header c = readHeader(ch, p, end);
                    if (c == null || c.unknownSize) break;
                    if (c.id == ID_TIMESTAMP_SCALE) {
                        long v = readUint(ch, c);
                        if (v > 0) timestampScale = v;
                    } else if (c.id == ID_DURATION) {
                        durationUnits = readFloat(ch, c);
                    }
                    p = c.contentPos + c.size;
                }
                pos = end;
            } else if (h.id == ID_CLUSTER) {
                long clusterPos = pos;
                long timestamp = -1;
                long p = h.contentPos;
                long clusterEnd = end;
                int innerGuard = 0;
                while (p < clusterEnd && innerGuard++ < 100_000) {
                    Header c = readHeader(ch, p, clusterEnd);
                    if (c == null) break;
                    if (h.unknownSize && isSegmentLevel(c.id)) {
                        clusterEnd = p; // unknown-size cluster ends here
                        break;
                    }
                    if (c.id == ID_TIMESTAMP) {
                        timestamp = readUint(ch, c);
                        if (!h.unknownSize) break; // known size: skip payload
                    }
                    if (c.id == ID_SIMPLE_BLOCK || c.id == ID_BLOCK_GROUP) {
                        if (!h.unknownSize) break;
                        if (timestamp >= 0) {
                            // Unknown-size cluster: we only need its
                            // timestamp; keep scanning headers cheaply by
                            // skipping block payloads until a sibling.
                        }
                    }
                    if (c.unknownSize) break;
                    p = c.contentPos + c.size;
                }
                if (timestamp >= 0) {
                    rawTimestamps.add(timestamp);
                    positions.add(clusterPos);
                }
                pos = Math.max(clusterEnd, pos + 1);
            } else {
                // SeekHead/Tracks/Cues/Tags/orphan cue elements/unknown:
                // skip by declared size.
                if (h.unknownSize) break;
                pos = end;
            }
            if (pos <= segmentContent && guard > 1) break;
        }
        if (rawTimestamps.isEmpty()) return null;

        // Convert to microseconds, enforce ascending times.
        long[] t = new long[rawTimestamps.size()];
        long[] p = new long[positions.size()];
        int n = 0;
        long last = -1;
        for (int i = 0; i < rawTimestamps.size(); i++) {
            long us = rawTimestamps.get(i) * timestampScale / 1000L;
            if (us < last) continue; // out-of-order cluster, ignore
            t[n] = us;
            p[n] = positions.get(i);
            last = us;
            n++;
        }
        if (n == 0) return null;
        long[] timesUs = new long[n];
        long[] posArr = new long[n];
        System.arraycopy(t, 0, timesUs, 0, n);
        System.arraycopy(p, 0, posArr, 0, n);
        long durationUs = C.TIME_UNSET;
        if (durationUnits > 0) {
            durationUs = (long) (durationUnits * timestampScale / 1000.0);
        }
        return new MatroskaClusterIndex(timesUs, posArr, durationUs);
    }

    /**
     * SeekMap over the cluster index with times shifted down by
     * offsetUs (the file's start-timestamp offset, 0 for normal files).
     * rawDurationUs is the extractor-reported duration if known.
     */
    public SeekMap seekMap(final long offsetUs, long rawDurationUs) {
        final long dur = rawDurationUs != C.TIME_UNSET && rawDurationUs > 0
                ? Math.max(0, rawDurationUs - offsetUs)
                : (durationUs != C.TIME_UNSET
                        ? Math.max(0, durationUs - offsetUs) : C.TIME_UNSET);
        return new SeekMap() {
            @Override public boolean isSeekable() { return true; }
            @Override public long getDurationUs() { return dur; }
            @Override public SeekPoints getSeekPoints(long timeUs) {
                long rawTarget = timeUs + offsetUs;
                int lo = 0, hi = timesUs.length - 1, floor = 0;
                while (lo <= hi) {
                    int mid = (lo + hi) >>> 1;
                    if (timesUs[mid] <= rawTarget) { floor = mid; lo = mid + 1; }
                    else hi = mid - 1;
                }
                SeekPoint first = point(floor, offsetUs);
                SeekPoint second = floor + 1 < timesUs.length
                        ? point(floor + 1, offsetUs) : first;
                return new SeekPoints(first, second);
            }
            private SeekPoint point(int i, long offset) {
                return new SeekPoint(Math.max(0, timesUs[i] - offset), positions[i]);
            }
        };
    }
}
