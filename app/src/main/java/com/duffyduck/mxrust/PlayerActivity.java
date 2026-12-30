package com.duffyduck.mxrust;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.ShapeDrawable;
import android.graphics.drawable.shapes.OvalShape;
import android.graphics.drawable.shapes.RoundRectShape;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.InputType;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.PixelCopy;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.SeekParameters;
import androidx.media3.common.Format;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.common.text.Cue;
import androidx.media3.common.text.CueGroup;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory;
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FFmpegOnlyRenderersFactory;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.amr.AmrExtractor;
import androidx.media3.extractor.mkv.MatroskaExtractor;
import androidx.media3.extractor.mp3.Mp3Extractor;
import androidx.media3.extractor.mp4.FragmentedMp4Extractor;
import androidx.media3.extractor.mp4.Mp4Extractor;
import androidx.media3.extractor.ts.AdtsExtractor;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Player screen matching the reference photos.
 * Kept: back, title, music-note (decoder), subtitle, HW label, 1X circle,
 * headphones (background), auto-rotate circle, > arrow menu, seekbar,
 * lock, prev/play/next, aspect. Removed: equalizer sliders, camera circle,
 * three-dots menu, PiP button.
 */
public class PlayerActivity extends Activity implements PlaybackHolder.Controller {
    // decoder modes
    static final int DEC_HW = 0, DEC_HW_PLUS = 1, DEC_SW = 2;
    // Internal 4th recovery config: Android software MediaCodec only
    // (FFmpeg extension renderers OFF). Not a user menu entry.
    static final int DEC_ANDROID_SW = 3;
    static final String[] DEC_NAMES = {"HW", "HW+", "SW", "SW"};

    private ExoPlayer player;
    private SurfaceView surface;
    private FrameLayout root;
    private View controls, circleRow, panelLayer, speedPanel;
    private final java.util.List<View> arrowItems = new ArrayList<>();
    private TextView arrowBtn;
    private View lockOverlay;
    private boolean arrowOpen = false;
    private String lastCodecInfo = "";
    private TextView titleView, curTime, durTime, decoderLabel, speedCircle;
    private PlayerIcon playBtn;
    private TextView subtitleView, centerIndicator, sideNumber, twoXLabel;
    private PlayerIcon sideIndicator;
    private View sideBarFill;
    private SeekBar seekBar;
    private View nightOverlay, resumeBar;
    private boolean uiVisible = true, locked = false, nightMode = false;
    private boolean activityResumed = true;
    private boolean backgroundPlay = false, seeking = false;
    private int decoderMode = DEC_HW, repeatMode = Player.REPEAT_MODE_OFF;
    private int aspectMode = 0; // 0 fit, 1 crop/fill, 2 stretch
    private float zoomScale = 1f; // pinch zoom, 1 = aspect-mode size
    private int rotationMode = 0; // 0 auto by type (video landscape / music portrait), 1 landscape lock, 2 portrait lock
    private float speed = 1.0f;
    private int videoW = 16, videoH = 9;
    private PlaylistHolder.Item current;
    private MatroskaClusterIndex clusterIndex;
    private String clusterIndexKey = "";
    private SharedPreferences prefs;
    private final Handler handler = new Handler(Looper.getMainLooper());
    // Automatic recovery ladder on playback error (per file, reset in
    // playIndex). The user's decoder choice is a preference, not a prison:
    // attempts start with it, then try every other config in
    // HW -> HW+ -> SW (FFmpeg first) -> Android-SW order, for each variant:
    //   0 full A/V, 1 full A/V without Matroska seek-for-cues,
    //   2 no text tracks, 3 no audio (muted video), 4 no video (audio only).
    // Only when every attempt fails is the codec-naming dialog shown.
    // Degraded-mode toasts fire only when that attempt actually reaches
    // READY, never alongside the final failure dialog.
    private int attemptIndex = 0;
    private int attemptConfig = DEC_HW;
    private int attemptVariant = 0;
    private int attemptToken = 0;
    private boolean attemptReady = false;
    private boolean degradedToastShown = false;
    private String lastErrorInfo = "";
    private String lastDecoderNames = "";
    private int initialDecoderMode = DEC_HW;

    private List<int[]> buildAttempts() {
        List<Integer> configs = new ArrayList<>();
        configs.add(initialDecoderMode);
        for (int c : new int[]{DEC_HW, DEC_HW_PLUS, DEC_SW, DEC_ANDROID_SW})
            if (!configs.contains(c)) configs.add(c);
        List<int[]> attempts = new ArrayList<>();
        for (int variant = 0; variant <= 4; variant++)
            for (int config : configs) attempts.add(new int[]{config, variant});
        return attempts;
    }

    private void applyAttempt() {
        List<int[]> attempts = buildAttempts();
        int[] a = attempts.get(Math.min(attemptIndex, attempts.size() - 1));
        attemptConfig = a[0];
        attemptVariant = a[1];
        attemptReady = false;
    }

    // subtitles
    static class SubCue { long start, end; String text; }
    private final List<SubCue> extCues = new ArrayList<>();
    private boolean extSubActive = false;
    private long subOffsetMs = 0;
    private String embeddedCueText = "";
    private final Runnable embeddedCueRunnable = () -> showSubtitleText(embeddedCueText);
    private double subSpeedPercent = 100.0;
    private int subMargin = 26, subSize = 21;
    private boolean subBold = true, subBgEnabled = true;
    private int subTextColor = Color.WHITE, subBgColor = 0xB3000000;

    int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        I18n.load(this);
        prefs = getSharedPreferences("mxrust", MODE_PRIVATE);
        // One-time migration (v1.3.7): resume positions saved by older
        // versions can be bogus (e.g. 30:10 saved for a WebM whose
        // timestamps start at 30:00, before timestamp normalization).
        // Clear them once so every file starts clean; new resumes are
        // saved in normalized time.
        if (!prefs.getBoolean("resume_migration_v137", false)) {
            SharedPreferences.Editor mig = prefs.edit();
            int cleared = 0;
            for (String k : prefs.getAll().keySet())
                if (k.startsWith("pos_")) { mig.remove(k); cleared++; }
            mig.putBoolean("resume_migration_v137", true).apply();
            Log.i("MxRust", "resume migration v1.3.7: cleared " + cleared
                    + " old resume positions");
        }
        decoderMode = prefs.getInt("decoder", DEC_HW);
        initialDecoderMode = decoderMode;
        backgroundPlay = prefs.getBoolean("bgplay", false);
        subMargin = prefs.getInt("sub_margin", 26);
        subSize = prefs.getInt("sub_size", 21);
        subBold = prefs.getBoolean("sub_bold", true);
        subBgEnabled = prefs.getBoolean("sub_bg_on", true);
        subTextColor = prefs.getInt("sub_text_color", Color.WHITE);
        subBgColor = prefs.getInt("sub_bg_color", 0xB3000000);
        subOffsetMs = prefs.getLong("sub_offset", 0);
        subSpeedPercent = prefs.getFloat("sub_speed", 100f);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        PlaybackHolder.controller = this;
        buildUi();
        applySubtitleStyle();

        if (PlaylistHolder.items.isEmpty() && getIntent() != null && getIntent().getData() != null) {
            Uri uri = getIntent().getData();
            String type = getIntent().getType();
            boolean audio = type != null && type.startsWith("audio/");
            PlaylistHolder.items = new ArrayList<>();
            PlaylistHolder.items.add(new PlaylistHolder.Item(
                    uri.toString(), uri.getLastPathSegment(), "", 0, 0, 0, audio));
            PlaylistHolder.index = 0;
        }
        // Orient before first frame: video landscape, music portrait
        if (!PlaylistHolder.items.isEmpty()) {
            int idx = Math.min(Math.max(PlaylistHolder.index, 0), PlaylistHolder.items.size() - 1);
            applyAutoOrientation(PlaylistHolder.items.get(idx).audio);
        }
        if (!PlaylistHolder.items.isEmpty()) {
            startPlayback(PlaylistHolder.index, -1);
        }
        handler.post(ticker);
    }

    // ---------------- UI construction ----------------
    private TextView label(String text, float size, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(size);
        t.setTextColor(color);
        return t;
    }

    private TextView circleBtn(String text, float size) {
        TextView t = label(text, size, Color.WHITE);
        t.setGravity(Gravity.CENTER);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(0x8C000000); // dark translucent circle like MX photos
        t.setBackground(d);
        return t;
    }

    /** White MX-style icons drawn by hand (no emoji glyphs). */
    class PlayerIcon extends View {
        static final int BACK = 0, MUSIC = 1, CAPTION = 2, LOCK = 3, PREV = 4,
                PLAY = 5, PAUSE = 6, NEXT = 7, ASPECT = 8, HEADPHONES = 9,
                ROTATE = 10, MOON = 11, REPEAT = 12, CAMERA = 13, SPEAKER = 14,
                SUN = 15, PENCIL = 16, RESET = 17, BGPLAY = 18;
        private int kind;
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        PlayerIcon(int kind) {
            super(PlayerActivity.this);
            this.kind = kind;
            fill.setColor(Color.WHITE);
            fill.setStyle(Paint.Style.FILL);
            stroke.setColor(Color.WHITE);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            stroke.setStrokeJoin(Paint.Join.ROUND);
        }
        void setKind(int k) { kind = k; invalidate(); }
        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            float w = getWidth(), h = getHeight();
            float cx = w / 2f, cy = h / 2f, s = Math.min(w, h) * 0.34f;
            stroke.setStrokeWidth(Math.max(2f, s * 0.16f));
            c.save();
            c.translate(cx, cy);
            Path p = new Path();
            switch (kind) {
                case BACK:
                    p.moveTo(s * 0.7f, -s); p.lineTo(-s * 0.7f, 0); p.lineTo(s * 0.7f, s);
                    c.drawPath(p, stroke);
                    break;
                case MUSIC: // filled eighth note: tilted head, straight stem, curved flag
                    // flag (outer curve down to a point, inner curve back to stem)
                    p.moveTo(s * 0.28f, -s * 1.05f);
                    p.cubicTo(s * 0.85f, -s * 0.95f, s * 1.02f, -s * 0.55f, s * 0.92f, -s * 0.05f);
                    p.cubicTo(s * 0.78f, -s * 0.42f, s * 0.55f, -s * 0.55f, s * 0.28f, -s * 0.48f);
                    p.close(); c.drawPath(p, fill);
                    // stem
                    c.drawRect(s * 0.28f, -s * 1.05f, s * 0.46f, s * 0.68f, fill);
                    // note head, tilted ellipse joined to stem bottom
                    c.save(); c.rotate(-20, -s * 0.08f, s * 0.68f);
                    c.drawOval(-s * 0.63f, s * 0.30f, s * 0.47f, s * 1.06f, fill);
                    c.restore();
                    break;
                case CAPTION: // rounded rect with two lines
                    c.drawRoundRect(-s * 1.25f, -s * 0.8f, s * 1.25f, s * 0.8f, s * 0.25f, s * 0.25f, stroke);
                    c.drawLine(-s * 0.85f, -s * 0.28f, s * 0.85f, -s * 0.28f, stroke);
                    c.drawLine(-s * 0.85f, s * 0.3f, s * 0.35f, s * 0.3f, stroke);
                    break;
                case LOCK:
                    c.drawRoundRect(-s * 0.8f, -s * 0.15f, s * 0.8f, s * 1.0f, s * 0.18f, s * 0.18f, fill);
                    stroke.setStrokeWidth(Math.max(2f, s * 0.2f));
                    c.drawArc(-s * 0.5f, -s * 1.05f, s * 0.5f, s * 0.25f, 180, 180, false, stroke);
                    break;
                case PREV:
                    c.drawRect(-s * 0.95f, -s * 0.85f, -s * 0.62f, s * 0.85f, fill);
                    p.moveTo(s * 0.95f, -s * 0.85f); p.lineTo(-s * 0.35f, 0); p.lineTo(s * 0.95f, s * 0.85f);
                    p.close(); c.drawPath(p, fill);
                    break;
                case NEXT:
                    c.drawRect(s * 0.62f, -s * 0.85f, s * 0.95f, s * 0.85f, fill);
                    p.moveTo(-s * 0.95f, -s * 0.85f); p.lineTo(s * 0.35f, 0); p.lineTo(-s * 0.95f, s * 0.85f);
                    p.close(); c.drawPath(p, fill);
                    break;
                case PLAY:
                    p.moveTo(-s * 0.65f, -s); p.lineTo(s * 0.95f, 0); p.lineTo(-s * 0.65f, s);
                    p.close(); c.drawPath(p, fill);
                    break;
                case PAUSE:
                    c.drawRect(-s * 0.8f, -s * 0.9f, -s * 0.25f, s * 0.9f, fill);
                    c.drawRect(s * 0.25f, -s * 0.9f, s * 0.8f, s * 0.9f, fill);
                    break;
                case ASPECT: // rect with <-> inside
                    c.drawRoundRect(-s * 1.2f, -s * 0.85f, s * 1.2f, s * 0.85f, s * 0.15f, s * 0.15f, stroke);
                    c.drawLine(-s * 0.7f, 0, s * 0.7f, 0, stroke);
                    p.moveTo(-s * 0.7f, 0); p.lineTo(-s * 0.35f, -s * 0.32f);
                    p.moveTo(-s * 0.7f, 0); p.lineTo(-s * 0.35f, s * 0.32f);
                    p.moveTo(s * 0.7f, 0); p.lineTo(s * 0.35f, -s * 0.32f);
                    p.moveTo(s * 0.7f, 0); p.lineTo(s * 0.35f, s * 0.32f);
                    c.drawPath(p, stroke);
                    break;
                case BGPLAY: // play triangle in a rectangle with a small badge:
                    // background play, distinct from headphones/audio
                    c.drawRoundRect(-s * 1.15f, -s * 0.85f, s * 0.85f, s * 0.85f, s * 0.22f, s * 0.22f, stroke);
                    p.moveTo(-s * 0.45f, -s * 0.45f); p.lineTo(s * 0.35f, 0); p.lineTo(-s * 0.45f, s * 0.45f);
                    p.close(); c.drawPath(p, fill);
                    c.drawCircle(s * 0.85f, s * 0.65f, s * 0.38f, fill);
                    break;
                case HEADPHONES:
                    c.drawArc(-s * 0.95f, -s * 0.95f, s * 0.95f, s * 0.75f, 180, 180, false, stroke);
                    c.drawRoundRect(-s * 1.1f, -s * 0.1f, -s * 0.62f, s * 0.95f, s * 0.22f, s * 0.22f, fill);
                    c.drawRoundRect(s * 0.62f, -s * 0.1f, s * 1.1f, s * 0.95f, s * 0.22f, s * 0.22f, fill);
                    break;
                case ROTATE: // upright phone outline inside a circular arrow
                    c.drawRoundRect(-s * 0.42f, -s * 0.72f, s * 0.42f, s * 0.72f, s * 0.16f, s * 0.16f, stroke);
                    c.drawLine(-s * 0.16f, s * 0.48f, s * 0.16f, s * 0.48f, stroke);
                    // near-full circular arrow, gap + arrowhead at top-right
                    c.drawArc(-s * 1.08f, -s * 1.08f, s * 1.08f, s * 1.08f, -35, 290, false, stroke);
                    p.moveTo(s * 1.05f, -s * 0.86f);   // arrow tip (tangent direction)
                    p.lineTo(s * 1.10f, -s * 0.34f);
                    p.lineTo(s * 0.62f, -s * 0.52f);
                    p.close(); c.drawPath(p, fill);
                    break;
                case MOON:
                    p.addCircle(0, 0, s * 0.95f, Path.Direction.CW);
                    Path cut = new Path();
                    cut.addCircle(s * 0.45f, -s * 0.3f, s * 0.8f, Path.Direction.CW);
                    p.op(cut, Path.Op.DIFFERENCE);
                    c.drawPath(p, fill);
                    break;
                case REPEAT: // two arrows forming a cycle
                    c.drawArc(-s * 0.95f, -s * 0.7f, s * 0.95f, s * 0.7f, 200, 140, false, stroke);
                    c.drawArc(-s * 0.95f, -s * 0.7f, s * 0.95f, s * 0.7f, 20, 140, false, stroke);
                    p.moveTo(s * 0.95f, -s * 0.05f); p.lineTo(s * 0.45f, -s * 0.35f); p.lineTo(s * 1.05f, -s * 0.55f);
                    p.close(); c.drawPath(p, fill);
                    p.reset();
                    p.moveTo(-s * 0.95f, s * 0.05f); p.lineTo(-s * 0.45f, s * 0.35f); p.lineTo(-s * 1.05f, s * 0.55f);
                    p.close(); c.drawPath(p, fill);
                    break;
                case CAMERA:
                    c.drawRoundRect(-s * 1.1f, -s * 0.7f, s * 1.1f, s * 0.85f, s * 0.2f, s * 0.2f, stroke);
                    c.drawCircle(0, s * 0.08f, s * 0.42f, stroke);
                    p.moveTo(-s * 0.4f, -s * 0.7f); p.lineTo(-s * 0.25f, -s * 1.0f);
                    p.lineTo(s * 0.25f, -s * 1.0f); p.lineTo(s * 0.4f, -s * 0.7f);
                    c.drawPath(p, stroke);
                    break;
                case SPEAKER:
                    p.moveTo(-s * 1.0f, -s * 0.35f); p.lineTo(-s * 0.45f, -s * 0.35f);
                    p.lineTo(s * 0.25f, -s * 0.95f); p.lineTo(s * 0.25f, s * 0.95f);
                    p.lineTo(-s * 0.45f, s * 0.35f); p.lineTo(-s * 1.0f, s * 0.35f);
                    p.close(); c.drawPath(p, fill);
                    c.drawArc(s * 0.1f, -s * 0.65f, s * 1.15f, s * 0.65f, -55, 110, false, stroke);
                    break;
                case SUN:
                    c.drawCircle(0, 0, s * 0.45f, fill);
                    for (int i = 0; i < 8; i++) {
                        double a = i * Math.PI / 4;
                        c.drawLine((float) (Math.cos(a) * s * 0.68f), (float) (Math.sin(a) * s * 0.68f),
                                (float) (Math.cos(a) * s * 1.0f), (float) (Math.sin(a) * s * 1.0f), stroke);
                    }
                    break;
                case PENCIL:
                    p.moveTo(-s * 0.9f, s * 0.9f); p.lineTo(-s * 0.6f, s * 0.3f);
                    p.lineTo(s * 0.55f, -s * 0.85f); p.lineTo(s * 0.9f, -s * 0.5f);
                    p.lineTo(-s * 0.25f, s * 0.65f); p.close();
                    c.drawPath(p, fill);
                    break;
                case RESET: // circular arrow with x, like photo
                    c.drawArc(-s * 0.85f, -s * 0.85f, s * 0.85f, s * 0.85f, -30, 300, false, stroke);
                    p.moveTo(s * 0.35f, -s * 1.15f); p.lineTo(s * 0.95f, -s * 0.72f); p.lineTo(s * 0.3f, -s * 0.42f);
                    p.close(); c.drawPath(p, fill);
                    float x = s * 0.28f;
                    c.drawLine(-x, -x, x, x, stroke);
                    c.drawLine(-x, x, x, -x, stroke);
                    break;
            }
            c.restore();
        }
    }

    private FrameLayout circleIconBtn(int kind) {
        FrameLayout f = new FrameLayout(this);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(0x8C000000);
        f.setBackground(d);
        PlayerIcon icon = new PlayerIcon(kind);
        int pad = dp(13);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, -1);
        lp.setMargins(pad, pad, pad, pad);
        f.addView(icon, lp);
        return f;
    }

    /** MX seekbar: thin grey track, blue thumb; optional blue progress fill. */
    private void styleSeekBar(SeekBar sb, boolean blueProgress, boolean whiteThumb) {
        float r = dp(2);
        RoundRectShape trackShape = new RoundRectShape(
                new float[]{r, r, r, r, r, r, r, r}, null, null);
        ShapeDrawable bg = new ShapeDrawable(trackShape);
        bg.getPaint().setColor(0x66FFFFFF);
        bg.setIntrinsicHeight(dp(3));
        ShapeDrawable prog = new ShapeDrawable(trackShape);
        prog.getPaint().setColor(blueProgress ? 0xFF2196F3 : 0x66FFFFFF);
        prog.setIntrinsicHeight(dp(3));
        ClipDrawable clip = new ClipDrawable(prog, Gravity.LEFT, ClipDrawable.HORIZONTAL);
        LayerDrawable layers = new LayerDrawable(new android.graphics.drawable.Drawable[]{bg, clip});
        layers.setId(0, android.R.id.background);
        layers.setId(1, android.R.id.progress);
        sb.setProgressDrawable(layers);
        ShapeDrawable thumb = new ShapeDrawable(new OvalShape());
        thumb.getPaint().setColor(whiteThumb ? Color.WHITE : 0xFF2196F3);
        int ts = dp(whiteThumb ? 16 : 15);
        thumb.setIntrinsicWidth(ts);
        thumb.setIntrinsicHeight(ts);
        sb.setThumb(thumb);
        sb.setSplitTrack(false);
        sb.setPadding(dp(8), 0, dp(8), 0);
    }

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);

        surface = new SurfaceView(this);
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(-1, -1);
        sp.gravity = Gravity.CENTER;
        root.addView(surface, sp);

        nightOverlay = new View(this);
        nightOverlay.setBackgroundColor(0x66000000);
        nightOverlay.setVisibility(View.GONE);
        root.addView(nightOverlay, new FrameLayout.LayoutParams(-1, -1));

        // subtitle text (long-press drag up/down)
        subtitleView = label("", subSize, Color.WHITE);
        subtitleView.setGravity(Gravity.CENTER);
        subtitleView.setPadding(dp(8), dp(2), dp(8), dp(2));
        subtitleView.setVisibility(View.GONE);
        FrameLayout.LayoutParams subP = new FrameLayout.LayoutParams(-2, -2);
        subP.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        subP.bottomMargin = dp(40 + subMargin * 2);
        root.addView(subtitleView, subP);
        subtitleView.setOnTouchListener(subtitleTouch);

        // gesture layer
        View gesture = new View(this);
        gesture.setOnTouchListener(gestureTouch);
        root.addView(gesture, new FrameLayout.LayoutParams(-1, -1));

        // 2.0X label at top (like photo)
        twoXLabel = label("▶▶ 2.0X Speed Playing", 17, Color.WHITE);
        twoXLabel.setShadowLayer(6, 0, 2, Color.BLACK);
        twoXLabel.setVisibility(View.GONE);
        FrameLayout.LayoutParams txp = new FrameLayout.LayoutParams(-2, -2);
        txp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        txp.topMargin = dp(44);
        root.addView(twoXLabel, txp);

        // center indicator (seek / subtitle move)
        centerIndicator = label("", 42, Color.WHITE);
        centerIndicator.setTypeface(Typeface.DEFAULT_BOLD);
        centerIndicator.setShadowLayer(8, 0, 2, Color.BLACK);
        centerIndicator.setVisibility(View.GONE);
        FrameLayout.LayoutParams cip = new FrameLayout.LayoutParams(-2, -2);
        cip.gravity = Gravity.CENTER;
        root.addView(centerIndicator, cip);

        buildSideIndicator();
        buildControls();
        buildResumeBar();

        panelLayer = new FrameLayout(this);
        panelLayer.setVisibility(View.GONE);
        root.addView(panelLayer, new FrameLayout.LayoutParams(-1, -1));

        // Lock overlay: ONLY this small lock at top-left shows while locked.
        FrameLayout lockWrap = new FrameLayout(this);
        PlayerIcon lockIcon = new PlayerIcon(PlayerIcon.LOCK);
        FrameLayout.LayoutParams lip = new FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER);
        lockWrap.addView(lockIcon, lip);
        lockWrap.setOnClickListener(v -> unlockPlayer());
        lockWrap.setVisibility(View.GONE);
        FrameLayout.LayoutParams lwp = new FrameLayout.LayoutParams(dp(52), dp(52), Gravity.TOP | Gravity.LEFT);
        lwp.topMargin = dp(10); lwp.leftMargin = dp(10);
        root.addView(lockWrap, lwp);
        lockOverlay = lockWrap;

        setContentView(root);
        enterImmersive();
    }

    private void buildSideIndicator() {
        // Edge pill like photos: number at top, thin track with blue fill,
        // speaker/sun icon at the bottom. Volume left, brightness right.
        FrameLayout wrap = new FrameLayout(this);
        wrap.setBackground(MainActivity.rounded(0x99000000, dp(24)));
        sideNumber = label("", 15, Color.WHITE);
        sideNumber.setTypeface(Typeface.DEFAULT_BOLD);
        sideNumber.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams snp = new FrameLayout.LayoutParams(-1, dp(30));
        snp.gravity = Gravity.TOP;
        snp.topMargin = dp(8);
        wrap.addView(sideNumber, snp);

        FrameLayout barBg = new FrameLayout(this);
        barBg.setBackground(MainActivity.rounded(0x55FFFFFF, dp(3)));
        FrameLayout.LayoutParams bbp = new FrameLayout.LayoutParams(dp(4), dp(150));
        bbp.gravity = Gravity.CENTER_HORIZONTAL;
        bbp.topMargin = dp(44);
        wrap.addView(barBg, bbp);
        sideBarFill = new View(this);
        sideBarFill.setBackground(MainActivity.rounded(0xFF2196F3, dp(3)));
        FrameLayout.LayoutParams fpp = new FrameLayout.LayoutParams(dp(4), dp(75));
        fpp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        barBg.addView(sideBarFill, fpp);
        barBg.setTag("bar");
        wrap.setTag(barBg);

        sideIndicator = new PlayerIcon(PlayerIcon.SPEAKER);
        FrameLayout.LayoutParams ip = new FrameLayout.LayoutParams(dp(26), dp(26));
        ip.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        ip.bottomMargin = dp(10);
        wrap.addView(sideIndicator, ip);

        wrap.setVisibility(View.GONE);
        FrameLayout.LayoutParams wp = new FrameLayout.LayoutParams(dp(48), dp(240));
        wp.gravity = Gravity.CENTER_VERTICAL | Gravity.LEFT;
        wp.leftMargin = dp(6);
        root.addView(wrap, wp);
        sideWrap = wrap;
    }
    private FrameLayout sideWrap;

    private void buildControls() {
        FrameLayout c = new FrameLayout(this);
        controls = c;

        // top bar: back, title, music, subtitle, HW label (no three dots)
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(10), dp(12), dp(16), dp(6));
        PlayerIcon back = new PlayerIcon(PlayerIcon.BACK);
        back.setPadding(dp(4), dp(4), dp(4), dp(4));
        back.setOnClickListener(v -> finish());
        top.addView(back, new LinearLayout.LayoutParams(dp(36), dp(36)));
        titleView = label("", 16, Color.WHITE);
        titleView.setShadowLayer(6, 0, 1, Color.BLACK);
        titleView.setMaxLines(1);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        top.addView(titleView, new LinearLayout.LayoutParams(0, -2, 1));
        PlayerIcon music = new PlayerIcon(PlayerIcon.MUSIC);
        music.setOnClickListener(v -> showDecoderMenu());
        LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(dp(34), dp(34));
        mp.leftMargin = dp(10);
        top.addView(music, mp);
        PlayerIcon sub = new PlayerIcon(PlayerIcon.CAPTION);
        sub.setOnClickListener(v -> showSubtitleMenu());
        LinearLayout.LayoutParams subp = new LinearLayout.LayoutParams(dp(38), dp(34));
        subp.leftMargin = dp(14);
        top.addView(sub, subp);
        decoderLabel = label(DEC_NAMES[decoderMode], 15, Color.WHITE);
        decoderLabel.setShadowLayer(6, 0, 1, Color.BLACK);
        decoderLabel.setPadding(dp(14), 0, 0, 0);
        decoderLabel.setOnClickListener(v -> showDecoderMenu());
        top.addView(decoderLabel);
        c.addView(top, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        // One single horizontal line: 1X, auto-rotate, > toggle, then the
        // arrow-menu items inline on the SAME line when open (scrollable
        // if it does not fit, e.g. portrait). No second row below.
        circleRow = buildMenuRow();
        FrameLayout.LayoutParams crp = new FrameLayout.LayoutParams(-1, -2);
        crp.gravity = Gravity.TOP | Gravity.LEFT;
        crp.topMargin = dp(58);
        c.addView(circleRow, crp);

        // bottom: times + seekbar
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setPadding(dp(14), 0, dp(14), dp(4));
        LinearLayout seekRow = new LinearLayout(this);
        seekRow.setGravity(Gravity.CENTER_VERTICAL);
        curTime = label("0:00", 12, Color.WHITE);
        durTime = label("0:00", 12, Color.WHITE);
        seekBar = new SeekBar(this);
        seekBar.setMax(1000);
        styleSeekBar(seekBar, true, false); // thin track, blue played fill + blue thumb like MX
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                if (fromUser && player != null && player.getDuration() > 0) {
                    curTime.setText(RustCore.formatTimeSafe(player.getDuration() * p / 1000));
                }
            }
            public void onStartTrackingTouch(SeekBar sb) { seeking = true; }
            public void onStopTrackingTouch(SeekBar sb) {
                seeking = false;
                if (player != null && player.getDuration() > 0)
                    player.seekTo(player.getDuration() * sb.getProgress() / 1000);
                scheduleHide();
            }
        });
        seekRow.addView(curTime);
        seekRow.addView(seekBar, new LinearLayout.LayoutParams(0, -2, 1));
        seekRow.addView(durTime);
        bottom.addView(seekRow);

        // bottom buttons: lock | prev play next | aspect (no PiP)
        FrameLayout btnRow = new FrameLayout(this);
        PlayerIcon lock = new PlayerIcon(PlayerIcon.LOCK);
        lock.setOnClickListener(v -> lockPlayer());
        btnRow.addView(lock, new FrameLayout.LayoutParams(dp(30), dp(30), Gravity.LEFT | Gravity.CENTER_VERTICAL));

        LinearLayout center = new LinearLayout(this);
        center.setGravity(Gravity.CENTER);
        PlayerIcon prev = new PlayerIcon(PlayerIcon.PREV);
        prev.setOnClickListener(v -> playIndex(PlaylistHolder.index - 1));
        playBtn = new PlayerIcon(PlayerIcon.PLAY);
        playBtn.setOnClickListener(v -> togglePlay());
        PlayerIcon next = new PlayerIcon(PlayerIcon.NEXT);
        next.setOnClickListener(v -> playIndex(PlaylistHolder.index + 1));
        LinearLayout.LayoutParams pp2 = new LinearLayout.LayoutParams(dp(34), dp(34));
        pp2.rightMargin = dp(34);
        center.addView(prev, pp2);
        center.addView(playBtn, new LinearLayout.LayoutParams(dp(44), dp(44)));
        LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(dp(34), dp(34));
        np.leftMargin = dp(34);
        center.addView(next, np);
        btnRow.addView(center, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

        PlayerIcon aspect = new PlayerIcon(PlayerIcon.ASPECT);
        aspect.setOnClickListener(v -> {
            aspectMode = (aspectMode + 1) % 3;
            zoomScale = 1f; // aspect button also resets pinch zoom
            layoutSurface();
            Toast.makeText(this, aspectMode == 0 ? I18n.t("اندازه اصلی", "Original size", "Исходный размер", "الحجم الأصلي") : aspectMode == 1 ? I18n.t("پر کردن صفحه", "Fill screen", "Заполнить экран", "ملء الشاشة") : I18n.t("کشیده", "Stretched", "Растянуто", "ممدود"), Toast.LENGTH_SHORT).show();
        });
        btnRow.addView(aspect, new FrameLayout.LayoutParams(dp(36), dp(30), Gravity.RIGHT | Gravity.CENTER_VERTICAL));
        bottom.addView(btnRow);

        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(-1, -2);
        bp.gravity = Gravity.BOTTOM;
        c.addView(bottom, bp);

        root.addView(c, new FrameLayout.LayoutParams(-1, -1));
    }

    /**
     * Single horizontal menu line (scrollable): speed 1X, screen rotation,
     * then the arrow-menu items inline on the same line (night mode,
     * repeat cycle, screenshot, background play), and the > / < toggle
     * LAST at the end of the row (right end in LTR, mirrored in RTL) as
     * the user asked. Speed and rotation are already in the line, so
     * they are not duplicated; there is no duplicate headphone icon
     * (background play has its own play-in-rectangle icon). Labels are
     * full, never truncated.
     */
    private View buildMenuRow() {
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.TOP);
        row.setLayoutDirection(I18n.layoutDirection());
        row.setPadding(dp(16), 0, dp(16), 0);
        speedCircle = circleBtn("1X", 15);
        speedCircle.setOnClickListener(v -> showSpeedPanel());
        row.addView(speedCircle, new LinearLayout.LayoutParams(dp(52), dp(52)));
        FrameLayout rotate = circleIconBtn(PlayerIcon.ROTATE);
        rotate.setOnClickListener(v -> cycleRotation());
        LinearLayout.LayoutParams rp2 = new LinearLayout.LayoutParams(dp(52), dp(52));
        rp2.setMarginStart(dp(14));
        row.addView(rotate, rp2);
        arrowItems.clear();
        addArrowItem(row, PlayerIcon.MOON, I18n.t("حالت شب", "Night mode", "Ночной режим", "الوضع الليلي"), v -> {
            nightMode = !nightMode;
            nightOverlay.setVisibility(nightMode ? View.VISIBLE : View.GONE);
            Toast.makeText(this, nightMode ? I18n.t("حالت شب روشن", "Night mode on", "Ночной режим включён", "الوضع الليلي يعمل") : I18n.t("حالت شب خاموش", "Night mode off", "Ночной режим выключен", "الوضع الليلي متوقف"), Toast.LENGTH_SHORT).show();
        });
        addArrowItem(row, PlayerIcon.REPEAT, I18n.t("چرخه تکرار", "Repeat cycle", "Режим повтора", "دورة التكرار"), v -> cycleRepeat());
        addArrowItem(row, PlayerIcon.CAMERA, I18n.t("اسکرین‌شات", "Screenshot", "Скриншот", "لقطة شاشة"), v -> takeScreenshot());
        addArrowItem(row, PlayerIcon.BGPLAY, I18n.t("پخش در پس‌زمینه", "Background play", "Фоновое воспроизведение", "التشغيل في الخلفية"), v -> toggleBackgroundPlay());
        // Arrow toggle at the END of the row, after the last icon.
        arrowBtn = circleBtn(I18n.isRtl() ? "‹" : "›", 26);
        arrowBtn.setOnClickListener(v -> {
            setArrowOpen(!arrowOpen); // opens items to its start side, flips, tap again closes
            scheduleHide();
        });
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(dp(40), dp(40));
        ap.setMarginStart(dp(14));
        ap.topMargin = dp(6);
        row.addView(arrowBtn, ap);
        scroll.addView(row);
        return scroll;
    }

    private void addArrowItem(LinearLayout row, int iconKind, String text,
            View.OnClickListener click) {
        LinearLayout item = new LinearLayout(this);
        item.setOrientation(LinearLayout.VERTICAL);
        item.setGravity(Gravity.CENTER_HORIZONTAL);
        // Fixed wide cell so full labels (Screenshot / Background play /
        // Screen rotation in every language) fit on up to two lines
        // without truncation.
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(88), -2);
        ip.setMarginStart(dp(6));
        FrameLayout circle = circleIconBtn(iconKind);
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(dp(52), dp(52));
        cp.gravity = Gravity.CENTER_HORIZONTAL;
        item.addView(circle, cp);
        TextView t = label(text, 11, Color.WHITE);
        t.setGravity(Gravity.CENTER);
        t.setMaxLines(2);
        t.setEllipsize(null);
        t.setShadowLayer(6, 0, 1, Color.BLACK);
        item.addView(t, new LinearLayout.LayoutParams(-1, -2));
        item.setOnClickListener(click);
        item.setVisibility(View.GONE);
        arrowItems.add(item);
        row.addView(item, ip);
    }

    /** Toggle the inline arrow menu; arrow flips > (closed) / < (open). */
    private void setArrowOpen(boolean open) {
        arrowOpen = open;
        for (View item : arrowItems)
            item.setVisibility(open ? View.VISIBLE : View.GONE);
        if (arrowBtn != null)
            arrowBtn.setText(I18n.isRtl() ? (open ? "›" : "‹") : (open ? "‹" : "›"));
    }


    private void buildResumeBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(16), dp(10), dp(16), dp(10));
        bar.setBackground(MainActivity.rounded(0xCC000000, dp(24)));
        bar.setLayoutDirection(I18n.layoutDirection());
        TextView x = label("✕", 18, Color.WHITE);
        x.setPadding(dp(8), 0, dp(8), 0);
        x.setOnClickListener(v -> resumeBar.setVisibility(View.GONE));
        bar.addView(x);
        TextView msg = label(I18n.t("ادامه از جایی که شما متوقف کرده‌اید", "Resume from where you left off", "Продолжить с места остановки", "المتابعة من حيث توقفت"), 15, Color.WHITE);
        bar.addView(msg);
        TextView restart = label(I18n.t("شروع دوباره", "Restart", "Сначала", "البدء من جديد"), 15, 0xFF64B5F6);
        restart.setPadding(dp(14), 0, dp(4), 0);
        restart.setOnClickListener(v -> {
            Log.i("MxRust", "restart tapped: seek to 0, clearing stored resume");
            clearResume(current);
            if (player != null) player.seekTo(0);
            resumeBar.setVisibility(View.GONE);
        });
        bar.addView(restart);
        bar.setVisibility(View.GONE);
        resumeBar = bar;
        FrameLayout.LayoutParams rp = new FrameLayout.LayoutParams(-2, -2);
        rp.gravity = Gravity.BOTTOM | Gravity.LEFT;
        // Well above the seek bar + time labels + bottom buttons
        // (~90dp tall) so it never overlaps the progress slider.
        rp.bottomMargin = dp(112);
        rp.leftMargin = dp(14);
        rp.rightMargin = dp(14);
        root.addView(bar, rp);
    }

    // ---------------- playback engine ----------------
    private MediaCodecSelector codecSelector(final int mode) {
        return (mimeType, requiresSecure, requiresTunneling) -> {
            List<MediaCodecInfo> all = MediaCodecSelector.DEFAULT
                    .getDecoderInfos(mimeType, requiresSecure, requiresTunneling);
            if (mode == DEC_HW_PLUS) return all; // hardware first, full fallback chain
            List<MediaCodecInfo> filtered = new ArrayList<>();
            for (MediaCodecInfo info : all) {
                boolean software = info.name.startsWith("c2.android")
                        || info.name.startsWith("OMX.google");
                if ((mode == DEC_SW || mode == DEC_ANDROID_SW) && software) filtered.add(info);
                if (mode == DEC_HW && !software) filtered.add(info);
            }
            // HW: hardware only if present, else fall back to whatever exists.
            // SW: software only if present, else fall back (reported to user).
            return filtered.isEmpty() ? all : filtered;
        };
    }

    /**
     * Tolerant extractor setup: every container extractor Media3 ships
     * (Matroska, MP4/fMP4, TS/PS, AVI, FLV, Ogg, MP3, FLAC, WAV, AMR, ADTS,
     * AC3/AC4) selected by content sniffing, not by file extension or MIME,
     * so a misnamed file still opens. Workaround flags mirror what tolerant
     * players (MX Player/FFmpeg) accept silently: broken edit lists, bad
     * tfdt boxes, missing indexes (constant-bitrate seeking).
     */
    private ExtractorsFactory tolerantExtractorsFactory() {
        DefaultExtractorsFactory factory = new DefaultExtractorsFactory()
                .setConstantBitrateSeekingEnabled(true)
                .setMp4ExtractorFlags(Mp4Extractor.FLAG_WORKAROUND_IGNORE_EDIT_LISTS)
                .setFragmentedMp4ExtractorFlags(
                        FragmentedMp4Extractor.FLAG_WORKAROUND_IGNORE_EDIT_LISTS
                                | FragmentedMp4Extractor.FLAG_WORKAROUND_IGNORE_TFDT_BOX
                                | FragmentedMp4Extractor.FLAG_MERGE_FRAGMENTED_SIDX)
                .setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING
                        | Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)
                .setAdtsExtractorFlags(AdtsExtractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING)
                .setAmrExtractorFlags(AmrExtractor.FLAG_ENABLE_CONSTANT_BITRATE_SEEKING
                        | AmrExtractor.FLAG_ENABLE_INDEX_SEEKING);
        final int matroskaFlags = attemptVariant == 1
                ? MatroskaExtractor.FLAG_DISABLE_SEEK_FOR_CUES : 0;
        if (attemptVariant == 1) {
            // Retry without seeking to the Cues element: files with a broken
            // SeekHead/Cues (common in re-muxed MKVs) then parse linearly
            // instead of failing with PARSING_CONTAINER_MALFORMED.
            factory.setMatroskaExtractorFlags(matroskaFlags);
        }
        // Always use the tolerant Matroska extractor: a malformed Cues
        // element (orphan CueTime/CueClusterPosition, e.g. long WebM
        // recordings) must not make the whole file unplayable; orphan cue
        // elements are skipped and seeking falls back to the partial cue
        // index or unseekable. All other extractors stay stock.
        return new ExtractorsFactory() {
            @Override public Extractor[] createExtractors() {
                return replace(factory.createExtractors());
            }
            @Override public Extractor[] createExtractors(
                    Uri uri, java.util.Map<String, java.util.List<String>> headers) {
                return replace(factory.createExtractors(uri, headers));
            }
            private Extractor[] replace(Extractor[] extractors) {
                for (int i = 0; i < extractors.length; i++) {
                    if (extractors[i] instanceof MatroskaExtractor) {
                        extractors[i] = new TolerantMatroskaExtractor(matroskaFlags, clusterIndex);
                    }
                }
                return extractors;
            }
        };
    }

    private ExoPlayer buildPlayer() {
        // NextLib FFmpeg extension renderers (software audio DTS/AC3/E-AC3/
        // TrueHD/FLAC/Opus/Vorbis + software video H.264/Hi10P, HEVC/Main10,
        // VP8/VP9, MPEG-2). HW/HW+: MediaCodec first, FFmpeg only as fallback
        // for codecs the chip cannot decode. SW: FFmpeg preferred.
        // Extension (FFmpeg) renderer priority per recovery config:
        // SW = FFmpeg preferred; HW/HW+ = FFmpeg only when the platform
        // renderer cannot handle the format (e.g. VP9 Profile 2 / HEVC
        // Main10 the chip rejects); Android-SW = FFmpeg off entirely.
        // SW config uses FFmpegOnlyRenderersFactory: no MediaCodec video/
        // audio renderer exists at all, so FFmpeg (libvpx-vp9 etc.) is
        // guaranteed to actually attempt the decode instead of a platform
        // decoder claiming the format and failing without renderer switch.
        // HW/HW+ keep MediaCodec first, FFmpeg as capability fallback;
        // Android-SW is platform software codecs with FFmpeg off.
        DefaultRenderersFactory factory = attemptConfig == DEC_SW
                ? new FFmpegOnlyRenderersFactory(this)
                : new NextRenderersFactory(this)
                        .setMediaCodecSelector(codecSelector(attemptConfig))
                        .setEnableDecoderFallback(true)
                        .setExtensionRendererMode(attemptConfig == DEC_ANDROID_SW
                                ? DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
                                : DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON);
        // small buffers = low RAM, fast start even on 5-15h files (index seek, no full scan)
        // Music gets a much deeper buffer: switching apps / Samsung
        // background throttling must not starve the audio sink into a
        // short underrun pause. Video keeps the small fast-start buffer.
        boolean music = current != null && current.audio;
        // RAM-tuned but speed-first: local files re-read fast, so a
        // 12s video window keeps seek/start instant while capping the
        // sample buffer at 8MB (was 12MB/20s). Music keeps a deeper
        // window against background throttling, capped at 8MB too.
        DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(music ? 20000 : 3000, music ? 40000 : 12000,
                        700, music ? 2000 : 1200)
                .setTargetBufferBytes(8 * 1024 * 1024)
                .setBackBuffer(0, false)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build();
        ExoPlayer p = new ExoPlayer.Builder(this)
                // Proper media/music audio attributes + audio-focus
                // handling: without requesting focus, another app taking
                // focus on app-switch could duck/pause our track. With it,
                // transient-can-duck ducks, real interruptions (call,
                // another player) pause and resume per platform rules.
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(music ? C.AUDIO_CONTENT_TYPE_MUSIC
                                : C.AUDIO_CONTENT_TYPE_MOVIE)
                        .build(), true)
                .setRenderersFactory(factory)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(this, tolerantExtractorsFactory()))
                .setLoadControl(loadControl)
                .setSeekParameters(attemptVariant == 1 ? SeekParameters.DEFAULT : SeekParameters.CLOSEST_SYNC)
                .setHandleAudioBecomingNoisy(true)
                .build();
        p.setWakeMode(C.WAKE_MODE_LOCAL);
        p.setRepeatMode(repeatMode);
        p.setPlaybackSpeed(speed);
        if (current == null || !current.audio) p.setVideoSurfaceView(surface);
        TrackSelectionParameters.Builder trackParams = new TrackSelectionParameters.Builder(this)
                .setPreferredTextLanguage("fa")
                .setPreferredAudioLanguage("fa");
        // Recovery stages: drop track types that may be breaking the file
        // instead of failing the whole playback (video keeps playing).
        if (attemptVariant >= 2) trackParams.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true);
        if (attemptVariant == 3) trackParams.setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true);
        if (attemptVariant == 4) trackParams.setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true);
        p.setTrackSelectionParameters(trackParams.build());
        p.addAnalyticsListener(new AnalyticsListener() {
            @Override public void onVideoDecoderInitialized(EventTime eventTime,
                    String decoderName, long initializationDurationMs, long initializationDurationMs2) {
                lastDecoderNames = "video=" + decoderName;
                Log.i("MxRust", "video decoder initialized: " + decoderName
                        + " config=" + attemptConfig + " variant=" + attemptVariant);
            }
            @Override public void onAudioDecoderInitialized(EventTime eventTime,
                    String decoderName, long initializationDurationMs, long initializationDurationMs2) {
                lastDecoderNames += (lastDecoderNames.isEmpty() ? "" : " ")
                        + "audio=" + decoderName;
                Log.i("MxRust", "audio decoder initialized: " + decoderName
                        + " config=" + attemptConfig + " variant=" + attemptVariant);
            }
            @Override public void onVideoCodecError(EventTime eventTime, Exception error) {
                Log.e("MxRust", "video codec error config=" + attemptConfig, error);
            }
            @Override public void onAudioCodecError(EventTime eventTime, Exception error) {
                Log.e("MxRust", "audio codec error config=" + attemptConfig, error);
            }
        });
        p.addListener(new Player.Listener() {
            @Override public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_READY && !attemptReady) {
                    attemptReady = true;
                    if (!degradedToastShown && attemptVariant == 3) {
                        degradedToastShown = true;
                        Toast.makeText(PlayerActivity.this,
                                I18n.t("صدای این فایل پخش نشد؛ ویدیو بدون صدا ادامه دارد", "Audio could not be played; video continues muted", "Аудио не воспроизводится; видео продолжается без звука", "تعذر تشغيل الصوت؛ يستمر الفيديو بدون صوت"), Toast.LENGTH_LONG).show();
                    } else if (!degradedToastShown && attemptVariant == 4) {
                        degradedToastShown = true;
                        Toast.makeText(PlayerActivity.this,
                                I18n.t("تصویر این فایل پخش نشد؛ فقط صدا پخش می‌شود", "Video could not be played; audio only", "Видео не воспроизводится; только аудио", "تعذر تشغيل الفيديو؛ الصوت فقط"), Toast.LENGTH_LONG).show();
                    }
                }
                if (state == Player.STATE_ENDED && repeatMode == Player.REPEAT_MODE_OFF) {
                    clearResume(current);
                    if (PlaylistHolder.index + 1 < PlaylistHolder.items.size())
                        playIndex(PlaylistHolder.index + 1);
                    else stopBgService(); // queue ended: service stops cleanly
                }
                updatePlayBtn();
            }
            @Override public void onIsPlayingChanged(boolean isPlaying) { updatePlayBtn(); updateBgService(); }
            @Override public void onTracksChanged(Tracks tracks) {
                String info = describeTracks(tracks);
                if (!info.isEmpty()) {
                    lastCodecInfo = info;
                    Log.i("MxRust", "tracks: " + info.replace('\n', ' '));
                }
            }
            @Override public void onVideoSizeChanged(VideoSize vs) {
                if (vs.width > 0 && vs.height > 0) {
                    videoW = vs.width; videoH = vs.height;
                    layoutSurface();
                }
            }
            @Override public void onCues(CueGroup cueGroup) {
                if (extSubActive) return; // external subtitle rendered by us
                StringBuilder sb = new StringBuilder();
                for (Cue cue : cueGroup.cues) {
                    if (cue.text != null) {
                        if (sb.length() > 0) sb.append('\n');
                        sb.append(SubtitleCleaner.clean(cue.text.toString()));
                    }
                }
                // Embedded cues honour sync offset (delay); negative
                // offset cannot show cues before they arrive.
                String text = sb.toString();
                handler.removeCallbacks(embeddedCueRunnable);
                if (subOffsetMs > 0 && !text.isEmpty()) {
                    embeddedCueText = text;
                    handler.postDelayed(embeddedCueRunnable, subOffsetMs);
                } else {
                    showSubtitleText(text);
                }
            }
            @Override public void onPlayerError(PlaybackException error) {
                Log.e("MxRust", "playback error attempt=" + attemptIndex
                        + " config=" + DEC_NAMES[attemptConfig] + "(" + attemptConfig + ")"
                        + " variant=" + attemptVariant
                        + " code=" + error.getErrorCodeName()
                        + " uri=" + (current != null ? current.uri : "?"), error);
                lastErrorInfo = describeError(error);
                int code = error.errorCode;
                // Container parse error: decoder config cannot help,
                // jump straight to the no-cues-seek variant.
                if ((code == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
                        || code == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED)
                        && attemptVariant == 0) {
                    java.util.List<int[]> at = buildAttempts();
                    for (int i = attemptIndex + 1; i < at.size(); i++) {
                        if (at.get(i)[1] == 1) { attemptIndex = i - 1; break; }
                    }
                }
                boolean unrecoverable = code == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND
                        || code == PlaybackException.ERROR_CODE_IO_NO_PERMISSION;
                if (unrecoverable || !advanceAttempt()) showCodecErrorDialog(error);
            }
        });
        return p;
    }



    /** Move to the next recovery attempt, preserving position.
     *  Returns false when the ladder is exhausted. */
    private boolean advanceAttempt() {
        List<int[]> attempts = buildAttempts();
        if (attemptIndex + 1 >= attempts.size()) return false;
        // If this attempt never became READY, a bad resume/seek position
        // may be poisoning every retry: restart from the intended start
        // (0), never escalate forward. Mid-playback failures keep their
        // position. Attempts therefore cannot compound into a large
        // auto-skip over intact content.
        long pos = attemptReady && player != null
                ? Math.max(0, player.getCurrentPosition()) : 0;
        attemptIndex++;
        applyAttempt();
        decoderLabel.setText(DEC_NAMES[attemptConfig]);
        Log.i("MxRust", "recovery attempt " + attemptIndex + "/" + (attempts.size() - 1)
                + " config=" + attemptConfig + " variant=" + attemptVariant + " pos=" + pos);
        startPlayback(PlaylistHolder.index, pos);
        return true;
    }

    /** Human-readable failure category for the error dialog / screenshot. */
    private String describeError(PlaybackException error) {
        String category;
        switch (error.errorCode) {
            case PlaybackException.ERROR_CODE_DECODER_INIT_FAILED:
                category = I18n.t("راه‌اندازی رمزگشا ناموفق بود", "decoder initialization failed",
                        "не удалось инициализировать декодер", "فشل تهيئة وحدة فك الترميز"); break;
            case PlaybackException.ERROR_CODE_DECODING_FAILED:
            case PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED:
            case PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES:
                category = I18n.t("قالب/پروفایل کدک پشتیبانی نمی‌شود", "unsupported codec format/profile",
                        "неподдерживаемый формат/профиль кодека", "تنسيق/ملف الكودك غير مدعوم"); break;
            case PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED:
            case PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED:
            case PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED:
            case PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED:
                category = I18n.t("خطای خواندن کانتینر فایل", "container parsing error",
                        "ошибка разбора контейнера", "خطأ في قراءة الحاوية"); break;
            case PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND:
            case PlaybackException.ERROR_CODE_IO_NO_PERMISSION:
            case PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED:
            case PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT:
            case PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE:
            case PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS:
            case PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED:
            case PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE:
                category = I18n.t("خطای خواندن فایل", "file read error",
                        "ошибка чтения файла", "خطأ في قراءة الملف"); break;
            case PlaybackException.ERROR_CODE_TIMEOUT:
                category = I18n.t("پخش در زمان مقرر شروع نشد", "playback did not start in time",
                        "воспроизведение не началось вовремя", "لم يبدأ التشغيل في الوقت المناسب"); break;
            default:
                category = I18n.t("خطای پخش", "playback error",
                        "ошибка воспроизведения", "خطأ في التشغيل");
        }
        StringBuilder sb = new StringBuilder(category)
                .append(" ").append(ltrTech("(" + error.getErrorCodeName() + ")"));
        Throwable cause = error.getCause();
        if (cause != null) {
            sb.append("\n").append(cause.getClass().getSimpleName());
            String m = cause.getMessage();
            if (m != null && !m.isEmpty())
                sb.append(": ").append(ltrTech(m.length() > 160 ? m.substring(0, 160) : m));
        }
        return sb.toString();
    }

    /** "Video: HEVC 10-bit ...\nAudio: DTS ..." from Media3 track groups. */
    private String describeTracks(Tracks tracks) {
        StringBuilder video = new StringBuilder(), audio = new StringBuilder();
        for (Tracks.Group group : tracks.getGroups()) {
            for (int i = 0; i < group.length; i++) {
                Format f = group.getTrackFormat(i);
                if (f.sampleMimeType == null) continue;
                String name = CodecNames.friendly(f.sampleMimeType, f.codecs);
                if (CodecNames.isVideo(f.sampleMimeType)) {
                    if (video.length() > 0) video.append(", ");
                    video.append(name);
                    if (f.width > 0) video.append(' ').append(f.width).append('x').append(f.height);
                } else if (CodecNames.isAudio(f.sampleMimeType)) {
                    if (audio.length() > 0) audio.append(", ");
                    audio.append(name);
                    if (f.channelCount > 0) audio.append(' ').append(f.channelCount).append("ch");
                }
            }
        }
        return joinCodecInfo(video.toString(), audio.toString());
    }

    private String joinCodecInfo(String video, String audio) {
        StringBuilder sb = new StringBuilder();
        if (!video.isEmpty())
            sb.append(I18n.t("ویدیو: ", "Video: ", "Видео: ", "الفيديو: ")).append(video);
        if (!audio.isEmpty()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(I18n.t("صدا: ", "Audio: ", "Аудио: ", "الصوت: ")).append(audio);
        }
        return sb.toString();
    }

    /** Best-effort codec probe straight from the container (works even when
     *  playback failed before tracks were selected). Runs off the UI thread. */
    private String probeCodecs(Uri uri) {
        StringBuilder video = new StringBuilder(), audio = new StringBuilder();
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(this, uri, null);
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat mf = ex.getTrackFormat(i);
                String mime = mf.getString(MediaFormat.KEY_MIME);
                if (mime == null) continue;
                String codecs = mf.containsKey("codecs") ? mf.getString("codecs") : null;
                if (codecs == null && "video/x-vnd.on2.vp9".equals(mime)
                        && mf.containsKey(MediaFormat.KEY_PROFILE)) {
                    // Android VP9 profile constants: 1=Profile0, 2=Profile1,
                    // 4=Profile2 (10-bit), 8=Profile3. Synthesize vp09 string.
                    int prof = mf.getInteger(MediaFormat.KEY_PROFILE);
                    int pp = prof == 4 ? 2 : prof == 8 ? 3 : prof == 2 ? 1 : 0;
                    codecs = String.format(Locale.US, "vp09.%02d.10.%02d", pp, pp >= 2 ? 10 : 8);
                }
                String name = CodecNames.friendly(mime, codecs);
                Log.i("MxRust", "probe track " + i + ": " + mime + " codecs=" + codecs + " -> " + name);
                if (CodecNames.isVideo(mime)) {
                    if (video.length() > 0) video.append(", ");
                    video.append(name);
                    if (mf.containsKey(MediaFormat.KEY_WIDTH))
                        video.append(' ').append(mf.getInteger(MediaFormat.KEY_WIDTH))
                              .append('x').append(mf.getInteger(MediaFormat.KEY_HEIGHT));
                } else if (CodecNames.isAudio(mime)) {
                    if (audio.length() > 0) audio.append(", ");
                    audio.append(name);
                    if (mf.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                        audio.append(' ').append(mf.getInteger(MediaFormat.KEY_CHANNEL_COUNT)).append("ch");
                }
            }
        } catch (Throwable t) {
            Log.w("MxRust", "codec probe failed", t);
        } finally {
            ex.release();
        }
        return joinCodecInfo(video.toString(), audio.toString());
    }

    /** Bidi-isolate a technical LTR segment inside RTL dialog text. */
    private static String ltrTech(String t) {
        return I18n.isRtl() ? "\u2066" + t + "\u2069" : t;
    }

    /** Final failure: dialog naming the actual codecs, so a screenshot of it
     *  tells us exactly which codec is missing. */
    private void showCodecErrorDialog(PlaybackException error) {
        final String known = lastCodecInfo;
        final Uri uri = current != null ? Uri.parse(current.uri) : null;
        new Thread(() -> {
            String info = known;
            // Probe even when tracks were seen: the container probe can
            // carry the VP9 profile/bit-depth the track format lacked.
            if (uri != null) {
                String probed = probeCodecs(uri);
                if (probed.length() > info.length()) info = probed;
            }
            final String codecInfo = info;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                StringBuilder msg = new StringBuilder();
                msg.append(I18n.t("پخش این فایل ممکن نشد.", "This file could not be played.",
                        "Не удалось воспроизвести этот файл.", "تعذر تشغيل هذا الملف."));
                if (!codecInfo.isEmpty()) msg.append("\n\n").append(codecInfo);
                if (!lastDecoderNames.isEmpty())
                    msg.append("\n").append(I18n.t("رمزگشاها: ", "Decoders: ",
                            "Декодеры: ", "وحدات فك الترميز: "))
                            .append(ltrTech(lastDecoderNames));
                if (!lastErrorInfo.isEmpty())
                    msg.append("\n\n").append(I18n.t("علت: ", "Reason: ", "Причина: ", "السبب: "))
                            .append(lastErrorInfo);
                msg.append("\n\n").append(I18n.t("از این پیام اسکرین‌شات بگیر و بفرست تا دقیقاً معلوم شود کدام کدک پشتیبانی نمی‌شود.",
                        "Screenshot this message and send it so we know exactly which codec is unsupported.",
                        "Сделайте скриншот этого сообщения, чтобы было видно, какой кодек не поддерживается.",
                        "التقط صورة لهذه الرسالة وأرسلها لمعرفة الكودك غير المدعوم بالضبط."));
                Log.e("MxRust", "final playback failure codecs=[" + codecInfo.replace('\n', ' ')
                        + "] code=" + error.getErrorCodeName());
                AlertDialog dialog = new AlertDialog.Builder(this)
                        .setTitle("MX Rust")
                        .setMessage(msg.toString())
                        .setPositiveButton(I18n.t("باشه", "OK", "OK", "حسنًا"), null)
                        .create();
                dialog.show();
                // Labels follow the UI language; technical lines stay LTR.
                android.widget.TextView msgView =
                        dialog.findViewById(android.R.id.message);
                if (msgView != null) {
                    msgView.setTextDirection(I18n.isRtl()
                            ? View.TEXT_DIRECTION_RTL : View.TEXT_DIRECTION_LTR);
                    msgView.setLayoutDirection(I18n.layoutDirection());
                }
            });
        }).start();
    }

    /**
     * Scan Matroska/WebM cluster headers once per file so seeking works
     * even when the file's Cues are malformed/incomplete (single surviving
     * cue => every seek lands at the beginning). Header-only scan with
     * channel seeks; cached per file across recovery attempts.
     */
    private void ensureClusterIndex(PlaylistHolder.Item it) {
        String key = it == null ? "" : it.uri + "|" + it.size;
        if (key.equals(clusterIndexKey)) return;
        clusterIndexKey = key;
        clusterIndex = null;
        if (it == null || it.audio) return;
        String name = (it.title + " " + (it.path == null ? "" : it.path)).toLowerCase(Locale.ROOT);
        if (!name.contains(".mkv") && !name.contains(".webm") && !name.contains(".mka")) return;
        long t0 = System.currentTimeMillis();
        try {
            android.os.ParcelFileDescriptor pfd =
                    getContentResolver().openFileDescriptor(Uri.parse(it.uri), "r");
            if (pfd != null) {
                try (FileInputStream fis = new FileInputStream(pfd.getFileDescriptor())) {
                    long len = pfd.getStatSize();
                    if (len <= 0) len = fis.getChannel().size();
                    clusterIndex = MatroskaClusterIndex.scan(fis.getChannel(), len);
                } finally {
                    pfd.close();
                }
            }
        } catch (Throwable ignored) {}
        if (clusterIndex == null && it.path != null && !it.path.isEmpty()) {
            try (FileInputStream fis = new FileInputStream(it.path)) {
                clusterIndex = MatroskaClusterIndex.scan(
                        fis.getChannel(), fis.getChannel().size());
            } catch (Throwable ignored) {}
        }
        Log.i("MxRust", "cluster index scan: " + (clusterIndex == null ? "none"
                : clusterIndex.size() + " clusters first=" + clusterIndex.firstTimeUs()
                + "us last=" + clusterIndex.lastTimeUs() + "us")
                + " in " + (System.currentTimeMillis() - t0) + "ms");
    }

    private void startPlayback(int index, long seekToMs) {
        if (index < 0 || index >= PlaylistHolder.items.size()) return;
        PlaylistHolder.index = index;
        current = PlaylistHolder.items.get(index);
        if (rotationMode == 0) applyAutoOrientation(current.audio);
        titleView.setText(current.title);
        setArrowOpen(false);
        // lastCodecInfo intentionally preserved across recovery attempts
        // of the same file (cleared in playIndex for a new file).
        applyAttempt();
        decoderLabel.setText(DEC_NAMES[attemptConfig]);
        saveLast(current);
        extCues.clear();
        extSubActive = false;
        showSubtitleText("");

        long resumePos = seekToMs;
        boolean showResumeBar = false;
        if (resumePos < 0) {
            resumePos = loadResume(current);
            boolean offer = RustCore.isLoaded()
                    ? RustCore.resumeShouldOffer(resumePos, current.durationMs) == 1
                    : resumePos > 10000;
            if (offer) showResumeBar = true;
            else resumePos = 0;
        }

        ensureClusterIndex(current);
        if (player != null) { player.release(); }
        player = buildPlayer();
        player.setMediaItem(MediaItem.fromUri(Uri.parse(current.uri)));
        player.prepare();
        Log.i("MxRust", "startPlayback index=" + index + " seekToMs=" + seekToMs
                + " resumePos=" + resumePos + " showResumeBar=" + showResumeBar
                + " attempt=" + attemptIndex + " config=" + attemptConfig
                + " variant=" + attemptVariant
                + " uri=" + (current != null ? current.uri : "?"));
        if (resumePos > 0) player.seekTo(resumePos);
        player.setPlayWhenReady(true);
        // Per-attempt watchdog: a config that never reaches READY (e.g.
        // software VP9 stalling on a 14h WebM) must not hang forever.
        final int token = ++attemptToken;
        final ExoPlayer attemptPlayer = player;
        handler.postDelayed(() -> {
            if (token != attemptToken || player != attemptPlayer || attemptReady) return;
            if (attemptPlayer.getPlaybackState() == Player.STATE_READY
                    || attemptPlayer.getPlaybackState() == Player.STATE_ENDED) return;
            if (!attemptPlayer.getPlayWhenReady()) return;
            Log.w("MxRust", "attempt timeout config=" + attemptConfig
                    + " variant=" + attemptVariant);
            lastErrorInfo = I18n.t("پخش در زمان مقرر شروع نشد", "playback did not start in time",
                    "воспроизведение не началось вовремя", "لم يبدأ التشغيل في الوقت المناسب")
                    + " (TIMEOUT config=" + DEC_NAMES[attemptConfig]
                    + " variant=" + attemptVariant + ")";
            if (!advanceAttempt()) showCodecErrorDialog(
                    new PlaybackException("timeout", null, PlaybackException.ERROR_CODE_TIMEOUT));
        }, attemptVariant == 0 ? 25000 : 15000);
        resumeBar.setVisibility(showResumeBar ? View.VISIBLE : View.GONE);
        if (showResumeBar) handler.postDelayed(() -> resumeBar.setVisibility(View.GONE), 8000);
        autoLoadSidecarSubtitle();
        updatePlayBtn();
        updateBgService();
        scheduleHide();
    }

    private void playIndex(int index) {
        if (index < 0 || index >= PlaylistHolder.items.size()) {
            if (player != null) player.pause();
            return;
        }
        saveResume();
        zoomScale = 1f; // new file starts at fit/aspect size
        layoutSurface();
        // New file: full recovery ladder from the user's chosen decoder.
        attemptIndex = 0;
        degradedToastShown = false;
        lastCodecInfo = "";
        lastErrorInfo = "";
        lastDecoderNames = "";
        decoderMode = initialDecoderMode;
        startPlayback(index, -1);
    }

    private void togglePlay() {
        if (player == null) return;
        if (player.isPlaying()) player.pause();
        else player.play();
        updatePlayBtn();
        scheduleHide();
    }

    private void updatePlayBtn() {
        if (playBtn != null)
            playBtn.setKind(player != null && player.isPlaying() ? PlayerIcon.PAUSE : PlayerIcon.PLAY);
    }

    private void cycleRepeat() {
        repeatMode = repeatMode == Player.REPEAT_MODE_OFF ? Player.REPEAT_MODE_ONE
                : repeatMode == Player.REPEAT_MODE_ONE ? Player.REPEAT_MODE_ALL
                : Player.REPEAT_MODE_OFF;
        if (player != null) player.setRepeatMode(repeatMode);
        Toast.makeText(this, repeatMode == Player.REPEAT_MODE_ONE ? I18n.t("تکرار همین ویدیو", "Repeat this video", "Повторять это видео", "تكرار هذا الفيديو")
                : repeatMode == Player.REPEAT_MODE_ALL ? I18n.t("تکرار همه", "Repeat all", "Повторять всё", "تكرار الكل") : I18n.t("تکرار خاموش", "Repeat off", "Повтор выключен", "التكرار متوقف"),
                Toast.LENGTH_SHORT).show();
    }

    private void applyAutoOrientation(boolean audio) {
        setRequestedOrientation(audio
                ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                : ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
    }

    private void cycleRotation() {
        rotationMode = (rotationMode + 1) % 3;
        if (rotationMode == 0) {
            applyAutoOrientation(current != null && current.audio);
        } else {
            setRequestedOrientation(rotationMode == 1
                    ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    : ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
        }
        Toast.makeText(this, rotationMode == 0 ? I18n.t("چرخش خودکار", "Auto-rotate", "Автоповорот", "التدوير التلقائي")
                : rotationMode == 1 ? I18n.t("قفل افقی", "Landscape locked", "Горизонтальная ориентация", "قفل أفقي") : I18n.t("قفل عمودی", "Portrait locked", "Вертикальная ориентация", "قفل عمودي"), Toast.LENGTH_SHORT).show();
    }

    private void toggleBackgroundPlay() {
        backgroundPlay = !backgroundPlay;
        prefs.edit().putBoolean("bgplay", backgroundPlay).apply();
        Toast.makeText(this, backgroundPlay ? I18n.t("پخش در پس‌زمینه روشن", "Background play on", "Фоновое воспроизведение включено", "التشغيل في الخلفية يعمل") : I18n.t("پخش در پس‌زمینه خاموش", "Background play off", "Фоновое воспроизведение выключено", "التشغيل في الخلفية متوقف"),
                Toast.LENGTH_SHORT).show();
        if (backgroundPlay) startBgService(); else stopBgService();
    }

    /** Music always plays in background; video only with the bg setting. */
    private boolean backgroundAllowed() {
        return backgroundPlay || (current != null && current.audio);
    }

    private void startBgService() {
        // Already foreground: restarting on every app-switch/play-state
        // change rebuilt the notification and could stutter music. Push
        // state to the running service instead of restarting it.
        if (PlaybackService.running) { updateBgServiceState(); return; }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{
                    android.Manifest.permission.POST_NOTIFICATIONS}, 42);
        }
        Intent i = new Intent(this, PlaybackService.class)
                .setAction(PlaybackService.ACTION_UPDATE);
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
        } catch (Throwable ignored) {}
    }

    /** Start/refresh the media notification when background playback is
     *  allowed (music always; video with background-play on). */
    private void updateBgService() {
        if (backgroundAllowed()) startBgService();
    }

    /** Push fresh state to the already-running service (no restart). */
    private void updateBgServiceState() {
        try {
            startService(new Intent(this, PlaybackService.class)
                    .setAction(PlaybackService.ACTION_UPDATE));
        } catch (Throwable ignored) {}
    }


    private void stopBgService() {
        try { stopService(new Intent(this, PlaybackService.class)); } catch (Throwable ignored) {}
    }

    private void takeScreenshot() {
        try {
            Bitmap bmp = Bitmap.createBitmap(surface.getWidth(), surface.getHeight(), Bitmap.Config.ARGB_8888);
            PixelCopy.request(surface, bmp, result -> {
                if (result == PixelCopy.SUCCESS) {
                    saveScreenshot(bmp);
                } else {
                    Toast.makeText(this, I18n.t("اسکرین‌شات ممکن نشد", "Screenshot failed", "Не удалось сделать скриншот", "تعذر أخذ لقطة الشاشة"), Toast.LENGTH_SHORT).show();
                }
            }, handler);
        } catch (Throwable t) {
            Toast.makeText(this, I18n.t("اسکرین‌شات ممکن نشد", "Screenshot failed", "Не удалось сделать скриншот", "تعذر أخذ لقطة الشاشة"), Toast.LENGTH_SHORT).show();
        }
    }

    private void saveScreenshot(Bitmap bmp) {
        new Thread(() -> {
            boolean ok = false;
            try {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Images.Media.DISPLAY_NAME, "MXRust_" + System.currentTimeMillis() + ".png");
                cv.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
                if (Build.VERSION.SDK_INT >= 29)
                    cv.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/MX Rust");
                Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
                if (uri != null) {
                    try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                        bmp.compress(Bitmap.CompressFormat.PNG, 100, os);
                        ok = true;
                    }
                }
            } catch (Throwable ignored) {}
            final boolean done = ok;
            runOnUiThread(() -> Toast.makeText(this,
                    done ? I18n.t("اسکرین‌شات در گالری ذخیره شد", "Screenshot saved to gallery", "Скриншот сохранён в галерею", "تم حفظ لقطة الشاشة في المعرض") : I18n.t("ذخیره اسکرین‌شات ممکن نشد", "Could not save screenshot", "Не удалось сохранить скриншот", "تعذر حفظ لقطة الشاشة"),
                    Toast.LENGTH_SHORT).show());
        }).start();
    }

    private void layoutSurface() {
        int sw = root.getWidth(), sh = root.getHeight();
        if (sw == 0 || sh == 0) { root.post(this::layoutSurface); return; }
        int w = sw, h = sh;
        if (RustCore.isLoaded()) {
            try {
                int[] wh = RustCore.aspectSize(sw, sh, videoW, videoH, aspectMode, zoomScale);
                w = wh[0]; h = wh[1];
            } catch (Throwable ignored) {}
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
        lp.gravity = Gravity.CENTER;
        surface.setLayoutParams(lp);
    }

    // ---------------- resume store ----------------
    private String resumeKey(PlaylistHolder.Item it) {
        if (it == null) return "none";
        String base = it.path != null && !it.path.isEmpty() ? it.path : it.uri;
        return RustCore.resumeKeySafe(base, it.size, it.mtime);
    }
    private long loadResume(PlaylistHolder.Item it) {
        return prefs.getLong("pos_" + resumeKey(it), 0);
    }
    private void saveResume() {
        if (player == null || current == null) return;
        // Never save a position from a failed / never-READY attempt: the
        // reported position then is a seek target (e.g. first-cue jump in
        // a malformed-Cues WebM), not where the user actually watched,
        // and saving it makes every later open skip the opening.
        if (!attemptReady || player.getPlaybackState() != Player.STATE_READY) return;
        long pos = player.getCurrentPosition();
        long dur = player.getDuration();
        SharedPreferences.Editor e = prefs.edit();
        if (pos > 5000 && (dur <= 0 || pos < dur - 10000)) e.putLong("pos_" + resumeKey(current), pos);
        else if (dur > 0 && pos >= dur - 10000) e.remove("pos_" + resumeKey(current));
        e.apply();
    }
    private void clearResume(PlaylistHolder.Item it) {
        if (it != null) prefs.edit().remove("pos_" + resumeKey(it)).apply();
    }
    private void saveLast(PlaylistHolder.Item it) {
        prefs.edit()
                .putString("last_uri", it.uri)
                .putString("last_title", it.title)
                .putString("last_path", it.path)
                .putLong("last_size", it.size)
                .putLong("last_mtime", it.mtime)
                .putLong("last_duration", it.durationMs)
                .putBoolean("last_audio", it.audio)
                .apply();
    }

    // ---------------- ticker ----------------
    private int tickCount = 0;
    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (player != null) {
                long pos = player.getCurrentPosition();
                long dur = player.getDuration();
                // While backgrounded (music in another app) do no UI work
                // and save resume rarely: main-thread churn + prefs IO on
                // app-switch must not compete with the audio sink.
                if (activityResumed) {
                    if (!seeking && dur > 0) {
                        seekBar.setProgress(RustCore.isLoaded() ? RustCore.progressPermille(pos, dur) : (int) (pos * 1000 / dur));
                        curTime.setText(RustCore.formatTimeSafe(pos));
                        durTime.setText(RustCore.formatTimeSafe(dur));
                    }
                    if (extSubActive) updateExternalSubtitle(pos);
                    if (++tickCount % 8 == 0) saveResume(); // every ~2s
                } else if (++tickCount % 40 == 0) {
                    saveResume(); // every ~10s in background
                }
            }
            handler.postDelayed(this, 250);
        }
    };

    // ---------------- UI visibility ----------------
    private final Runnable hideRunnable = () -> {
        if (panelLayer.getVisibility() != View.VISIBLE) setUiVisible(false);
    };
    private void scheduleHide() {
        handler.removeCallbacks(hideRunnable);
        handler.postDelayed(hideRunnable, 5000);
    }
    private void setUiVisible(boolean visible) {
        if (locked) { controls.setVisibility(View.GONE); uiVisible = false; return; }
        uiVisible = visible;
        controls.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (!visible) {
            setArrowOpen(false); // next show starts collapsed with >
            circleRow.setVisibility(View.VISIBLE);
            enterImmersive();
        } else scheduleHide();
    }

    // ---------------- lock mode ----------------
    private final Runnable hideLockRunnable = () -> {
        if (lockOverlay != null) lockOverlay.setVisibility(View.GONE);
    };
    /** Show only the lock icon, briefly; it auto-hides after 3s. */
    private void showLockIconBriefly() {
        if (!locked || lockOverlay == null) return;
        lockOverlay.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideLockRunnable);
        handler.postDelayed(hideLockRunnable, 3000);
    }
    private void lockPlayer() {
        locked = true;
        handler.removeCallbacks(hideRunnable);
        handler.removeCallbacks(singleTapRunnable);
        handler.removeCallbacks(longPressRunnable);
        if (panelLayer.getVisibility() == View.VISIBLE) closePanel();
        controls.setVisibility(View.GONE);       // top bar, circles, seek, bottom
        resumeBar.setVisibility(View.GONE);
        twoXLabel.setVisibility(View.GONE);
        centerIndicator.setVisibility(View.GONE);
        sideWrap.setVisibility(View.GONE);
        setArrowOpen(false);
        uiVisible = false;
        // subtitle text stays: it is video content, not UI
        enterImmersive();
        showLockIconBriefly();
        Toast.makeText(this, I18n.t("قفل شد؛ برای باز کردن روی قفل بزنید", "Locked; tap the lock to unlock", "Заблокировано; коснитесь замка, чтобы разблокировать", "تم القفل؛ انقر القفل لفتحه"), Toast.LENGTH_SHORT).show();
    }
    private void unlockPlayer() {
        if (!locked) return;
        locked = false;
        handler.removeCallbacks(hideLockRunnable);
        lockOverlay.setVisibility(View.GONE);
        setUiVisible(true);
        Toast.makeText(this, I18n.t("قفل باز شد", "Unlocked", "Разблокировано", "تم فتح القفل"), Toast.LENGTH_SHORT).show();
    }

    private void enterImmersive() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) { enterImmersive(); layoutSurface(); }
    }

    // ---------------- gestures ----------------
    private float downX, downY, lastX, lastY;
    private long downTime, lastTapTime = 0;
    private int dragMode = 0; // Rust codes: 2 seek, 3 volume, 4 brightness
    private boolean longPress2x = false, moved = false;
    // Touch began in the left/right system-gesture edge zone: drag gestures
    // (seek/volume/brightness) stay off for the whole touch so the system
    // back swipe wins; plain taps near the edge still work.
    private boolean edgeTouch = false;
    // Two-finger pinch zoom of the video surface.
    private boolean pinchActive = false;
    private float pinchStartDist = 0, pinchStartScale = 1f;
    private float pinchDist(MotionEvent e) {
        if (e.getPointerCount() < 2) return 0;
        float dx = e.getX(0) - e.getX(1), dy = e.getY(0) - e.getY(1);
        return (float) Math.hypot(dx, dy);
    }

    /** Edge exclusion width: at least 40dp, or the system gesture inset if larger. */
    private int edgeExclusionPx() {
        int excl = dp(40);
        if (Build.VERSION.SDK_INT >= 30 && root != null) {
            WindowInsets insets = root.getRootWindowInsets();
            if (insets != null) {
                android.graphics.Insets g = insets.getSystemGestureInsets();
                excl = Math.max(excl, Math.max(g.left, g.right));
            }
        }
        return excl;
    }
    private long seekStartPos = 0;
    private float startVolume = 0, startBrightness = 0.5f;
    private final Runnable longPressRunnable = () -> {
        if (!moved && player != null && player.isPlaying()) {
            longPress2x = true;
            player.setPlaybackSpeed(2.0f);
            twoXLabel.setVisibility(View.VISIBLE);
        }
    };
    private final Runnable singleTapRunnable = () -> {
        if (!locked) setUiVisible(!uiVisible);
    };

    private final View.OnTouchListener gestureTouch = (v, e) -> {
        if (locked) {
            // Everything locked: no seek/volume/brightness/2x/pause.
            // A plain tap only re-shows the lock button briefly.
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getX(); downY = e.getY();
                    downTime = System.currentTimeMillis(); moved = false;
                    break;
                case MotionEvent.ACTION_POINTER_DOWN:
                    moved = true; // pinch does nothing while locked
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (Math.abs(e.getX() - downX) > dp(14) || Math.abs(e.getY() - downY) > dp(14)) moved = true;
                    break;
                case MotionEvent.ACTION_UP:
                    if (!moved && System.currentTimeMillis() - downTime < 500) showLockIconBriefly();
                    break;
            }
            return true;
        }
        if (panelLayer.getVisibility() == View.VISIBLE) return false;
        int w = root.getWidth(), h = root.getHeight();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_POINTER_DOWN: {
                // Second finger: start pinch zoom, cancel any single-finger
                // drag/long-press so seek/volume/brightness/2x don't fight it.
                handler.removeCallbacks(longPressRunnable);
                handler.removeCallbacks(singleTapRunnable);
                if (longPress2x) {
                    longPress2x = false;
                    if (player != null) player.setPlaybackSpeed(speed);
                    twoXLabel.setVisibility(View.GONE);
                }
                dragMode = 0;
                moved = true;
                pinchActive = true;
                pinchStartDist = Math.max(1f, pinchDist(e));
                pinchStartScale = zoomScale;
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP: {
                // One finger lifted: pinch ends; remaining finger must not
                // turn into a tap/drag (moved stays true until ACTION_UP).
                pinchActive = false;
                centerIndicator.setVisibility(View.GONE);
                return true;
            }
            case MotionEvent.ACTION_DOWN:
                downX = lastX = e.getX();
                downY = lastY = e.getY();
                downTime = System.currentTimeMillis();
                moved = false;
                dragMode = 0;
                int excl = edgeExclusionPx();
                edgeTouch = downX < excl || (w > 0 && downX > w - excl);
                seekStartPos = player != null ? player.getCurrentPosition() : 0;
                AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                startVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                float b = getWindow().getAttributes().screenBrightness;
                startBrightness = b < 0 ? 0.5f : b;
                handler.postDelayed(longPressRunnable, 450);
                return true;
            case MotionEvent.ACTION_MOVE: {
                if (pinchActive) {
                    if (e.getPointerCount() >= 2) {
                        float ratio = pinchDist(e) / pinchStartDist;
                        zoomScale = RustCore.isLoaded() ? RustCore.clampZoom(pinchStartScale * ratio) : clampF(pinchStartScale * ratio, 0.5f, 2.5f);
                        layoutSurface();
                        centerIndicator.setText(Math.round(zoomScale * 100) + "%");
                        centerIndicator.setGravity(Gravity.CENTER);
                        centerIndicator.setVisibility(View.VISIBLE);
                    }
                    return true;
                }
                float dx = e.getX() - downX, dy = e.getY() - downY;
                if (Math.abs(dx) > dp(14) || Math.abs(dy) > dp(14)) {
                    if (!moved) {
                        moved = true;
                        handler.removeCallbacks(longPressRunnable);
                    }
                }
                if (locked || longPress2x) return true;
                // Edge-started touch belongs to the system back gesture:
                // never classify it as seek/volume/brightness, even if the
                // finger moves inward, and never flash the seek overlay.
                if (edgeTouch) return true;
                if (dragMode == 0 && moved) {
                    dragMode = RustCore.classifyDragSafe(dx, dy, w == 0 ? 0.5f : downX / w);
                }
                if (dragMode == 2 && player != null && player.getDuration() > 0) {
                    // horizontal swipe: left->right forward, right->left back, fast
                    long target = RustCore.isLoaded() ? RustCore.seekTarget(seekStartPos, dx, w, player.getDuration())
                            : clamp(seekStartPos + (long) (dx / Math.max(1, w) * 120000), 0, player.getDuration());
                    long delta = target - seekStartPos;
                    centerIndicator.setText((delta >= 0 ? "⏩ +" : "⏪ ") + RustCore.formatTimeSafe(Math.abs(delta))
                            + "\n" + RustCore.formatTimeSafe(target) + " / " + RustCore.formatTimeSafe(player.getDuration()));
                    centerIndicator.setGravity(Gravity.CENTER);
                    centerIndicator.setVisibility(View.VISIBLE);
                } else if (dragMode == 3) {
                    AudioManager am2 = (AudioManager) getSystemService(AUDIO_SERVICE);
                    int max = am2.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    float frac = RustCore.isLoaded() ? RustCore.levelFromDrag(startVolume / (float) Math.max(1, max), dy, h * 0.6f) : clampF(startVolume / Math.max(1, max) + (-dy) / (h * 0.6f), 0, 1);
                    am2.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(frac * max), 0);
                    showSideIndicator(true, frac);
                } else if (dragMode == 4) {
                    float frac = clampF(RustCore.isLoaded() ? RustCore.levelFromDrag(startBrightness, dy, h * 0.6f) : startBrightness + (-dy) / (h * 0.6f), 0.01f, 1f);
                    WindowManager.LayoutParams lp = getWindow().getAttributes();
                    lp.screenBrightness = frac;
                    getWindow().setAttributes(lp);
                    showSideIndicator(false, frac);
                }
                lastX = e.getX(); lastY = e.getY();
                return true;
            }
            case MotionEvent.ACTION_CANCEL: {
                pinchActive = false;
                // System took the touch (e.g. back gesture): abandon the
                // gesture without seeking or tapping.
                handler.removeCallbacks(longPressRunnable);
                centerIndicator.setVisibility(View.GONE);
                sideWrap.setVisibility(View.GONE);
                sideIndicator.setVisibility(View.GONE);
                sideNumber.setVisibility(View.GONE);
                if (longPress2x) {
                    longPress2x = false;
                    if (player != null) player.setPlaybackSpeed(speed);
                    twoXLabel.setVisibility(View.GONE);
                }
                dragMode = 0;
                edgeTouch = false;
                return true;
            }
            case MotionEvent.ACTION_UP: {
                boolean wasPinch = pinchActive;
                pinchActive = false;
                handler.removeCallbacks(longPressRunnable);
                centerIndicator.setVisibility(View.GONE);
                sideWrap.setVisibility(View.GONE);
                sideIndicator.setVisibility(View.GONE);
                sideNumber.setVisibility(View.GONE);
                if (longPress2x) {
                    longPress2x = false;
                    if (player != null) player.setPlaybackSpeed(speed);
                    twoXLabel.setVisibility(View.GONE);
                    return true;
                }
                if (dragMode == 2 && player != null && player.getDuration() > 0) {
                    float dx = e.getX() - downX;
                    player.seekTo(RustCore.isLoaded() ? RustCore.seekTarget(seekStartPos, dx, w, player.getDuration()) : clamp(seekStartPos + (long) (dx / Math.max(1, w) * 120000), 0, player.getDuration()));
                    dragMode = 0;
                    return true;
                }
                dragMode = 0;
                if (wasPinch) return true; // pinch end is not a tap
                if (!moved && System.currentTimeMillis() - downTime < 350) {
                    long now = System.currentTimeMillis();
                    if (now - lastTapTime < 320) {
                        // double tap: pause / resume
                        handler.removeCallbacks(singleTapRunnable);
                        lastTapTime = 0;
                        if (!locked) togglePlay();
                    } else {
                        lastTapTime = now;
                        handler.postDelayed(singleTapRunnable, 330);
                    }
                }
                return true;
            }
        }
        return true;
    };

    private long clamp(long v, long lo, long hi) { return Math.max(lo, Math.min(hi, v)); }
    private float clampF(float v, float lo, float hi) { return Math.max(lo, Math.min(hi, v)); }

    private void showSideIndicator(boolean volume, float frac) {
        FrameLayout.LayoutParams wp = (FrameLayout.LayoutParams) sideWrap.getLayoutParams();
        wp.gravity = Gravity.CENTER_VERTICAL | (volume ? Gravity.LEFT : Gravity.RIGHT);
        wp.leftMargin = volume ? dp(6) : 0;
        wp.rightMargin = volume ? 0 : dp(6);
        sideWrap.setLayoutParams(wp);
        sideWrap.setVisibility(View.VISIBLE);
        sideIndicator.setKind(volume ? PlayerIcon.SPEAKER : PlayerIcon.SUN);
        sideIndicator.setVisibility(View.VISIBLE);
        sideNumber.setText(String.valueOf(Math.round(frac * (volume ? 30 : 100))));
        sideNumber.setVisibility(View.VISIBLE);
        FrameLayout barBg = (FrameLayout) sideWrap.getTag();
        FrameLayout.LayoutParams fp = (FrameLayout.LayoutParams) sideBarFill.getLayoutParams();
        fp.height = Math.max(dp(4), Math.round(dp(150) * frac));
        fp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        sideBarFill.setLayoutParams(fp);
        barBg.setVisibility(View.VISIBLE);
    }

    // subtitle long-press drag up/down with number like ↕81
    private float subDownY;
    private int subStartMargin;
    private boolean subDragging = false;
    private final Runnable subLongPress = () -> {
        subDragging = true;
        centerIndicator.setText("↕ " + subMargin);
        centerIndicator.setVisibility(View.VISIBLE);
    };
    private final View.OnTouchListener subtitleTouch = (v, e) -> {
        if (locked) return true;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                subDownY = e.getRawY();
                subStartMargin = subMargin;
                subDragging = false;
                handler.postDelayed(subLongPress, 400);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (subDragging) {
                    float dy = subDownY - e.getRawY(); // up = raise subtitle
                    subMargin = (int) clamp(subStartMargin + Math.round(dy / dp(3)), 0, 100);
                    applySubtitleStyle();
                    centerIndicator.setText("↕ " + subMargin);
                } else if (Math.abs(e.getRawY() - subDownY) > dp(12)) {
                    handler.removeCallbacks(subLongPress);
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                handler.removeCallbacks(subLongPress);
                if (subDragging) {
                    subDragging = false;
                    centerIndicator.setVisibility(View.GONE);
                    prefs.edit().putInt("sub_margin", subMargin).apply();
                }
                return true;
        }
        return true;
    };

    // ---------------- panels (no back button; tap empty area closes) ----------------
    private FrameLayout openPanel() {
        FrameLayout layer = (FrameLayout) panelLayer;
        layer.removeAllViews();
        layer.setVisibility(View.VISIBLE);
        layer.setBackgroundColor(0x00000000);
        layer.setOnClickListener(v -> closePanel());
        handler.removeCallbacks(hideRunnable);
        return layer;
    }
    private void closePanel() {
        panelLayer.setVisibility(View.GONE);
        ((FrameLayout) panelLayer).removeAllViews();
        scheduleHide();
        enterImmersive();
    }
    private LinearLayout sidePanel(FrameLayout layer, int widthDp) {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(0xCC000000);
        panel.setPadding(dp(18), dp(16), dp(18), dp(16));
        panel.setLayoutDirection(I18n.layoutDirection());
        panel.setOnClickListener(v -> {}); // consume taps inside
        int screenDp = Math.round(getResources().getDisplayMetrics().widthPixels
                / getResources().getDisplayMetrics().density);
        int w = Math.min(widthDp, Math.max(280, screenDp - 40));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(w), -1);
        lp.gravity = Gravity.RIGHT;
        layer.addView(panel, lp);
        return panel;
    }
    private TextView panelTitle(String text) {
        TextView t = label(text, 19, Color.WHITE);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(4), 0, dp(14));
        return t;
    }
    private TextView panelRow(String text) {
        TextView t = label(text, 17, Color.WHITE);
        t.setPadding(dp(6), dp(13), dp(6), dp(13));
        return t;
    }

    // ---- decoder menu: centered bordered dialog like the photo ----
    private void showDecoderMenu() {
        FrameLayout layer = openPanel();
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xD9000000);
        bg.setStroke(dp(1), 0x66FFFFFF);
        panel.setBackground(bg);
        panel.setPadding(dp(26), dp(20), dp(26), dp(14));
        panel.setOnClickListener(v -> {});
        int screenDp = Math.round(getResources().getDisplayMetrics().widthPixels
                / getResources().getDisplayMetrics().density);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                dp(Math.min(520, Math.max(300, screenDp - 32))), -2);
        lp.gravity = Gravity.CENTER;
        layer.addView(panel, lp);

        boolean rtl = I18n.isRtl();
        TextView title = label(I18n.t("انتخاب رمزگشا", "Select decoder", "Выбор декодера", "اختيار وحدة فك الترميز"), 18, Color.WHITE);
        title.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
        title.setPadding(0, 0, 0, dp(10));
        panel.addView(title);

        String[] names = {I18n.t("کدگشای HW", "HW decoder", "Декодер HW", "وحدة فك HW"), I18n.t("دکودر HW+", "HW+ decoder", "Декодер HW+", "وحدة فك HW+"), I18n.t("کدگشای SW", "SW decoder", "Декодер SW", "وحدة فك SW")};
        for (int i = 0; i < 3; i++) {
            final int mode = i;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(2), dp(13), dp(2), dp(13));
            // radio circle: blue ring + dot when selected, grey ring otherwise
            FrameLayout radio = new FrameLayout(this);
            GradientDrawable ring = new GradientDrawable();
            ring.setShape(GradientDrawable.OVAL);
            ring.setColor(Color.TRANSPARENT);
            ring.setStroke(dp(2), decoderMode == mode ? 0xFF2196F3 : 0xFFB0BEC5);
            radio.setBackground(ring);
            if (decoderMode == mode) {
                View dot = new View(this);
                GradientDrawable dd = new GradientDrawable();
                dd.setShape(GradientDrawable.OVAL);
                dd.setColor(0xFF2196F3);
                dot.setBackground(dd);
                FrameLayout.LayoutParams dpp = new FrameLayout.LayoutParams(dp(12), dp(12));
                dpp.gravity = Gravity.CENTER;
                radio.addView(dot, dpp);
            }
            TextView name = label(names[i], 17, Color.WHITE);
            name.setGravity(rtl ? Gravity.RIGHT : Gravity.LEFT);
            if (rtl) {
                row.addView(radio, new LinearLayout.LayoutParams(dp(24), dp(24)));
                row.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
            } else {
                row.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
                row.addView(radio, new LinearLayout.LayoutParams(dp(24), dp(24)));
            }
            row.setOnClickListener(v -> {
                closePanel();
                if (decoderMode != mode) {
                    decoderMode = mode;
                    initialDecoderMode = mode;
                    prefs.edit().putInt("decoder", mode).apply();
                    attemptIndex = 0;
                    degradedToastShown = false;
                    long pos = player != null ? player.getCurrentPosition() : 0;
                    boolean wasPlaying = player != null && player.isPlaying();
                    startPlayback(PlaylistHolder.index, pos);
                    if (!wasPlaying && player != null) player.pause();
                    Toast.makeText(this, I18n.t("رمزگشا: ", "Decoder: ", "Декодер: ", "وحدة فك الترميز: ") + DEC_NAMES[mode], Toast.LENGTH_SHORT).show();
                }
            });
            panel.addView(row);
        }
    }

    // ---- speed panel (like photo) ----
    private void showSpeedPanel() {
        FrameLayout layer = openPanel();
        layer.setBackgroundColor(0x99000000);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(24), dp(10), dp(24), dp(18));
        panel.setOnClickListener(v -> {});
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, -2);
        lp.gravity = Gravity.BOTTOM;
        layer.addView(panel, lp);

        LinearLayout topRow = new LinearLayout(this);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView minus = circleBtn("−", 24);
        topRow.addView(minus, new LinearLayout.LayoutParams(dp(52), dp(52)));
        LinearLayout center = new LinearLayout(this);
        center.setGravity(Gravity.CENTER);
        center.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setBackground(MainActivity.rounded(0xCC2A2A2A, dp(10)));
        pill.setPadding(dp(24), dp(8), dp(16), dp(8));
        TextView value = label(String.format(Locale.US, "%.2fX", speed), 23, Color.WHITE);
        pill.addView(value);
        PlayerIcon pencil = new PlayerIcon(PlayerIcon.PENCIL);
        LinearLayout.LayoutParams penp = new LinearLayout.LayoutParams(dp(26), dp(26));
        penp.leftMargin = dp(16);
        pill.addView(pencil, penp);
        center.addView(pill);
        topRow.addView(center, new LinearLayout.LayoutParams(0, -2, 1));
        TextView plus = circleBtn("+", 24);
        topRow.addView(plus, new LinearLayout.LayoutParams(dp(52), dp(52)));
        panel.addView(topRow);

        LinearLayout sliderRow = new LinearLayout(this);
        sliderRow.setGravity(Gravity.CENTER_VERTICAL);
        SeekBar slider = new SeekBar(this);
        slider.setMax(375); // 0.25 .. 4.00 in 0.01 steps
        styleSeekBar(slider, true, true); // blue fill, white thumb like photo
        slider.setProgress(Math.round((speed - 0.25f) * 100));
        sliderRow.addView(slider, new LinearLayout.LayoutParams(0, -2, 1));
        PlayerIcon reset = new PlayerIcon(PlayerIcon.RESET);
        LinearLayout.LayoutParams resp = new LinearLayout.LayoutParams(dp(34), dp(34));
        resp.leftMargin = dp(10);
        sliderRow.addView(reset, resp);
        panel.addView(sliderRow);

        // tick labels at their real slider positions (0.25/1/2/3/4 of 0.25..4)
        FrameLayout labels = new FrameLayout(this);
        String[] marks = {"0.25x", "1.0x", "2.0x", "3.0x", "4.0x"};
        float[] fracs = {0f, 0.20f, 0.467f, 0.733f, 1f};
        for (int i = 0; i < marks.length; i++) {
            TextView t = label(marks[i], 13, Color.WHITE);
            final float frac = fracs[i];
            t.addOnLayoutChangeListener((v, l, tp, r, b, ol, ot, orr, ob) -> {
                int parentW = labels.getWidth();
                if (parentW <= 0) return;
                int x = Math.round(frac * (parentW - dp(52))) - v.getWidth() / 2 + dp(8);
                x = Math.max(0, Math.min(parentW - v.getWidth(), x));
                if (v.getLeft() != x) v.setLeft(x);
            });
            labels.addView(t, new FrameLayout.LayoutParams(-2, -2));
        }
        LinearLayout.LayoutParams labp = new LinearLayout.LayoutParams(-1, dp(22));
        labp.rightMargin = dp(44); // align with slider, before reset icon
        panel.addView(labels, labp);

        Runnable apply = () -> {
            value.setText(String.format(Locale.US, "%.2fX", speed));
            speedCircle.setText(String.format(Locale.US, speed == Math.round(speed) ? "%.0fX" : "%.2fX", speed));
            if (player != null && !longPress2x) player.setPlaybackSpeed(speed);
        };
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                speed = 0.25f + p / 100f;
                apply.run();
            }
            public void onStartTrackingTouch(SeekBar sb) {}
            public void onStopTrackingTouch(SeekBar sb) {}
        });
        minus.setOnClickListener(v -> {
            speed = Math.max(0.25f, Math.round((speed - 0.05f) * 100) / 100f);
            slider.setProgress(Math.round((speed - 0.25f) * 100));
            apply.run();
        });
        plus.setOnClickListener(v -> {
            speed = Math.min(4.0f, Math.round((speed + 0.05f) * 100) / 100f);
            slider.setProgress(Math.round((speed - 0.25f) * 100));
            apply.run();
        });
        reset.setOnClickListener(v -> {
            speed = 1.0f;
            slider.setProgress(75);
            apply.run();
        });
        pencil.setOnClickListener(v -> showSpeedKeyboard(value, slider, apply));
    }

    private void showSpeedKeyboard(TextView value, SeekBar slider, Runnable apply) {
        FrameLayout layer = openPanel();
        layer.setBackgroundColor(0xCC000000);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER_HORIZONTAL);
        panel.setPadding(dp(30), dp(20), dp(30), dp(20));
        panel.setOnClickListener(v -> {});
        panel.addView(panelTitle(I18n.t("سرعت پخش", "Playback speed", "Скорость воспроизведения", "سرعة التشغيل")));
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        input.setText(String.format(Locale.US, "%.2f", speed));
        input.setTextColor(Color.WHITE);
        input.setTextSize(22);
        input.setGravity(Gravity.CENTER);
        input.setSelectAllOnFocus(true);
        panel.addView(input, new LinearLayout.LayoutParams(dp(180), -2));
        TextView ok = label(I18n.t("تأیید", "Confirm", "Подтвердить", "تأكيد"), 18, 0xFF64B5F6);
        ok.setGravity(Gravity.CENTER);
        ok.setPadding(0, dp(16), 0, dp(6));
        ok.setOnClickListener(v -> {
            try {
                float s = Float.parseFloat(input.getText().toString().replace(',', '.'));
                speed = RustCore.isLoaded() ? RustCore.clampSpeed(s) : clampF(s, 0.25f, 4.0f);
            } catch (Throwable ignored) {}
            closePanel();
            showSpeedPanel();
        });
        panel.addView(ok);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2);
        lp.gravity = Gravity.CENTER;
        layer.addView(panel, lp);
        input.requestFocus();
        handler.postDelayed(() -> {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(input, 0);
        }, 200);
    }

    // ---- subtitle menu: Open, Personalize, Sync, Speed ----
    private void showSubtitleMenu() {
        FrameLayout layer = openPanel();
        LinearLayout panel = sidePanel(layer, 420);
        panel.setBackgroundColor(0x99000000);
        panel.addView(panelTitle(I18n.t("زیرنویس", "Subtitles", "Субтитры", "الترجمة")));

        TextView open = panelRow(I18n.t("باز کردن", "Open", "Открыть", "فتح"));
        open.setOnClickListener(v -> {
            closePanel();
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            try { startActivityForResult(i, 42); } catch (Throwable t) {
                Toast.makeText(this, I18n.t("انتخاب فایل ممکن نشد", "Could not pick a file", "Не удалось выбрать файл", "تعذر اختيار ملف"), Toast.LENGTH_SHORT).show();
            }
        });
        panel.addView(open);
        View spacerTop = new View(this);
        panel.addView(spacerTop, new LinearLayout.LayoutParams(-1, 0, 1));

        // sync row: همگام‌سازی  [-] 0.0s [+]
        panel.addView(stepperRow(I18n.t("همگام‌سازی", "Sync", "Синхронизация", "المزامنة"),
                () -> String.format(Locale.US, "%.1fs", subOffsetMs / 1000.0),
                () -> { subOffsetMs -= 100; saveSubTiming(); },
                () -> { subOffsetMs += 100; saveSubTiming(); }));
        // speed row: سرعت  [-] 100.0% [+]
        panel.addView(stepperRow(I18n.t("سرعت", "Speed", "Скорость", "السرعة"),
                () -> String.format(Locale.US, "%.1f%%", subSpeedPercent),
                () -> { subSpeedPercent = Math.max(50, subSpeedPercent - 1); saveSubTiming(); },
                () -> { subSpeedPercent = Math.min(200, subSpeedPercent + 1); saveSubTiming(); }));

        View spacer = new View(this);
        panel.addView(spacer, new LinearLayout.LayoutParams(-1, 0, 1));
        TextView personalize = panelRow(I18n.t("شخصی‌سازی", "Customize", "Настроить", "تخصيص"));
        personalize.setOnClickListener(v -> showPersonalize());
        panel.addView(personalize);
    }

    private interface Supplier { String get(); }
    private View stepperRow(String title, Supplier value, Runnable minus, Runnable plus) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(4), dp(8), dp(4), dp(8));
        TextView t = label(title, 17, Color.WHITE);
        row.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
        TextView minusBtn = circleBtn("−", 20);
        TextView val = label(value.get(), 16, Color.WHITE);
        val.setGravity(Gravity.CENTER);
        val.setBackground(MainActivity.rounded(0xFF262626, dp(6)));
        val.setPadding(dp(10), dp(8), dp(10), dp(8));
        TextView plusBtn = circleBtn("+", 20);
        minusBtn.setOnClickListener(v -> { minus.run(); val.setText(value.get()); });
        plusBtn.setOnClickListener(v -> { plus.run(); val.setText(value.get()); });
        row.addView(minusBtn, new LinearLayout.LayoutParams(dp(40), dp(40)));
        LinearLayout.LayoutParams vp = new LinearLayout.LayoutParams(dp(92), -2);
        vp.leftMargin = dp(8); vp.rightMargin = dp(8);
        row.addView(val, vp);
        row.addView(plusBtn, new LinearLayout.LayoutParams(dp(40), dp(40)));
        return row;
    }

    private void saveSubTiming() {
        prefs.edit().putLong("sub_offset", subOffsetMs)
                .putFloat("sub_speed", (float) subSpeedPercent).apply();
    }

    // ---- personalize ----
    private void showPersonalize() {
        FrameLayout layer = openPanel();
        LinearLayout panel = sidePanel(layer, 430);
        ScrollView scroll = new ScrollView(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setLayoutDirection(I18n.layoutDirection());
        scroll.addView(col);
        panel.addView(scroll, new LinearLayout.LayoutParams(-1, -1));

        col.addView(panelTitle(I18n.t("زیرنویس سفارشی", "Subtitle settings", "Настройки субтитров", "إعدادات الترجمة")));

        col.addView(label(I18n.t("چیدمان", "Layout", "Выравнивание", "التخطيط"), 15, 0xFFB0BEC5));
        TextView align = panelRow(I18n.t("وسط‌تراز", "Center aligned", "По центру", "محاذاة للوسط"));
        col.addView(align);

        // bottom margin slider with number (higher = subtitle raised)
        col.addView(sliderRow(I18n.t("حاشیه پایین", "Bottom margin", "Нижний отступ", "الهامش السفلي"), 0, 100, subMargin, v -> {
            subMargin = v;
            applySubtitleStyle();
            prefs.edit().putInt("sub_margin", v).apply();
        }));
        // text size slider with number (no scale)
        col.addView(sliderRow(I18n.t("اندازه", "Size", "Размер", "الحجم"), 10, 40, subSize, v -> {
            subSize = v;
            applySubtitleStyle();
            prefs.edit().putInt("sub_size", v).apply();
        }));

        // bold + text color
        LinearLayout boldRow = new LinearLayout(this);
        boldRow.setGravity(Gravity.CENTER_VERTICAL);
        boldRow.setPadding(dp(4), dp(10), dp(4), dp(10));
        TextView boldCheck = label(subBold ? "☑" : "☐", 22, 0xFF2196F3);
        boldRow.addView(boldCheck);
        TextView boldText = label(I18n.t("توپُر", "Bold", "Жирный", "عريض"), 17, Color.WHITE);
        boldText.setPadding(dp(8), 0, dp(16), 0);
        boldRow.addView(boldText);
        TextView colorText = label(I18n.t("رنگ", "Color", "Цвет", "اللون"), 17, Color.WHITE);
        boldRow.addView(colorText);
        View swatch = new View(this);
        swatch.setBackgroundColor(subTextColor);
        LinearLayout.LayoutParams swp = new LinearLayout.LayoutParams(dp(56), dp(30));
        swp.leftMargin = dp(10);
        boldRow.addView(swatch, swp);
        boldRow.setOnClickListener(v -> {
            subBold = !subBold;
            boldCheck.setText(subBold ? "☑" : "☐");
            applySubtitleStyle();
            prefs.edit().putBoolean("sub_bold", subBold).apply();
        });
        swatch.setOnClickListener(v -> showColorPicker(I18n.t("رنگ متن", "Text color", "Цвет текста", "لون النص"), subTextColor, c -> {
            subTextColor = c;
            applySubtitleStyle();
            prefs.edit().putInt("sub_text_color", c).apply();
            showPersonalize();
        }));
        col.addView(boldRow);

        // background color box
        LinearLayout bgRow = new LinearLayout(this);
        bgRow.setGravity(Gravity.CENTER_VERTICAL);
        bgRow.setPadding(dp(4), dp(10), dp(4), dp(10));
        TextView bgCheck = label(subBgEnabled ? "☑" : "☐", 22, 0xFF2196F3);
        bgRow.addView(bgCheck);
        TextView bgText = label(I18n.t("رنگ پس‌زمینه", "Background color", "Цвет фона", "لون الخلفية"), 17, Color.WHITE);
        bgText.setPadding(dp(8), 0, dp(16), 0);
        bgRow.addView(bgText);
        View bgSwatch = new View(this);
        bgSwatch.setBackgroundColor(subBgColor | 0xFF000000);
        LinearLayout.LayoutParams bsp = new LinearLayout.LayoutParams(dp(56), dp(30));
        bsp.leftMargin = dp(10);
        bgRow.addView(bgSwatch, bsp);
        bgRow.setOnClickListener(v -> {
            subBgEnabled = !subBgEnabled;
            bgCheck.setText(subBgEnabled ? "☑" : "☐");
            applySubtitleStyle();
            prefs.edit().putBoolean("sub_bg_on", subBgEnabled).apply();
        });
        bgSwatch.setOnClickListener(v -> showColorPicker(I18n.t("رنگ پس‌زمینه", "Background color", "Цвет фона", "لون الخلفية"), subBgColor, c -> {
            subBgColor = c;
            subBgEnabled = true;
            applySubtitleStyle();
            prefs.edit().putInt("sub_bg_color", c).putBoolean("sub_bg_on", true).apply();
            showPersonalize();
        }));
        col.addView(bgRow);
    }

    private interface IntConsumer { void accept(int v); }
    private View sliderRow(String title, int min, int max, int initial, IntConsumer onChange) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(4), dp(8), dp(4), dp(8));
        TextView t = label(title, 16, Color.WHITE);
        row.addView(t, new LinearLayout.LayoutParams(dp(96), -2));
        SeekBar slider = new SeekBar(this);
        slider.setMax(max - min);
        styleSeekBar(slider, true, false); // blue fill + blue thumb like photo
        slider.setProgress(initial - min);
        TextView num = label(String.valueOf(initial), 16, Color.WHITE);
        num.setGravity(Gravity.CENTER);
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                int v = min + p;
                num.setText(String.valueOf(v));
                onChange.accept(v);
            }
            public void onStartTrackingTouch(SeekBar sb) {}
            public void onStopTrackingTouch(SeekBar sb) {}
        });
        row.addView(slider, new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(num, new LinearLayout.LayoutParams(dp(44), -2));
        return row;
    }

    private interface ColorConsumer { void accept(int c); }
    private void showColorPicker(String title, int initial, ColorConsumer onPick) {
        FrameLayout layer = openPanel();
        LinearLayout panel = sidePanel(layer, 340);
        panel.addView(panelTitle(title));
        int[] palette = {
                0xFFFFFFFF, 0xFFF5F5F5, 0xFFCCCCCC, 0xFF999999, 0xFF666666, 0xFF000000,
                0xFFFFEB3B, 0xFFFFC107, 0xFFFF9800, 0xFFF44336, 0xFFE91E63, 0xFF9C27B0,
                0xFF2196F3, 0xFF03A9F4, 0xFF00BCD4, 0xFF4CAF50, 0xFF8BC34A, 0xFF795548};
        final int[] chosen = {initial | 0xFF000000};
        for (int r = 0; r < 3; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int i = 0; i < 6; i++) {
                final int color = palette[r * 6 + i];
                View cell = new View(this);
                cell.setBackgroundColor(color);
                cell.setOnClickListener(v -> chosen[0] = color);
                LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(0, dp(44), 1);
                cp.setMargins(dp(3), dp(3), dp(3), dp(3));
                row.addView(cell, cp);
            }
            panel.addView(row);
        }
        // whiteness / opacity slider
        panel.addView(sliderRow(I18n.t("شفافیت", "Opacity", "Непрозрачность", "الشفافية"), 0, 100, Color.alpha(initial) * 100 / 255, v -> {
            chosen[0] = (chosen[0] & 0x00FFFFFF) | ((v * 255 / 100) << 24);
        }));
        TextView ok = label(I18n.t("تأیید", "Confirm", "Подтвердить", "تأكيد"), 18, 0xFF64B5F6);
        ok.setGravity(Gravity.CENTER);
        ok.setPadding(0, dp(14), 0, dp(6));
        ok.setOnClickListener(v -> onPick.accept(chosen[0]));
        panel.addView(ok);
    }

    // ---------------- subtitles ----------------
    private void applySubtitleStyle() {
        subtitleView.setTextSize(subSize);
        subtitleView.setTextColor(subTextColor);
        subtitleView.setTypeface(subBold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        subtitleView.setShadowLayer(subBgEnabled ? 0 : 6, 0, 2, Color.BLACK);
        if (subBgEnabled) {
            GradientDrawable d = new GradientDrawable();
            d.setColor(subBgColor);
            d.setCornerRadius(0);
            subtitleView.setBackground(d);
        } else {
            subtitleView.setBackground(null);
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) subtitleView.getLayoutParams();
        lp.bottomMargin = dp(40 + subMargin * 2);
        subtitleView.setLayoutParams(lp);
    }

    private void showSubtitleText(String rawText) {
        // Sanitize at display layer: covers embedded ASS (Media3 cues may
        // carry raw drawing commands) and external files alike.
        String text = SubtitleCleaner.clean(rawText);
        if (text.isEmpty()) {
            subtitleView.setVisibility(View.GONE);
        } else {
            subtitleView.setText(text);
            subtitleView.setVisibility(View.VISIBLE);
        }
    }

    private void updateExternalSubtitle(long videoPosMs) {
        long lookup = RustCore.subtitleLookupTimeSafe(videoPosMs, subOffsetMs, subSpeedPercent);
        String text = "";
        // binary search last cue with start <= lookup
        int lo = 0, hi = extCues.size() - 1, found = -1;
        while (lo <= hi) {
            int mid = (lo + hi) / 2;
            if (extCues.get(mid).start <= lookup) { found = mid; lo = mid + 1; }
            else hi = mid - 1;
        }
        if (found >= 0 && lookup <= extCues.get(found).end) text = extCues.get(found).text;
        if (!SubtitleCleaner.clean(text).equals(subtitleView.getText().toString())) showSubtitleText(text);
    }

    private void loadExternalSubtitle(String content, String ext, String name) {
        String encoded = RustCore.parseSubtitlesSafe(content, ext);
        extCues.clear();
        for (String line : encoded.split("\n")) {
            if (line.isEmpty()) continue;
            String[] parts = line.split("\t", 3);
            if (parts.length < 3) continue;
            SubCue cue = new SubCue();
            try {
                cue.start = Long.parseLong(parts[0]);
                cue.end = Long.parseLong(parts[1]);
            } catch (NumberFormatException e) { continue; }
            cue.text = SubtitleCleaner.clean(parts[2].replace("\\n", "\n"));
            if (!cue.text.isEmpty()) extCues.add(cue); // drop drawing-only cues
        }
        extSubActive = !extCues.isEmpty();
        Toast.makeText(this, extSubActive
                ? I18n.t("زیرنویس بارگذاری شد: ", "Subtitle loaded: ", "Субтитры загружены: ", "تم تحميل الترجمة: ") + name + " (" + extCues.size() + I18n.t(" خط)", " lines)", " строк)", " سطر)")
                : I18n.t("زیرنویس خوانده نشد", "Subtitle could not be read", "Субтитры не прочитаны", "تعذرت قراءة الترجمة"), Toast.LENGTH_SHORT).show();
    }

    private String readText(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        byte[] bytes = out.toByteArray();
        String utf8 = new String(bytes, Charset.forName("UTF-8"));
        // Persian SRT files are often Windows-1256; detect replacement chars
        if (utf8.contains("\uFFFD")) {
            try { return new String(bytes, Charset.forName("windows-1256")); }
            catch (Throwable ignored) {}
        }
        return utf8;
    }

    private void autoLoadSidecarSubtitle() {
        if (current == null || current.path == null || current.path.isEmpty()) return;
        new Thread(() -> {
            try {
                File video = new File(current.path);
                String base = video.getName();
                int dot = base.lastIndexOf('.');
                if (dot > 0) base = base.substring(0, dot);
                for (String ext : new String[]{"srt", "vtt", "ass", "ssa"}) {
                    File sub = new File(video.getParent(), base + "." + ext);
                    if (sub.exists() && sub.canRead()) {
                        String content;
                        try (InputStream in = new FileInputStream(sub)) {
                            content = readText(in);
                        }
                        runOnUiThread(() -> loadExternalSubtitle(content, ext, sub.getName()));
                        return;
                    }
                }
            } catch (Throwable ignored) {}
        }).start();
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 42 && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            new Thread(() -> {
                try (InputStream in = getContentResolver().openInputStream(uri)) {
                    if (in == null) return;
                    String content = readText(in);
                    String name = uri.getLastPathSegment();
                    String ext = "srt";
                    if (name != null && name.contains("."))
                        ext = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.US);
                    final String fExt = ext, fName = name;
                    runOnUiThread(() -> loadExternalSubtitle(content, fExt, fName));
                } catch (Throwable t) {
                    runOnUiThread(() -> Toast.makeText(this, I18n.t("خواندن زیرنویس ممکن نشد", "Could not read subtitle", "Не удалось прочитать субтитры", "تعذرت قراءة الترجمة"), Toast.LENGTH_SHORT).show());
                }
            }).start();
        }
    }


    // ---- PlaybackHolder.Controller (notification / lock-screen controls) ----
    @Override public void togglePlayPause() { togglePlay(); }
    @Override public void next() { playIndex(PlaylistHolder.index + 1); }
    @Override public void previous() { playIndex(PlaylistHolder.index - 1); }
    @Override public void seekTo(long positionMs) {
        if (player != null) player.seekTo(Math.max(0, positionMs));
        updateBgService();
    }
    @Override public void stopPlayback() {
        if (player != null) player.pause();
        saveResume();
        updatePlayBtn();
    }
    @Override public boolean isPlaying() { return player != null && player.isPlaying(); }
    @Override public long positionMs() {
        return player != null ? Math.max(0, player.getCurrentPosition()) : 0;
    }
    @Override public long durationMs() {
        return player != null && player.getDuration() > 0 ? player.getDuration() : 0;
    }
    @Override public float speed() { return speed; }
    @Override public String title() { return current != null ? current.title : "MX Rust"; }
    @Override public String uri() { return current != null ? current.uri : null; }

    // ---------------- lifecycle ----------------
    @Override protected void onPause() {
        super.onPause();
        activityResumed = false;
        saveResume();
        // Leaving to the library / Home / another app must not pause or
        // stutter music (or background-play video): the foreground media
        // service keeps it alive with notification controls. Only plain
        // video without background-play pauses here.
        if (player != null && player.isPlaying()) {
            if (backgroundAllowed()) startBgService();
            else player.pause();
        } else if (backgroundAllowed()) {
            updateBgService();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        activityResumed = true;
        enterImmersive();
        layoutSurface();
    }

    @Override protected void onDestroy() {
        saveResume();
        handler.removeCallbacks(ticker);
        handler.removeCallbacks(hideRunnable);
        handler.removeCallbacks(hideLockRunnable);
        if (player != null) { player.release(); player = null; }
        if (PlaybackHolder.controller == this) PlaybackHolder.controller = null;
        stopBgService();
        super.onDestroy();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN
                || code == KeyEvent.KEYCODE_VOLUME_MUTE) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                int dir = code == KeyEvent.KEYCODE_VOLUME_UP ? AudioManager.ADJUST_RAISE
                        : code == KeyEvent.KEYCODE_VOLUME_DOWN ? AudioManager.ADJUST_LOWER
                        : AudioManager.ADJUST_TOGGLE_MUTE;
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI);
            }
            return true; // handled; does not unlock or reveal player UI
        }
        // Power button is never intercepted: screen turns off normally.
        // FLAG_KEEP_SCREEN_ON does not block power-off; onPause then pauses
        // playback (or keeps background play if that setting is on).
        return super.dispatchKeyEvent(event);
    }

    @Override public void onBackPressed() {
        if (locked) { showLockIconBriefly(); return; } // never exit/unlock by back
        if (panelLayer.getVisibility() == View.VISIBLE) { closePanel(); return; }
        saveResume();
        super.onBackPressed();
    }
}
