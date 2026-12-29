package com.duffyduck.mxrust;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.SeekParameters;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.mkv.MatroskaExtractor;

import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FFmpegOnlyRenderersFactory;

/**
 * Thumbnail frame grab through the bundled FFmpeg renderer, offscreen.
 *
 * v1.3.9 rewrite after studying VLC Android's ThumbnailsProvider
 * (videolan/vlc-android, GPL — approach learned, no code copied):
 * VLC serializes thumbnail generation behind a single lock and falls
 * back to its native thumbnailer (libvlc) when the system thumbnail
 * fails. We do the same shape with what we already bundle: ONE
 * FFmpeg thumbnail at a time (four concurrent software HEVC players
 * on a 4GB A50 just starve each other and time out), system paths
 * first (in MainActivity), this as the native fallback.
 *
 * Why v1.3.8 still failed: the offscreen player rendered into an
 * ImageReader with ImageFormat.YUV_420_888. NextLib's
 * FfmpegVideoRenderer renders through its native renderToSurface
 * (ANativeWindow), which expects a window format like the playback
 * SurfaceView's RGBX_8888; a YUV_420_888 ImageReader surface can be
 * refused / never receive frames on Samsung's gralloc, so the grab
 * timed out with no frame. Now RGBA_8888 is tried first (same family
 * as playback surface), YUV_420_888 second.
 *
 * Also: start position is passed with setMediaItem(item, seekMs)
 * instead of seekTo() racing prepare(), image conversion runs on its
 * own thread (not the player looper), and the failure reason is
 * recorded in lastError() so the file-info dialog can show it.
 */
final class FfmpegThumb {
    private FfmpegThumb() {}

    /** VLC serializes thumbnailing; so do we (software decode is heavy). */
    private static final Semaphore SERIAL = new Semaphore(1);
    private static volatile String lastError = "not tried";

    static String lastError() { return lastError; }

    static Bitmap grab(Context ctx, Uri uri, long seekMs, int w, int h, long timeoutMs) {
        boolean acquired = false;
        try {
            acquired = SERIAL.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS);
            if (!acquired) {
                lastError = "ffmpeg: queue timeout (another thumbnail busy)";
                return null;
            }
            Bitmap b = grabOnce(ctx, uri, seekMs, w, h,
                    PixelFormat.RGBA_8888, timeoutMs);
            if (b == null) {
                b = grabOnce(ctx, uri, seekMs, w, h,
                        ImageFormat.YUV_420_888, Math.max(3000, timeoutMs / 2));
            }
            if (b != null) lastError = "ffmpeg: ok";
            return b;
        } catch (InterruptedException e) {
            lastError = "ffmpeg: interrupted";
            return null;
        } finally {
            if (acquired) SERIAL.release();
        }
    }

    private static Bitmap grabOnce(Context ctx, Uri uri, long seekMs, int w, int h,
                                   int format, long timeoutMs) {
        HandlerThread playerThread = new HandlerThread("ffmpeg-thumb-player");
        HandlerThread imageThread = new HandlerThread("ffmpeg-thumb-image");
        playerThread.start();
        imageThread.start();
        Handler handler = new Handler(playerThread.getLooper());
        Handler imageHandler = new Handler(imageThread.getLooper());
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Bitmap> result = new AtomicReference<>();
        AtomicReference<ExoPlayer> playerRef = new AtomicReference<>();
        AtomicReference<ImageReader> readerRef = new AtomicReference<>();
        AtomicBoolean rendered = new AtomicBoolean(false);
        String fmtName = format == PixelFormat.RGBA_8888 ? "RGBA" : "YUV";
        handler.post(() -> {
            try {
                ImageReader reader = ImageReader.newInstance(w, h, format, 3);
                readerRef.set(reader);
                reader.setOnImageAvailableListener(r -> {
                    if (result.get() != null) return;
                    Image image = null;
                    try {
                        image = r.acquireLatestImage();
                        if (image == null) return;
                        Bitmap bmp = imageToBitmap(image, format);
                        if (bmp != null) {
                            result.set(bmp);
                            done.countDown();
                        } else {
                            lastError = "ffmpeg " + fmtName + ": frame convert failed";
                        }
                    } catch (Throwable t) {
                        lastError = "ffmpeg " + fmtName + ": " + t;
                        Log.w("MxRust", "ffmpeg thumb image convert failed", t);
                    } finally {
                        if (image != null) image.close();
                    }
                }, imageHandler);
                ExtractorsFactory extractors = new ExtractorsFactory() {
                    private final DefaultExtractorsFactory base =
                            new DefaultExtractorsFactory()
                                    .setConstantBitrateSeekingEnabled(true);
                    @Override public Extractor[] createExtractors() {
                        return replace(base.createExtractors());
                    }
                    @Override public Extractor[] createExtractors(
                            Uri u, java.util.Map<String, java.util.List<String>> headers) {
                        return replace(base.createExtractors(u, headers));
                    }
                    private Extractor[] replace(Extractor[] ex) {
                        for (int i = 0; i < ex.length; i++) {
                            if (ex[i] instanceof MatroskaExtractor) {
                                ex[i] = new TolerantMatroskaExtractor(0);
                            }
                        }
                        return ex;
                    }
                };
                ExoPlayer player = new ExoPlayer.Builder(ctx)
                        .setRenderersFactory(new FFmpegOnlyRenderersFactory(ctx))
                        .setMediaSourceFactory(new DefaultMediaSourceFactory(ctx, extractors))
                        .setLooper(handler.getLooper())
                        .build();
                playerRef.set(player);
                player.setTrackSelectionParameters(new TrackSelectionParameters.Builder(ctx)
                        .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                        .build());
                player.setVolume(0f);
                player.addListener(new Player.Listener() {
                    @Override public void onPlayerError(PlaybackException error) {
                        lastError = "ffmpeg " + fmtName + ": player "
                                + error.getErrorCodeName();
                        Log.w("MxRust", "ffmpeg thumb player error: "
                                + error.getErrorCodeName());
                        done.countDown();
                    }
                    @Override public void onRenderedFirstFrame() {
                        rendered.set(true);
                    }
                });
                // Keyframe seek only: exact seek decodes seconds of
                // software HEVC (--disable-asm build) and times out.
                player.setSeekParameters(SeekParameters.CLOSEST_SYNC);
                player.setVideoSurface(reader.getSurface());
                // Start position with the item: seekTo() before prepare
                // completes races and can land at 0 / never render.
                player.setMediaItem(MediaItem.fromUri(uri), Math.max(0, seekMs));
                player.prepare();
                player.setPlayWhenReady(true);
            } catch (Throwable t) {
                lastError = "ffmpeg " + fmtName + ": setup " + t;
                Log.w("MxRust", "ffmpeg thumb setup failed", t);
                done.countDown();
            }
        });
        boolean finished = false;
        try {
            finished = done.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {}
        if (!finished && result.get() == null) {
            lastError = "ffmpeg " + fmtName + ": timeout, no frame"
                    + (rendered.get() ? " (first frame rendered but ImageReader got nothing)"
                                      : " (no first frame)");
        }
        handler.post(() -> {
            try {
                ExoPlayer p = playerRef.get();
                if (p != null) p.release();
            } catch (Throwable ignored) {}
            try {
                ImageReader r = readerRef.get();
                if (r != null) r.close();
            } catch (Throwable ignored) {}
        });
        playerThread.quitSafely();
        imageThread.quitSafely();
        Bitmap bmp = result.get();
        Log.i("MxRust", "ffmpeg thumb " + fmtName + " seekMs=" + seekMs + " -> "
                + (bmp == null ? "null (" + lastError + ")"
                               : bmp.getWidth() + "x" + bmp.getHeight()));
        return bmp;
    }

    private static Bitmap imageToBitmap(Image image, int format) {
        Image.Plane[] planes = image.getPlanes();
        if (planes == null || planes.length == 0) return null;
        android.graphics.Rect crop = image.getCropRect();
        int w = crop.width(), h = crop.height();
        if (w <= 0 || h <= 0) { w = image.getWidth(); h = image.getHeight(); }
        if (format == PixelFormat.RGBA_8888) {
            // Single plane, 4 bytes/pixel, rowStride may exceed w*4.
            ByteBuffer buf = planes[0].getBuffer();
            int rowStride = planes[0].getRowStride();
            int pixelStride = planes[0].getPixelStride();
            if (pixelStride < 3) return null;
            int[] argb = new int[w * h];
            byte[] row = new byte[rowStride];
            for (int y = 0; y < h; y++) {
                int srcY = crop.top + y;
                if (srcY * rowStride + rowStride > buf.capacity()) break;
                buf.position(srcY * rowStride);
                buf.get(row, 0, Math.min(rowStride, buf.remaining()));
                for (int x = 0; x < w; x++) {
                    int off = (crop.left + x) * pixelStride;
                    if (off + 2 >= row.length) break;
                    int r = row[off] & 0xFF;
                    int g = row[off + 1] & 0xFF;
                    int b = row[off + 2] & 0xFF;
                    argb[y * w + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
            }
            return Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888);
        }
        if (planes.length < 3) return null;
        int[] argb = ThumbYuv.toArgb(
                planes[0].getBuffer(), planes[0].getRowStride(), planes[0].getPixelStride(),
                planes[1].getBuffer(), planes[1].getRowStride(), planes[1].getPixelStride(),
                planes[2].getBuffer(), planes[2].getRowStride(), planes[2].getPixelStride(),
                crop.left, crop.top, w, h, 1);
        return Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888);
    }
}
