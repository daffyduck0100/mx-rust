package com.duffyduck.mxrust;

import android.util.Log;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.ParserException;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.DataReader;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.SeekPoint;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.mkv.MatroskaExtractor;
import androidx.media3.extractor.text.DefaultSubtitleParserFactory;

import java.io.IOException;
import java.util.HashSet;
import java.util.Set;

/**
 * Matroska/WebM extractor tolerant of a malformed Cues element, a late
 * first cue, and a non-zero start timestamp.
 *
 * Malformed Cues: some recordings (long livestream/yt-dlp WebMs) carry a
 * Cues element whose declared size ends before its CuePoint children do,
 * so stock Media3 (1.8) throws ParserException "Element 179 must be in a
 * Cues" (179 = CueTime 0xB3) and the whole file is unplayable even though
 * the clusters are fine and FFmpeg/MX Player play it. Orphan cue elements
 * are skipped instead of failing playback.
 *
 * Late first cue: the first usable cue can be far into the file. Media3's
 * ChunkIndex then maps a seek to 0 onto that first cue, falsely skipping
 * the intact opening. When the first cue is late but its byte position is
 * far into the file, a synthetic seek point (time 0, position 0) is
 * prepended so seeking to the start re-reads linearly from the first
 * cluster like FFmpeg/MX.
 *
 * Timestamp offset (the real 5.webm bug): in such recordings the cluster
 * timestamps themselves can start at e.g. 30:00 instead of 0:00. The
 * first cue then reads "30:00 at byte ~700" and the first samples carry
 * timestamp 30:00 even when read from byte 0, so the player position
 * starts at 30:00 and Restart (seek to 0) lands at 30:00 again, exactly
 * as the user reported. MX/FFmpeg subtract the start time. We do the
 * same: when the first cue time is late but its byte position is near
 * the start of the file, that cue time is a timestamp offset, not a
 * late cue — sample timestamps, seek-map times and duration are all
 * shifted down by it, so the beginning is 0:00. If there is no usable
 * cue index, the same offset is taken from the first sample when
 * playback was asked to start at 0 and that sample is far from 0.
 *
 * MatroskaExtractor.init() is final, so this is a delegating Extractor
 * wrapper around a tolerant subclass, intercepting seekMap() and track
 * sample timestamps. Diagnostics (seek-map first point, offset decision,
 * first sample raw/normalized, seek targets) are logged under MxRust.
 */
public class TolerantMatroskaExtractor implements Extractor {
    /** First cue later than this counts as "late". Normal files cue at
     *  0 / first keyframe. */
    static final long LATE_FIRST_CUE_US = 2_000_000L;
    /** First cue byte position at or below this is "near file start":
     *  a late cue time there means timestamp offset, not a late cue.
     *  Headers/tracks before the first cluster are far smaller. */
    static final long NEAR_START_POSITION = 4L * 1024 * 1024;
    /** First-sample offset heuristic threshold (no usable cue index). */
    static final long FIRST_SAMPLE_OFFSET_MIN_US = 120_000_000L;

    private final Inner inner;
    private final MatroskaClusterIndex clusterIndex;
    private ExtractorOutput output;
    private SeekMap rawSeekMap;
    private long timestampOffsetUs = 0;
    private boolean offsetDecided = false;
    private long requestedSeekTimeUs = 0;
    private boolean sawSample = false;
    private final Set<Integer> loggedFirstSampleTracks = new HashSet<>();

    public TolerantMatroskaExtractor(int flags) {
        this(flags, null);
    }

    public TolerantMatroskaExtractor(int flags, MatroskaClusterIndex clusterIndex) {
        inner = new Inner(flags);
        this.clusterIndex = clusterIndex;
    }

    @Override public boolean sniff(ExtractorInput input) throws IOException {
        return inner.sniff(input);
    }

    @Override public void init(ExtractorOutput output) {
        this.output = output;
        inner.init(new ExtractorOutput() {
            @Override public TrackOutput track(int id, int type) {
                return wrapTrack(id, output.track(id, type));
            }
            @Override public void endTracks() { output.endTracks(); }
            @Override public void seekMap(SeekMap seekMap) {
                rawSeekMap = seekMap;
                output.seekMap(prepareSeekMap(seekMap));
            }
        });
    }

    @Override public int read(ExtractorInput input, PositionHolder seekPosition)
            throws IOException {
        return inner.read(input, seekPosition);
    }

    @Override public void seek(long position, long timeUs) {
        requestedSeekTimeUs = timeUs;
        Log.i("MxRust", "extractor seek byte=" + position + " timeUs=" + timeUs
                + " offsetUs=" + timestampOffsetUs);
        inner.seek(position, timeUs);
    }

    @Override public void release() { inner.release(); }

    // ---------------- timestamp offset ----------------

    private TrackOutput wrapTrack(final int id, final TrackOutput delegate) {
        return new TrackOutput() {
            @Override public void format(Format format) { delegate.format(format); }

            @Override public int sampleData(DataReader input, int length,
                    boolean allowEndOfInput, int sampleDataPart) throws IOException {
                return delegate.sampleData(input, length, allowEndOfInput, sampleDataPart);
            }

            @Override public void sampleData(ParsableByteArray data, int length,
                    int sampleDataPart) {
                delegate.sampleData(data, length, sampleDataPart);
            }

            @Override public void sampleMetadata(long timeUs, int flags, int size,
                    int offset, CryptoData cryptoData) {
                if (!sawSample) {
                    sawSample = true;
                    maybeDecideOffsetFromFirstSample(timeUs);
                }
                long normalized = Math.max(0, timeUs - timestampOffsetUs);
                if (loggedFirstSampleTracks.add(id)) {
                    Log.i("MxRust", "first sample track=" + id + " rawTimeUs=" + timeUs
                            + " normalizedUs=" + normalized
                            + " offsetUs=" + timestampOffsetUs);
                }
                delegate.sampleMetadata(normalized, flags, size, offset, cryptoData);
            }
        };
    }

    /** No usable cue index decided the offset: if playback was asked to
     *  start at 0 but the first sample timestamp is far from 0, the file
     *  timestamps carry a start offset (e.g. 30:00) — subtract it so the
     *  beginning is 0:00 like MX/FFmpeg. */
    private void maybeDecideOffsetFromFirstSample(long firstSampleTimeUs) {
        if (offsetDecided) return;
        offsetDecided = true;
        if (requestedSeekTimeUs == 0
                && firstSampleTimeUs > FIRST_SAMPLE_OFFSET_MIN_US) {
            timestampOffsetUs = firstSampleTimeUs;
            Log.w("MxRust", "timestamp offset from first sample: " + timestampOffsetUs
                    + "us (start was requested at 0); normalizing to 0");
            resendSeekMap();
        }
    }

    /** After a late offset decision, re-send the seek map shifted by the
     *  offset so duration/seek targets match normalized sample times. */
    private void resendSeekMap() {
        if (output != null && rawSeekMap != null) {
            output.seekMap(prepareSeekMap(rawSeekMap));
        }
    }

    /**
     * Decide offset / synthetic start from the raw seek map and return the
     * seek map to hand to the player:
     * - first cue late + near file start: timestamp offset; shift all
     *   seek times and duration down by the first cue time.
     * - first cue late + far into file: genuinely late cue; prepend
     *   synthetic (0,0) so seek-to-start reads from the first cluster.
     * - otherwise unchanged (but still shifted if an offset was already
     *   decided from the first sample).
     */
    /** True if the extractor's own cue index cannot seek across the
     *  file: unseekable, or its last cue is far before the end (the
     *  malformed-Cues case leaves a single cue at the start, so every
     *  seek lands at the beginning). */
    private boolean cueIndexInadequate(SeekMap seekMap) {
        if (!seekMap.isSeekable()) return true;
        long duration = seekMap.getDurationUs();
        if (duration == C.TIME_UNSET || duration <= 0) return false;
        try {
            long lastCue = seekMap.getSeekPoints(duration).first.timeUs;
            long midCue = seekMap.getSeekPoints(duration / 2).first.timeUs;
            return lastCue < duration - Math.max(60_000_000L, duration / 20)
                    || midCue < duration / 4;
        } catch (Throwable t) {
            return true;
        }
    }

    SeekMap prepareSeekMap(SeekMap seekMap) {
        if (seekMap == null) return null;
        // Self-scanned cluster index wins when the file's own Cues are
        // malformed/incomplete: seeking then works across the whole
        // file instead of always landing on the single surviving cue.
        if (clusterIndex != null && clusterIndex.size() > 1
                && cueIndexInadequate(seekMap)) {
            if (!offsetDecided) {
                offsetDecided = true;
                if (clusterIndex.firstTimeUs() > LATE_FIRST_CUE_US
                        && clusterIndex.firstPosition() <= NEAR_START_POSITION) {
                    timestampOffsetUs = clusterIndex.firstTimeUs();
                }
            }
            Log.w("MxRust", "cue index inadequate; using scanned cluster index: "
                    + clusterIndex.size() + " clusters, first="
                    + clusterIndex.firstTimeUs() + "us@" + clusterIndex.firstPosition()
                    + " last=" + clusterIndex.lastTimeUs()
                    + "us offsetUs=" + timestampOffsetUs);
            return clusterIndex.seekMap(timestampOffsetUs, seekMap.getDurationUs());
        }
        if (!seekMap.isSeekable()) {
            Log.i("MxRust", "seekMap unseekable durationUs=" + seekMap.getDurationUs()
                    + " offsetUs=" + timestampOffsetUs);
            if (timestampOffsetUs > 0 && seekMap.getDurationUs() != C.TIME_UNSET) {
                return new SeekMap.Unseekable(
                        Math.max(0, seekMap.getDurationUs() - timestampOffsetUs));
            }
            return seekMap;
        }
        SeekMap.SeekPoints points;
        try {
            points = seekMap.getSeekPoints(0);
        } catch (Throwable t) {
            return seekMap;
        }
        if (points == null || points.first == null) return seekMap;
        SeekPoint first = points.first;
        Log.i("MxRust", "seekMap seekable durationUs=" + seekMap.getDurationUs()
                + " firstPoint=" + first.timeUs + "us@" + first.position
                + " offsetUs=" + timestampOffsetUs);
        if (!offsetDecided && first.timeUs > LATE_FIRST_CUE_US) {
            offsetDecided = true;
            if (first.position <= NEAR_START_POSITION) {
                timestampOffsetUs = first.timeUs;
                Log.w("MxRust", "timestamp offset from first cue: " + timestampOffsetUs
                        + "us at byte " + first.position
                        + "; normalizing timestamps/duration/seek to start at 0");
            } else {
                Log.w("MxRust", "late first cue at " + (first.timeUs / 1000)
                        + "ms byte " + first.position
                        + ": prepending synthetic start seek point (0,0)");
                return syntheticStartSeekMap(seekMap, first);
            }
        }
        if (timestampOffsetUs > 0) return shiftedSeekMap(seekMap, timestampOffsetUs);
        // First cue late but offset already decided as 0 (e.g. seek map
        // re-sent): keep the synthetic start protection.
        if (first.timeUs > LATE_FIRST_CUE_US && first.position > NEAR_START_POSITION) {
            return syntheticStartSeekMap(seekMap, first);
        }
        return seekMap;
    }

    private static SeekMap syntheticStartSeekMap(final SeekMap seekMap,
            final SeekPoint firstCue) {
        return new SeekMap() {
            @Override public boolean isSeekable() { return true; }
            @Override public long getDurationUs() { return seekMap.getDurationUs(); }
            @Override public SeekPoints getSeekPoints(long timeUs) {
                if (timeUs < firstCue.timeUs) {
                    return new SeekPoints(new SeekPoint(0, 0), firstCue);
                }
                return seekMap.getSeekPoints(timeUs);
            }
        };
    }

    private static SeekMap shiftedSeekMap(final SeekMap seekMap, final long offsetUs) {
        return new SeekMap() {
            @Override public boolean isSeekable() { return true; }
            @Override public long getDurationUs() {
                long d = seekMap.getDurationUs();
                return d == C.TIME_UNSET ? d : Math.max(0, d - offsetUs);
            }
            @Override public SeekPoints getSeekPoints(long timeUs) {
                SeekPoints p = seekMap.getSeekPoints(timeUs + offsetUs);
                return new SeekPoints(shift(p.first), shift(p.second));
            }
            private SeekPoint shift(SeekPoint p) {
                return new SeekPoint(Math.max(0, p.timeUs - offsetUs), p.position);
            }
        };
    }

    /** Kept for tests / callers: wrap without offset state. */
    static SeekMap wrapSeekMap(SeekMap seekMap) {
        return new TolerantMatroskaExtractor(0).prepareSeekMap(seekMap);
    }

    private static class Inner extends MatroskaExtractor {
        private int skippedCueElements = 0;

        Inner(int flags) {
            super(new DefaultSubtitleParserFactory(), flags);
        }

        private boolean isOrphanCueError(ParserException e) {
            String m = e.getMessage();
            return m != null && m.contains("must be in a Cues");
        }

        private void noteSkipped(int id) {
            if (++skippedCueElements == 1) {
                Log.w("MxRust", "malformed Cues: skipping orphan cue element id=" + id
                        + " (seeking may be approximate, playback continues)");
            }
        }

        @Override
        protected void startMasterElement(int id, long contentPosition, long contentSize)
                throws ParserException {
            try {
                super.startMasterElement(id, contentPosition, contentSize);
            } catch (ParserException e) {
                if (!isOrphanCueError(e)) throw e;
                noteSkipped(id);
            }
        }

        @Override
        protected void endMasterElement(int id) throws ParserException {
            try {
                super.endMasterElement(id);
            } catch (ParserException e) {
                if (!isOrphanCueError(e)) throw e;
                noteSkipped(id);
            }
        }

        @Override
        protected void integerElement(int id, long value) throws ParserException {
            try {
                super.integerElement(id, value);
            } catch (ParserException e) {
                if (!isOrphanCueError(e)) throw e;
                noteSkipped(id);
            }
        }
    }
}
