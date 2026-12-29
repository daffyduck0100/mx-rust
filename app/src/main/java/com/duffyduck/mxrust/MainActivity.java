package com.duffyduck.mxrust;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.LruCache;
import android.util.Size;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.webkit.MimeTypeMap;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.nio.ByteBuffer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.security.MessageDigest;

/**
 * Home screen like the reference photo: «پوشه‌ها» title, only a search button,
 * video/music folders list, circular blue resume-play button at the bottom.
 * No top chips bar, no extra buttons.
 */
public class MainActivity extends Activity {
    static final int BG = 0xFF0A1520;
    static final int TEXT = 0xFFE8EEF4;
    static final int SUB = 0xFF8FA3B8;
    static final int BLUE = 0xFF2196F3;
    static final int FOLDER_GREY = 0xFF3A4654;
    static final int FOLDER_YELLOW = 0xFFF0D27A;      // soft / mellow yellow
    static final int FOLDER_YELLOW_TAB = 0xFFDFBE5E;  // slightly deeper tab

    // Random theme (tap the empty top area of the home screen): every tap a
    // new strange palette, persisted across restarts.
    private int themeBg = BG, themeBar = 0xFF1B2A3A, themeText = TEXT,
            themeSub = SUB, themeAccent = BLUE, themeFolder = FOLDER_YELLOW,
            themeFolderTab = FOLDER_YELLOW_TAB, themeSelected = 0xFF22364E;
    private View rootView, themeSpacer;
    private TextView searchBtnView;
    private final java.util.Random themeRandom = new java.util.Random();

    static class Folder {
        String name, path;
        List<PlaylistHolder.Item> items = new ArrayList<>();
        boolean hasVideo, hasAudio;
    }

    private final List<Folder> folders = new ArrayList<>();
    private List<Folder> shownFolders = new ArrayList<>();
    private Folder openFolder = null;
    private List<PlaylistHolder.Item> shownItems = new ArrayList<>();
    private ListView list;
    private TextView titleView;
    private EditText searchBox;
    private TextView searchCloseBtn;
    private boolean searching = false;
    private String query = "";

    // ---- multi-select mode (long-press, like the MX Player photo) ----
    private LinearLayout normalHeader, selectionHeader, pickingHeader, bottomBar;
    private TextView selectionCounter, pickingTitle, resumeBtn;
    private boolean selecting = false;
    private final Set<String> selected = new LinkedHashSet<>();
    private int pickingMode = 0; // 0 none, 1 move, 2 copy
    private boolean opBusy = false;
    // pending operation waiting for the system write/delete grant (API 30+)
    private int pendingOp = 0; // 1 move, 2 rename, 3 delete
    private List<PlaylistHolder.Item> pendingItems;
    private String pendingDestRel, pendingDestPath, pendingNewName;
    private Runnable pendingAfterPermission;
    private final Map<String, String> sidecarCache = new HashMap<>();
    static final int REQ_WRITE = 1001, REQ_DELETE = 1002;

    // Thumbnails: memory cache capped ~12MB + small disk cache. Decoded at
    // 192x108 (display size, not full frame), 4 workers for visible rows and
    // 1 low-priority thread prefetching upcoming rows, never a full scan.
    static final int THUMB_W = 192, THUMB_H = 108;
    private final LruCache<String, Bitmap> thumbCache = new LruCache<String, Bitmap>(12 * 1024) {
        @Override protected int sizeOf(String key, Bitmap bmp) {
            return bmp.getByteCount() / 1024;
        }
    };
    private final Set<String> thumbInFlight = Collections.synchronizedSet(new HashSet<>());
    // Negative cache with cooldown, NOT permanent: a file that failed once
    // (decoder busy, MediaStore not indexed yet, transient IO) retries when
    // its row is seen again after the cooldown instead of staying blank
    // for the whole session.
    private final Map<String, Long> thumbFailedAt = Collections.synchronizedMap(new HashMap<>());
    // Last thumbnail outcome per file, shown in file info for diagnosis.
    private final Map<String, String> thumbDiag = Collections.synchronizedMap(new HashMap<>());
    private static final long THUMB_RETRY_MS = 10_000; // short: visible rows retry soon
    private final Map<String, List<Object[]>> thumbWaiters = new HashMap<>();
    // One bounded pool, visible rows (priority 0) jump ahead of queued
    // prefetch (priority 1) so scrolling never waits behind warm-up work.
    private final ThreadPoolExecutor thumbPool = new ThreadPoolExecutor(
            4, 4, 30, TimeUnit.SECONDS, new PriorityBlockingQueue<>(),
            r -> { Thread t = new Thread(r, "thumb"); t.setDaemon(true); return t; });
    private static class ThumbTask implements Runnable, Comparable<ThumbTask> {
        final int priority; final long seq; final Runnable body;
        ThumbTask(int priority, long seq, Runnable body) {
            this.priority = priority; this.seq = seq; this.body = body;
        }
        public void run() { body.run(); }
        public int compareTo(ThumbTask o) {
            int c = Integer.compare(priority, o.priority);
            return c != 0 ? c : Long.compare(seq, o.seq);
        }
    }
    private final java.util.concurrent.atomic.AtomicLong thumbSeq =
            new java.util.concurrent.atomic.AtomicLong();
    private void submitThumb(int priority, Runnable body) {
        thumbPool.execute(new ThumbTask(priority, thumbSeq.getAndIncrement(), body));
    }
    private boolean thumbRecentlyFailed(String key) {
        Long at = thumbFailedAt.get(key);
        return at != null && System.currentTimeMillis() - at < THUMB_RETRY_MS;
    }
    private View renameBtnView;
    private static boolean entryBannerShown;

    static String faDigits(Object o) {
        return I18n.digits(o);
    }

    /** Bidi-isolate an LTR technical segment (codec, resolution, path, units)
     *  so it reads left-to-right inside Persian/Arabic RTL text. */
    static String ltr(Object o) {
        String t = String.valueOf(o);
        return I18n.isRtl() ? "\u2066" + t + "\u2069" : t;
    }

    static String normPath(String path) {
        return path == null ? "" : path.replaceAll("/+", "/");
    }

    /** MediaStore DATE_MODIFIED is in SECONDS; normalize to ms for display.
     *  Falls back to the file itself; 0 = unknown (hide, never show 1970). */
    static long modifiedMs(PlaylistHolder.Item it) {
        long ms = 0;
        if (it.mtime > 0) ms = it.mtime < 100_000_000_000L ? it.mtime * 1000L : it.mtime;
        long floor = 946684800000L; // 2000-01-01
        if (ms < floor && it.path != null && !it.path.isEmpty()) {
            try {
                long f = new File(normPath(it.path)).lastModified();
                if (f >= floor) ms = f;
            } catch (Throwable ignored) {}
        }
        if (ms < floor || ms > System.currentTimeMillis() + 366L * 24 * 3600 * 1000) return 0;
        return ms;
    }

    static GradientDrawable rounded(int color, float radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        return d;
    }

    int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        I18n.load(this);
        getWindow().getDecorView().setLayoutDirection(I18n.layoutDirection());
        loadTheme();
        buildUi();
        reportInstallOnce();
        if (hasPermission()) loadLibrary();
        else requestPermissions(neededPermissions(), 1);
    }

    private String[] neededPermissions() {
        if (Build.VERSION.SDK_INT >= 33)
            return new String[]{Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_AUDIO};
        return new String[]{Manifest.permission.READ_EXTERNAL_STORAGE};
    }

    private boolean hasPermission() {
        for (String p : neededPermissions())
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == 7) {
            Runnable action = pendingAfterPermission;
            pendingAfterPermission = null;
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED
                    && action != null) action.run();
            else Toast.makeText(this, I18n.t("اجازه نوشتن داده نشد", "Write permission not granted", "Разрешение на запись не дано", "لم يتم منح إذن الكتابة"), Toast.LENGTH_SHORT).show();
            return;
        }
        if (hasPermission()) loadLibrary();
        else Toast.makeText(this, I18n.t("برای نمایش ویدیوها و موزیک‌ها اجازه دسترسی لازم است", "Permission is needed to show videos and music", "Нужно разрешение для показа видео и музыки", "يلزم الإذن لعرض مقاطع الفيديو والموسيقى"), Toast.LENGTH_LONG).show();
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        rootView = root;
        root.setBackgroundColor(themeBg);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        root.addView(col, new FrameLayout.LayoutParams(-1, -1));

        // Header: title + search only
        LinearLayout header = new LinearLayout(this);
        normalHeader = header;
        header.setLayoutDirection(View.LAYOUT_DIRECTION_LTR); // like MX photos
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(16), dp(14), dp(16), dp(10));
        titleView = new TextView(this);
        titleView.setText(I18n.t("پوشه‌ها", "Folders", "Папки", "المجلدات"));
        titleView.setTextColor(themeText);
        titleView.setTextSize(21);
        header.addView(titleView, new LinearLayout.LayoutParams(-2, -2));

        // Language button beside the title
        TextView langBtn = new TextView(this);
        langBtn.setText("🌐");
        langBtn.setTextSize(20);
        langBtn.setGravity(Gravity.CENTER);
        langBtn.setPadding(dp(10), dp(6), dp(6), dp(6));
        langBtn.setContentDescription(I18n.t("زبان", "Language", "Язык", "اللغة"));
        langBtn.setOnClickListener(v -> showLanguageDialog());
        header.addView(langBtn);

        // Empty top area between the title and the search icon (the red
        // rectangle in the user's photo): each tap = a new random theme.
        themeSpacer = new View(this);
        themeSpacer.setContentDescription(I18n.t("تغییر رنگ تم", "Change theme color", "Сменить цвет темы", "تغيير لون السمة"));
        themeSpacer.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            randomizeTheme();
        });
        header.addView(themeSpacer, new LinearLayout.LayoutParams(0, dp(48), 1));

        searchBox = new EditText(this);
        searchBox.setHint(I18n.t("جستجو…", "Search…", "Поиск…", "بحث…"));
        searchBox.setTextColor(themeText);
        searchBox.setHintTextColor(themeSub);
        searchBox.setSingleLine(true);
        searchBox.setBackground(rounded(themeBar, dp(20)));
        searchBox.setPadding(dp(14), dp(6), dp(14), dp(6));
        searchBox.setVisibility(View.GONE);
        searchBox.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {
                query = s.toString();
                refresh();
            }
            public void afterTextChanged(Editable s) {}
        });
        header.addView(searchBox, new LinearLayout.LayoutParams(0, dp(42), 2));

        // X button: clears + closes search, back to the folder list
        searchCloseBtn = new TextView(this);
        searchCloseBtn.setText("✕");
        searchCloseBtn.setTextColor(themeText);
        searchCloseBtn.setTextSize(20);
        searchCloseBtn.setGravity(Gravity.CENTER);
        searchCloseBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
        searchCloseBtn.setVisibility(View.GONE);
        searchCloseBtn.setOnClickListener(v -> closeSearch());
        header.addView(searchCloseBtn);

        TextView searchBtn = new TextView(this);
        searchBtnView = searchBtn;
        searchBtn.setText("⌕");
        searchBtn.setTextColor(themeText);
        searchBtn.setTextSize(24);
        searchBtn.setGravity(Gravity.CENTER);
        searchBtn.setPadding(dp(10), 0, dp(4), 0);
        searchBtn.setOnClickListener(v -> {
            if (searching) closeSearch();
            else openSearch();
        });
        header.addView(searchBtn);
        col.addView(header);
        col.addView(buildSelectionHeader());
        col.addView(buildPickingHeader());

        list = new ListView(this);
        list.setDivider(null);
        list.setBackgroundColor(themeBg);
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, pos, id) -> {
            if (pickingMode != 0) {
                Folder dest = shownFolders.get(pos);
                int mode = pickingMode;
                pickingMode = 0;
                updateSelectionUi();
                refresh();
                startMoveOrCopy(mode, dest);
            } else if (openFolder == null && query.isEmpty() && !selecting) {
                openFolder = shownFolders.get(pos);
                titleView.setText(openFolder.name);
                refresh();
            } else if (selecting) {
                toggleSelected(shownItems.get(pos));
            } else {
                play(shownItems, pos);
            }
        });
        list.setOnItemLongClickListener((parent, view, pos, id) -> {
            if (pickingMode != 0 || showingFolders()) return false;
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            if (!selecting) enterSelection(shownItems.get(pos));
            else toggleSelected(shownItems.get(pos));
            return true;
        });
        list.setOnScrollListener(new android.widget.AbsListView.OnScrollListener() {
            public void onScrollStateChanged(android.widget.AbsListView v, int state) {}
            public void onScroll(android.widget.AbsListView v, int first, int visible, int total) {
                if (!showingFolders() && visible > 0)
                    prefetchThumbs(first + visible, 16);
            }
        });
        col.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        col.addView(buildBottomBar());

        // Circular blue resume-play button (bottom, like photo)
        TextView resume = new TextView(this);
        resumeBtn = resume;
        resume.setText("▶");
        resume.setTextColor(Color.WHITE);
        resume.setTextSize(26);
        resume.setGravity(Gravity.CENTER);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(themeAccent);
        resume.setBackground(circle);
        resume.setElevation(dp(6));
        FrameLayout.LayoutParams rp = new FrameLayout.LayoutParams(dp(64), dp(64));
        rp.gravity = Gravity.BOTTOM | Gravity.RIGHT; // bottom-right like photo
        rp.setMargins(dp(20), dp(20), dp(20), dp(24));
        resume.setOnClickListener(v -> resumeLast());
        root.addView(resume, rp);

        setContentView(root);
        showEntryBanner(root);
    }

    /** Anonymous first-launch install ping via the existing Cloudflare
     *  Worker (bot token stays a Worker secret, NEVER in this APK).
     *  Same payload shape as AI Command, version prefixed mx- so the
     *  two apps are distinguishable; no identifiers. */
    private void reportInstallOnce() {
        android.content.SharedPreferences prefs = getSharedPreferences("report", MODE_PRIVATE);
        if (prefs.getBoolean("reported", false)) return;
        new Thread(() -> {
            try {
                java.net.HttpURLConnection conn = (java.net.HttpURLConnection)
                        new java.net.URL("https://linuxcmd-report.duffyduck.workers.dev/ping")
                                .openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                String body = "{\"app\":\"mx-rust\",\"v\":\"mx-1.4.1\",\"android\":\""
                        + android.os.Build.VERSION.RELEASE
                        + "\",\"lang\":\"" + java.util.Locale.getDefault().getLanguage() + "\"}";
                conn.getOutputStream().write(body.getBytes("UTF-8"));
                if (conn.getResponseCode() == 200)
                    prefs.edit().putBoolean("reported", true).apply();
                conn.disconnect();
            } catch (Exception ignored) {
                // offline: retry next launch
            }
        }).start();
    }

    /** Short entry message, once per app launch, auto-dismiss 5s,
     *  tap opens the link. Non-blocking overlay at the bottom. */
    private void showEntryBanner(FrameLayout root) {
        if (entryBannerShown) return;
        entryBannerShown = true;
        TextView banner = new TextView(this);
        banner.setText("t.me/WhatWe_N");
        banner.setTextColor(Color.WHITE);
        banner.setTextSize(15);
        banner.setGravity(Gravity.CENTER);
        banner.setPadding(dp(18), dp(10), dp(18), dp(10));
        banner.setBackground(rounded(0xE6222222, dp(20)));
        banner.setElevation(dp(8));
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(-2, -2);
        bp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        bp.setMargins(dp(20), dp(20), dp(20), dp(104));
        banner.setOnClickListener(v -> {
            try {
                startActivity(new android.content.Intent(
                        android.content.Intent.ACTION_VIEW,
                        Uri.parse("https://t.me/WhatWe_N")));
            } catch (Throwable ignored) {}
        });
        root.addView(banner, bp);
        banner.postDelayed(() -> {
            banner.animate().alpha(0f).setDuration(300)
                    .withEndAction(() -> root.removeView(banner)).start();
        }, 5000);
    }

    // ---------------- multi-select UI (like the reference photo) ----------------
    // Top bar: X | «N / total انتخاب شده» | play | info. The red-scribbled
    // top-right icon of the photo does not exist.
    private View buildSelectionHeader() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(themeBar);
        bar.setPadding(dp(6), dp(8), dp(10), dp(8));
        bar.setVisibility(View.GONE);

        TextView close = barText("✕", 22);
        close.setContentDescription(I18n.t("بستن انتخاب", "Close selection", "Закрыть выбор", "إغلاق التحديد"));
        close.setOnClickListener(v -> exitSelection());
        bar.addView(close);

        selectionCounter = new TextView(this);
        selectionCounter.setTextColor(themeText);
        selectionCounter.setTextSize(18);
        selectionCounter.setGravity(Gravity.CENTER_VERTICAL);
        bar.addView(selectionCounter, new LinearLayout.LayoutParams(0, -2, 1));

        TextView play = barText("▶", 22);
        play.setContentDescription(I18n.t("پخش انتخاب‌شده‌ها", "Play selected", "Воспроизвести выбранное", "تشغيل المحدد"));
        play.setOnClickListener(v -> playSelected());
        bar.addView(play);

        TextView info = new TextView(this);
        info.setText("i");
        info.setTextColor(themeBar);
        info.setTextSize(17);
        info.setTypeface(Typeface.DEFAULT_BOLD);
        info.setGravity(Gravity.CENTER);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(Color.WHITE);
        info.setBackground(circle);
        info.setContentDescription(I18n.t("اطلاعات", "Info", "Информация", "معلومات"));
        info.setOnClickListener(v -> showInfo());
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(30), dp(30));
        ip.setMargins(dp(14), 0, dp(4), 0);
        bar.addView(info, ip);

        selectionHeader = bar;
        return bar;
    }

    private TextView barText(String glyph, int size) {
        TextView t = new TextView(this);
        t.setText(glyph);
        t.setTextColor(themeText);
        t.setTextSize(size);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(14), dp(6), dp(14), dp(6));
        return t;
    }

    // Destination picker header: X + prompt; the list below shows home folders.
    private View buildPickingHeader() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(themeBar);
        bar.setPadding(dp(6), dp(8), dp(16), dp(8));
        bar.setVisibility(View.GONE);
        TextView close = barText("✕", 22);
        close.setContentDescription(I18n.t("لغو", "Cancel", "Отмена", "إلغاء"));
        close.setOnClickListener(v -> {
            pickingMode = 0;
            updateSelectionUi();
            refresh();
        });
        bar.addView(close);
        pickingTitle = new TextView(this);
        pickingTitle.setTextColor(themeText);
        pickingTitle.setTextSize(19);
        bar.addView(pickingTitle, new LinearLayout.LayoutParams(0, -2, 1));
        pickingHeader = bar;
        return bar;
    }

    // Bottom bar, from the left like the photo: select-all, move, copy,
    // rename (pencil), delete (trash). The two red-scribbled icons of the
    // photo (playlist / share) do not exist.
    private View buildBottomBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(themeBar);
        bar.setPadding(dp(8), dp(4), dp(8), dp(10));
        bar.setVisibility(View.GONE);
        bar.addView(bottomBtn(IconView.CHECK, I18n.t("انتخاب همه", "Select all", "Выбрать все", "تحديد الكل"), v -> selectAll()));
        bar.addView(bottomBtn(IconView.MOVE, I18n.t("انتقال", "Move", "Переместить", "نقل"), v -> startPicking(1)));
        bar.addView(bottomBtn(IconView.COPY, I18n.t("کپی", "Copy", "Копировать", "نسخ"), v -> startPicking(2)));
        renameBtnView = bottomBtn(IconView.PENCIL, I18n.t("تغییر نام", "Rename", "Переименовать", "إعادة تسمية"), v -> renameSelected());
        bar.addView(renameBtnView);
        bar.addView(bottomBtn(IconView.TRASH, I18n.t("حذف", "Delete", "Удалить", "حذف"), v -> deleteSelected()));
        bottomBar = bar;
        return bar;
    }

    private View bottomBtn(int kind, String desc, View.OnClickListener l) {
        IconView icon = new IconView(this, kind);
        icon.setContentDescription(desc);
        icon.setOnClickListener(l);
        icon.setPadding(dp(10), dp(10), dp(10), dp(10));
        icon.setLayoutParams(new LinearLayout.LayoutParams(0, dp(56), 1));
        return icon;
    }

    /** Simple white stroke icons drawn by hand (no emoji, no extra assets). */
    class IconView extends View {
        static final int CHECK = 0, MOVE = 1, COPY = 2, PENCIL = 3, TRASH = 4;
        private final int kind;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        IconView(android.content.Context ctx, int kind) {
            super(ctx);
            this.kind = kind;
            paint.setColor(themeText);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(2.2f));
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            float w = getWidth(), h = getHeight();
            float cx = w / 2f, cy = h / 2f, s = Math.min(w, h) * 0.30f;
            Path p = new Path();
            switch (kind) {
                case CHECK:
                    p.moveTo(cx - s, cy + s * 0.1f);
                    p.lineTo(cx - s * 0.25f, cy + s * 0.8f);
                    p.lineTo(cx + s * 1.05f, cy - s * 0.8f);
                    c.drawPath(p, paint);
                    break;
                case MOVE: // four arrows
                    for (int i = 0; i < 4; i++) {
                        float dx = (i == 0) ? 1 : (i == 1) ? -1 : 0;
                        float dy = (i == 2) ? 1 : (i == 3) ? -1 : 0;
                        float ex = cx + dx * s * 1.15f, ey = cy + dy * s * 1.15f;
                        c.drawLine(cx, cy, ex, ey, paint);
                        float px = dy, py = dx; // perpendicular
                        c.drawLine(ex, ey, ex - dx * s * 0.45f + px * s * 0.35f,
                                ey - dy * s * 0.45f + py * s * 0.35f, paint);
                        c.drawLine(ex, ey, ex - dx * s * 0.45f - px * s * 0.35f,
                                ey - dy * s * 0.45f - py * s * 0.35f, paint);
                    }
                    break;
                case COPY: // two overlapping sheets
                    c.drawRoundRect(cx - s * 0.95f, cy - s * 0.55f, cx + s * 0.35f, cy + s * 1.0f,
                            dp(3), dp(3), paint);
                    p.moveTo(cx - s * 0.35f, cy - s * 0.55f);
                    p.lineTo(cx - s * 0.35f, cy - s * 1.0f);
                    p.lineTo(cx + s * 0.95f, cy - s * 1.0f);
                    p.lineTo(cx + s * 0.95f, cy + s * 0.55f);
                    p.lineTo(cx + s * 0.35f, cy + s * 0.55f);
                    c.drawPath(p, paint);
                    break;
                case PENCIL:
                    p.moveTo(cx - s * 0.85f, cy + s * 0.85f);
                    p.lineTo(cx - s * 0.55f, cy + s * 0.35f);
                    p.lineTo(cx + s * 0.55f, cy - s * 0.75f);
                    p.lineTo(cx + s * 0.85f, cy - s * 0.45f);
                    p.lineTo(cx - s * 0.25f, cy + s * 0.65f);
                    p.close();
                    c.drawPath(p, paint);
                    c.drawLine(cx + s * 0.35f, cy - s * 0.95f, cx + s * 0.95f, cy - s * 0.35f, paint);
                    break;
                case TRASH:
                    c.drawLine(cx - s * 1.05f, cy - s * 0.75f, cx + s * 1.05f, cy - s * 0.75f, paint);
                    p.moveTo(cx - s * 0.35f, cy - s * 0.75f);
                    p.lineTo(cx - s * 0.25f, cy - s * 1.05f);
                    p.lineTo(cx + s * 0.25f, cy - s * 1.05f);
                    p.lineTo(cx + s * 0.35f, cy - s * 0.75f);
                    c.drawPath(p, paint);
                    p.reset();
                    p.moveTo(cx - s * 0.8f, cy - s * 0.45f);
                    p.lineTo(cx - s * 0.62f, cy + s * 1.0f);
                    p.lineTo(cx + s * 0.62f, cy + s * 1.0f);
                    p.lineTo(cx + s * 0.8f, cy - s * 0.45f);
                    c.drawPath(p, paint);
                    c.drawLine(cx - s * 0.3f, cy - s * 0.15f, cx - s * 0.22f, cy + s * 0.7f, paint);
                    c.drawLine(cx + s * 0.3f, cy - s * 0.15f, cx + s * 0.22f, cy + s * 0.7f, paint);
                    break;
            }
        }
    }

    private boolean showingFolders() {
        return pickingMode != 0 || (openFolder == null && query.isEmpty());
    }

    private void enterSelection(PlaylistHolder.Item it) {
        selecting = true;
        selected.clear();
        selected.add(it.uri);
        updateSelectionUi();
    }

    private void exitSelection() {
        selecting = false;
        pickingMode = 0;
        selected.clear();
        updateSelectionUi();
        refresh();
    }

    private void toggleSelected(PlaylistHolder.Item it) {
        if (!selected.remove(it.uri)) selected.add(it.uri);
        updateSelectionUi();
    }

    private void updateSelectionUi() {
        boolean picking = pickingMode != 0;
        normalHeader.setVisibility(selecting || picking ? View.GONE : View.VISIBLE);
        selectionHeader.setVisibility(selecting && !picking ? View.VISIBLE : View.GONE);
        pickingHeader.setVisibility(picking ? View.VISIBLE : View.GONE);
        bottomBar.setVisibility(selecting && !picking ? View.VISIBLE : View.GONE);
        if (resumeBtn != null)
            resumeBtn.setVisibility(selecting || picking ? View.GONE : View.VISIBLE);
        if (renameBtnView != null)
            renameBtnView.setAlpha(selected.size() == 1 ? 1f : 0.35f); // greyed like MX
        selectionCounter.setText(faDigits(selected.size()) + " / "
                + faDigits(shownItems.size()) + I18n.t(" انتخاب شده", " selected", " выбрано", " تم اختيارها"));
        adapter.notifyDataSetChanged();
    }

    private List<PlaylistHolder.Item> selectedItems() {
        List<PlaylistHolder.Item> out = new ArrayList<>();
        for (PlaylistHolder.Item it : shownItems)
            if (selected.contains(it.uri)) out.add(it);
        return out;
    }

    private void selectAll() {
        boolean all = !shownItems.isEmpty();
        for (PlaylistHolder.Item it : shownItems)
            if (!selected.contains(it.uri)) { all = false; break; }
        if (all) {
            for (PlaylistHolder.Item it : shownItems) selected.remove(it.uri);
        } else {
            for (PlaylistHolder.Item it : shownItems) selected.add(it.uri);
        }
        updateSelectionUi();
    }

    private void playSelected() {
        List<PlaylistHolder.Item> items = selectedItems();
        if (items.isEmpty()) {
            Toast.makeText(this, I18n.t("چیزی انتخاب نشده است", "Nothing selected", "Ничего не выбрано", "لم يتم تحديد شيء"), Toast.LENGTH_SHORT).show();
            return;
        }
        play(items, 0);
    }

    private String formatSize(long bytes) {
        if (bytes < 1024) return faDigits(bytes) + I18n.t(" بایت", " bytes", " байт", " بايت");
        if (bytes < 1024 * 1024) return faDigits(Math.round(bytes / 1024.0)) + I18n.t(" کیلوبایت", " KB", " КБ", " كيلوبايت");
        if (bytes < 1024L * 1024 * 1024)
            return faDigits(String.format(Locale.US, "%.1f", bytes / 1048576.0)) + I18n.t(" مگابایت", " MB", " МБ", " ميغابايت");
        return faDigits(String.format(Locale.US, "%.2f", bytes / 1073741824.0)) + I18n.t(" گیگابایت", " GB", " ГБ", " غيغابايت");
    }

    private void showInfo() {
        List<PlaylistHolder.Item> items = selectedItems();
        if (items.isEmpty()) {
            Toast.makeText(this, I18n.t("چیزی انتخاب نشده است", "Nothing selected", "Ничего не выбрано", "لم يتم تحديد شيء"), Toast.LENGTH_SHORT).show();
            return;
        }
        StringBuilder msg = new StringBuilder();
        if (items.size() > 1) {
            long size = 0, dur = 0;
            for (PlaylistHolder.Item it : items) { size += it.size; dur += it.durationMs; }
            msg.append(faDigits(items.size())).append(I18n.t(" فایل انتخاب شده\n\n", " files selected\n\n", " файлов выбрано\n\n", " ملف محدد\n\n"));
            msg.append(I18n.t("حجم کل: ", "Total size: ", "Общий размер: ", "الحجم الكلي: ")).append(formatSize(size)).append("\n");
            if (dur > 0)
                msg.append(I18n.t("مدت کل: ", "Total duration: ", "Общая длительность: ", "المدة الكلية: ")).append(faDigits(RustCore.formatTimeSafe(dur)));
            new AlertDialog.Builder(this)
                    .setTitle(I18n.t("اطلاعات", "Info", "Информация", "معلومات"))
                    .setMessage(msg.toString())
                    .setPositiveButton(I18n.t("بستن", "Close", "Закрыть", "إغلاق"), null)
                    .show();
            return;
        }
        PlaylistHolder.Item it = items.get(0);
        msg.append(ltr(it.title)).append("\n\n");
        msg.append(I18n.t("قالب فایل: ", "Container: ", "Контейнер: ", "الحاوية: ")).append(ltr(CodecNames.container(it.title))).append("\n");
        msg.append(I18n.t("حجم: ", "Size: ", "Размер: ", "الحجم: ")).append(formatSize(it.size)).append("\n");
        if (it.durationMs > 0) {
            msg.append(I18n.t("مدت: ", "Duration: ", "Длительность: ", "المدة: ")).append(ltr(faDigits(RustCore.formatTimeSafe(it.durationMs)))).append("\n");
            if (it.size > 0)
                msg.append(I18n.t("نرخ بیت کلی: ", "Overall bitrate: ", "Общий битрейт: ", "معدل البت الكلي: "))
                   .append(ltr(faDigits(Math.round(it.size * 8.0 / it.durationMs)) + " kb/s")).append("\n");
        }
        msg.append(I18n.t("نوع: ", "Type: ", "Тип: ", "النوع: ")).append(it.audio ? I18n.t("موزیک", "music", "музыка", "موسيقى") : I18n.t("ویدیو", "video", "видео", "فيديو")).append("\n");
        long modMs = modifiedMs(it);
        if (modMs > 0)
            msg.append(I18n.t("تاریخ تغییر: ", "Modified: ", "Изменён: ", "تاريخ التعديل: "))
               .append(ltr(faDigits(new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new java.util.Date(modMs))))).append("\n");
        if (it.path != null && !it.path.isEmpty())
            msg.append(I18n.t("مسیر: ", "Path: ", "Путь: ", "المسار: ")).append(ltr(normPath(it.path))).append("\n");
        String td = thumbDiag.get(thumbKey(it));
        if (td != null && !it.audio)
            msg.append(I18n.t("بندانگشتی: ", "Thumbnail: ", "Миниатюра: ", "الصورة المصغرة: ")).append(ltr(td)).append("\n");
        final String base = msg.toString();
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(I18n.t("اطلاعات", "Info", "Информация", "معلومات"))
                .setMessage(base + "\n" + I18n.t("در حال خواندن کدک‌ها…", "Reading codecs…", "Чтение кодеков…", "جارٍ قراءة الكودكات…"))
                .setPositiveButton(I18n.t("بستن", "Close", "Закрыть", "إغلاق"), null)
                .show();
        // Codec/track extraction off the UI thread; dialog fills in when ready.
        new Thread(() -> {
            String extra = probeFileInfo(it);
            runOnUiThread(() -> {
                if (dialog.isShowing() && !isFinishing() && !isDestroyed())
                    dialog.setMessage(base + extra);
            });
        }).start();
    }

    private String fmtBitrate(int bps) {
        if (bps <= 0) return "";
        return bps >= 1000000
                ? String.format(Locale.US, "%.1f Mb/s", bps / 1000000.0)
                : Math.round(bps / 1000.0) + " kb/s";
    }

    /** Best-effort codec/track metadata via MediaExtractor + retriever tags. */
    private String probeFileInfo(PlaylistHolder.Item it) {
        StringBuilder out = new StringBuilder();
        int subTracks = 0;
        StringBuilder subInfo = new StringBuilder();
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(this, Uri.parse(it.uri), null);
            int vNum = 0, aNum = 0;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat mf = ex.getTrackFormat(i);
                String mime = mf.getString(MediaFormat.KEY_MIME);
                if (mime == null) continue;
                String codecs = mf.containsKey("codecs") ? mf.getString("codecs") : null;
                String name = CodecNames.friendly(mime, codecs);
                String lang = mf.containsKey(MediaFormat.KEY_LANGUAGE) ? mf.getString(MediaFormat.KEY_LANGUAGE) : null;
                if (CodecNames.isVideo(mime)) {
                    vNum++;
                    out.append("\n").append(I18n.t("ویدیو", "Video", "Видео", "الفيديو"));
                    if (ex.getTrackCount() > 2) out.append(' ').append(faDigits(vNum));
                    out.append(": ").append(ltr(name));
                    if (mf.containsKey(MediaFormat.KEY_WIDTH)) {
                        int w = mf.getInteger(MediaFormat.KEY_WIDTH), h = mf.getInteger(MediaFormat.KEY_HEIGHT);
                        String res = faDigits(w) + "x" + faDigits(h);
                        if (h > 0) res += " (" + faDigits(String.format(Locale.US, "%.2f:1", (double) w / h)) + ")";
                        out.append(" — ").append(ltr(res));
                    }
                    if (mf.containsKey(MediaFormat.KEY_FRAME_RATE))
                        out.append(" — ").append(ltr(faDigits(Math.round(mf.getFloat(MediaFormat.KEY_FRAME_RATE))) + " fps"));
                    if (mf.containsKey(MediaFormat.KEY_BIT_RATE)) {
                        String br = fmtBitrate(mf.getInteger(MediaFormat.KEY_BIT_RATE));
                        if (!br.isEmpty()) out.append(" — ").append(ltr(faDigits(br)));
                    }
                    if (mf.containsKey(MediaFormat.KEY_PROFILE))
                        out.append(" — ").append(I18n.t("پروفایل ", "profile ", "профиль ", "الملف ")).append(faDigits(mf.getInteger(MediaFormat.KEY_PROFILE)));
                    out.append("\n");
                } else if (CodecNames.isAudio(mime)) {
                    aNum++;
                    out.append("\n").append(I18n.t("صدا", "Audio", "Аудио", "الصوت")).append(' ').append(faDigits(aNum)).append(": ").append(ltr(name));
                    if (mf.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                        out.append(" — ").append(faDigits(mf.getInteger(MediaFormat.KEY_CHANNEL_COUNT))).append(I18n.t(" کانال", " ch", " кан.", " قناة"));
                    if (mf.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                        out.append(" — ").append(ltr(faDigits(mf.getInteger(MediaFormat.KEY_SAMPLE_RATE)) + " Hz"));
                    if (mf.containsKey(MediaFormat.KEY_BIT_RATE)) {
                        String br = fmtBitrate(mf.getInteger(MediaFormat.KEY_BIT_RATE));
                        if (!br.isEmpty()) out.append(" — ").append(ltr(faDigits(br)));
                    }
                    if (lang != null && !lang.isEmpty() && !"und".equals(lang))
                        out.append(" — ").append(ltr(lang));
                    out.append("\n");
                } else if (mime.startsWith("text/") || mime.contains("subtitle") || mime.contains("pgs") || mime.contains("vobsub")) {
                    subTracks++;
                    if (subInfo.length() > 0) subInfo.append(", ");
                    subInfo.append(mime);
                    if (lang != null && !lang.isEmpty() && !"und".equals(lang)) subInfo.append(" (").append(lang).append(')');
                }
            }
        } catch (Throwable ignored) {
            // unreadable container: fields above still shown, note it below
            if (out.length() == 0)
                out.append("\n").append(I18n.t("کدک این فایل خوانده نشد.", "Could not read this file's codecs.", "Не удалось прочитать кодеки файла.", "تعذرت قراءة كودكات هذا الملف.")).append("\n");
        } finally {
            ex.release();
        }
        if (subTracks > 0)
            out.append("\n").append(I18n.t("زیرنویس داخلی: ", "Embedded subtitles: ", "Встроенные субтитры: ", "الترجمة المدمجة: "))
               .append(faDigits(subTracks)).append(" — ").append(ltr(subInfo.toString())).append("\n");
        // sidecar subtitle next to the file
        if (it.path != null && !it.path.isEmpty()) {
            int dot = it.path.lastIndexOf('.');
            if (dot > 0) {
                for (String ext : new String[]{".srt", ".vtt", ".ass", ".ssa"}) {
                    if (new File(normPath(it.path).substring(0, normPath(it.path).lastIndexOf('.')) + ext).exists()) {
                        out.append("\n").append(I18n.t("زیرنویس کنار فایل: ", "Sidecar subtitle: ", "Субтитры рядом с файлом: ", "ترجمة بجانب الملف: "))
                           .append(ltr(ext.substring(1).toUpperCase(Locale.US))).append("\n");
                        break;
                    }
                }
            }
        }
        // music tags
        if (it.audio) {
            MediaMetadataRetriever r = new MediaMetadataRetriever();
            try {
                r.setDataSource(this, Uri.parse(it.uri));
                String title = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
                String artist = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
                String album = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM);
                if (title != null && !title.isEmpty()) out.append("\n").append(I18n.t("عنوان: ", "Title: ", "Название: ", "العنوان: ")).append(title);
                if (artist != null && !artist.isEmpty()) out.append("\n").append(I18n.t("خواننده: ", "Artist: ", "Исполнитель: ", "الفنان: ")).append(artist);
                if (album != null && !album.isEmpty()) out.append("\n").append(I18n.t("آلبوم: ", "Album: ", "Альбом: ", "الألبوم: ")).append(album);
                String br = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE);
                if (br != null && out.indexOf("kb/s") < 0 && out.indexOf("Mb/s") < 0) {
                    try {
                        String f = fmtBitrate(Integer.parseInt(br));
                        if (!f.isEmpty()) out.append("\n").append(I18n.t("نرخ بیت: ", "Bitrate: ", "Битрейт: ", "معدل البت: ")).append(ltr(faDigits(f)));
                    } catch (NumberFormatException ignored) {}
                }
            } catch (Throwable ignored) {
            } finally {
                try { r.release(); } catch (Throwable ignored) {}
            }
        }
        return out.toString();
    }

    // ---------------- file operations ----------------
    private void startPicking(int mode) {
        if (opBusy) return;
        if (selectedItems().isEmpty()) {
            Toast.makeText(this, I18n.t("چیزی انتخاب نشده است", "Nothing selected", "Ничего не выбрано", "لم يتم تحديد شيء"), Toast.LENGTH_SHORT).show();
            return;
        }
        pickingMode = mode;
        pickingTitle.setText(mode == 1
                ? I18n.t("انتقال به کدام پوشه؟", "Move to which folder?", "В какую папку переместить?", "النقل إلى أي مجلد؟") : I18n.t("کپی به کدام پوشه؟", "Copy to which folder?", "В какую папку скопировать?", "النسخ إلى أي مجلد؟"));
        updateSelectionUi();
        refresh();
    }

    /** Split an absolute folder path into {volume, relativePath} for MediaStore. */
    private String[] splitVolume(String absPath) {
        if (absPath == null) return new String[]{"primary", ""};
        String p = absPath;
        if (p.startsWith("/storage/emulated/0/"))
            return new String[]{"primary", p.substring("/storage/emulated/0/".length())};
        if (p.equals("/storage/emulated/0") || p.equals("/sdcard"))
            return new String[]{"primary", ""};
        if (p.startsWith("/sdcard/"))
            return new String[]{"primary", p.substring("/sdcard/".length())};
        if (p.startsWith("/storage/")) {
            String rest = p.substring("/storage/".length());
            int slash = rest.indexOf('/');
            if (slash > 0)
                return new String[]{rest.substring(0, slash), rest.substring(slash + 1)};
            return new String[]{rest, ""};
        }
        return new String[]{"primary", p.startsWith("/") ? p.substring(1) : p};
    }

    private void startMoveOrCopy(int mode, Folder dest) {
        List<PlaylistHolder.Item> items = selectedItems();
        if (items.isEmpty()) return;
        String[] vr = splitVolume(dest.path);
        if (mode == 2) {
            doCopy(items, dest, vr);
            return;
        }
        // move: drop items already in the destination folder
        List<PlaylistHolder.Item> todo = new ArrayList<>();
        for (PlaylistHolder.Item it : items) {
            String parent = it.path != null ? new File(it.path).getParent() : null;
            if (parent == null || !parent.equals(dest.path)) todo.add(it);
        }
        if (todo.isEmpty()) {
            Toast.makeText(this, I18n.t("فایل‌ها همین‌جا هستند", "Files are already here", "Файлы уже здесь", "الملفات موجودة هنا بالفعل"), Toast.LENGTH_SHORT).show();
            return;
        }
        if (Build.VERSION.SDK_INT >= 30) {
            // scoped storage: system dialog grants write access to these files
            pendingOp = 1;
            pendingItems = todo;
            pendingDestRel = vr[1];
            pendingDestPath = dest.path;
            List<Uri> uris = new ArrayList<>();
            for (PlaylistHolder.Item it : todo) uris.add(Uri.parse(it.uri));
            try {
                startIntentSenderForResult(
                        MediaStore.createWriteRequest(getContentResolver(), uris).getIntentSender(),
                        REQ_WRITE, null, 0, 0, 0);
            } catch (Throwable t) {
                pendingOp = 0;
                Toast.makeText(this, I18n.t("انتقال ممکن نشد", "Move failed", "Не удалось переместить", "تعذر النقل"), Toast.LENGTH_SHORT).show();
            }
        } else {
            ensureWritePermission(() -> doMove(todo, vr[1], dest.path));
        }
    }

    private void doMove(List<PlaylistHolder.Item> items, String destRel, String destPath) {
        opBusy = true;
        Toast.makeText(this, I18n.t("در حال انتقال…", "Moving…", "Перемещение…", "جارٍ النقل…"), Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            int ok = 0;
            for (PlaylistHolder.Item it : items) {
                boolean done = false;
                if (Build.VERSION.SDK_INT >= 29) {
                    try {
                        ContentValues cv = new ContentValues();
                        cv.put(MediaStore.MediaColumns.RELATIVE_PATH,
                                destRel.isEmpty() ? "/" : destRel + "/");
                        done = getContentResolver().update(Uri.parse(it.uri), cv, null, null) > 0;
                    } catch (Throwable ignored) {}
                }
                if (!done && it.path != null && !it.path.isEmpty()) {
                    // legacy direct rename (pre-scoped-storage / writable paths)
                    try {
                        File src = new File(it.path);
                        File dst = new File(destPath, src.getName());
                        if (src.renameTo(dst)) {
                            ContentValues cv = new ContentValues();
                            cv.put(MediaStore.MediaColumns.DATA, dst.getAbsolutePath());
                            try {
                                getContentResolver().update(Uri.parse(it.uri), cv, null, null);
                            } catch (Throwable ignored) {}
                            done = true;
                        }
                    } catch (Throwable ignored) {}
                }
                if (done) {
                    ok++;
                    moveSidecar(it, destPath, null);
                }
            }
            final int okCount = ok, total = items.size();
            runOnUiThread(() -> {
                opBusy = false;
                Toast.makeText(this, okCount == total
                        ? faDigits(okCount) + I18n.t(" فایل منتقل شد", " files moved", " файлов перемещено", " ملف تم نقله")
                        : faDigits(okCount) + I18n.t(" از ", " of ", " из ", " من ") + faDigits(total) + I18n.t(" فایل منتقل شد", " files moved", " файлов перемещено", " ملف تم نقله"),
                        Toast.LENGTH_LONG).show();
                exitSelection();
                loadLibrary();
            });
        }).start();
    }

    private void doCopy(List<PlaylistHolder.Item> items, Folder dest, String[] vr) {
        opBusy = true;
        Toast.makeText(this, I18n.t("در حال کپی…", "Copying…", "Копирование…", "جارٍ النسخ…"), Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            int ok = 0;
            for (PlaylistHolder.Item it : items) {
                Uri newUri = null;
                try {
                    Uri collection;
                    if (Build.VERSION.SDK_INT >= 29) {
                        collection = it.audio
                                ? MediaStore.Audio.Media.getContentUri(vr[0])
                                : MediaStore.Video.Media.getContentUri(vr[0]);
                    } else {
                        collection = it.audio
                                ? MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                                : MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
                    }
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.MediaColumns.DISPLAY_NAME, it.title);
                    String ext = "";
                    int dot = it.title.lastIndexOf('.');
                    if (dot > 0) ext = it.title.substring(dot + 1).toLowerCase(Locale.US);
                    String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                    if (mime != null) cv.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                    if (Build.VERSION.SDK_INT >= 29) {
                        cv.put(MediaStore.MediaColumns.RELATIVE_PATH,
                                vr[1].isEmpty() ? "/" : vr[1] + "/");
                        cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
                    } else if (dest.path != null) {
                        cv.put(MediaStore.MediaColumns.DATA,
                                new File(dest.path, it.title).getAbsolutePath());
                    }
                    newUri = getContentResolver().insert(collection, cv);
                    if (newUri == null) continue;
                    try (InputStream in = getContentResolver().openInputStream(Uri.parse(it.uri));
                         OutputStream out = getContentResolver().openOutputStream(newUri)) {
                        if (in == null || out == null) throw new java.io.IOException("stream");
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    }
                    if (Build.VERSION.SDK_INT >= 29) {
                        ContentValues done = new ContentValues();
                        done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                        getContentResolver().update(newUri, done, null, null);
                    }
                    ok++;
                    copySidecar(it, dest.path);
                } catch (Throwable t) {
                    if (newUri != null) {
                        try { getContentResolver().delete(newUri, null, null); }
                        catch (Throwable ignored) {}
                    }
                }
            }
            final int okCount = ok, total = items.size();
            runOnUiThread(() -> {
                opBusy = false;
                Toast.makeText(this, okCount == total
                        ? faDigits(okCount) + I18n.t(" فایل کپی شد", " files copied", " файлов скопировано", " ملف تم نسخه")
                        : faDigits(okCount) + I18n.t(" از ", " of ", " из ", " من ") + faDigits(total) + I18n.t(" فایل کپی شد", " files copied", " файлов скопировано", " ملف تم نسخه"),
                        Toast.LENGTH_LONG).show();
                exitSelection();
                loadLibrary();
            });
        }).start();
    }

    private void renameSelected() {
        if (opBusy) return;
        List<PlaylistHolder.Item> items = selectedItems();
        if (items.isEmpty()) {
            Toast.makeText(this, I18n.t("چیزی انتخاب نشده است", "Nothing selected", "Ничего не выбрано", "لم يتم تحديد شيء"), Toast.LENGTH_SHORT).show();
            return;
        }
        if (items.size() > 1) {
            Toast.makeText(this, I18n.t("برای تغییر نام فقط یک فایل انتخاب کنید", "Select only one file to rename", "Выберите только один файл для переименования", "حدد ملفًا واحدًا فقط لإعادة التسمية"), Toast.LENGTH_SHORT).show();
            return;
        }
        PlaylistHolder.Item it = items.get(0);
        EditText input = new EditText(this);
        input.setText(it.title);
        input.setSingleLine(true);
        int dot = it.title.lastIndexOf('.');
        if (dot > 0) input.setSelection(0, dot);
        int pad = dp(20);
        input.setPadding(pad, dp(14), pad, dp(6));
        new AlertDialog.Builder(this)
                .setTitle(I18n.t("تغییر نام", "Rename", "Переименовать", "إعادة تسمية"))
                .setView(input)
                .setPositiveButton(I18n.t("تأیید", "Confirm", "Подтвердить", "تأكيد"), (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty() || name.contains("/")) {
                        Toast.makeText(this, I18n.t("نام معتبر نیست", "Invalid name", "Недопустимое имя", "الاسم غير صالح"), Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (name.equals(it.title)) return;
                    if (Build.VERSION.SDK_INT >= 30) {
                        pendingOp = 2;
                        pendingItems = items;
                        pendingNewName = name;
                        List<Uri> uris = new ArrayList<>();
                        uris.add(Uri.parse(it.uri));
                        try {
                            startIntentSenderForResult(
                                    MediaStore.createWriteRequest(getContentResolver(), uris)
                                            .getIntentSender(),
                                    REQ_WRITE, null, 0, 0, 0);
                        } catch (Throwable t) {
                            pendingOp = 0;
                            Toast.makeText(this, I18n.t("تغییر نام ممکن نشد", "Rename failed", "Не удалось переименовать", "تعذرت إعادة التسمية"), Toast.LENGTH_SHORT).show();
                        }
                    } else {
                        ensureWritePermission(() -> doRename(it, name));
                    }
                })
                .setNegativeButton(I18n.t("لغو", "Cancel", "Отмена", "إلغاء"), null)
                .show();
    }

    private void doRename(PlaylistHolder.Item it, String newName) {
        opBusy = true;
        new Thread(() -> {
            boolean done = false;
            try {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, newName);
                done = getContentResolver().update(Uri.parse(it.uri), cv, null, null) > 0;
            } catch (Throwable ignored) {}
            if (!done && it.path != null && !it.path.isEmpty()) {
                try {
                    File src = new File(it.path);
                    File dst = new File(src.getParent(), newName);
                    if (src.renameTo(dst)) {
                        ContentValues cv = new ContentValues();
                        cv.put(MediaStore.MediaColumns.DATA, dst.getAbsolutePath());
                        cv.put(MediaStore.MediaColumns.DISPLAY_NAME, newName);
                        try {
                            getContentResolver().update(Uri.parse(it.uri), cv, null, null);
                        } catch (Throwable ignored) {}
                        done = true;
                    }
                } catch (Throwable ignored) {}
            }
            if (done) moveSidecar(it, null, newName);
            final boolean ok = done;
            runOnUiThread(() -> {
                opBusy = false;
                Toast.makeText(this, ok ? I18n.t("نام تغییر کرد", "Renamed", "Переименовано", "تمت إعادة التسمية") : I18n.t("تغییر نام ممکن نشد", "Rename failed", "Не удалось переименовать", "تعذرت إعادة التسمية"),
                        Toast.LENGTH_SHORT).show();
                if (ok) {
                    exitSelection();
                    loadLibrary();
                }
            });
        }).start();
    }

    private void deleteSelected() {
        if (opBusy) return;
        List<PlaylistHolder.Item> items = selectedItems();
        if (items.isEmpty()) {
            Toast.makeText(this, I18n.t("چیزی انتخاب نشده است", "Nothing selected", "Ничего не выбрано", "لم يتم تحديد شيء"), Toast.LENGTH_SHORT).show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(I18n.t("حذف", "Delete", "Удалить", "حذف"))
                .setMessage(faDigits(items.size()) + I18n.t(" فایل حذف شود؟", " files will be deleted?", " файлов будет удалено?", " ملف سيتم حذفه؟"))
                .setPositiveButton(I18n.t("تأیید", "Confirm", "Подтвердить", "تأكيد"), (d, w) -> {
                    if (Build.VERSION.SDK_INT >= 30) {
                        // system dialog confirms deletion of other apps' media
                        pendingOp = 3;
                        pendingItems = items;
                        List<Uri> uris = new ArrayList<>();
                        for (PlaylistHolder.Item it : items) uris.add(Uri.parse(it.uri));
                        try {
                            startIntentSenderForResult(
                                    MediaStore.createDeleteRequest(getContentResolver(), uris)
                                            .getIntentSender(),
                                    REQ_DELETE, null, 0, 0, 0);
                        } catch (Throwable t) {
                            pendingOp = 0;
                            Toast.makeText(this, I18n.t("حذف ممکن نشد", "Delete failed", "Не удалось удалить", "تعذر الحذف"), Toast.LENGTH_SHORT).show();
                        }
                    } else {
                        ensureWritePermission(() -> doDelete(items));
                    }
                })
                .setNegativeButton(I18n.t("لغو", "Cancel", "Отмена", "إلغاء"), null)
                .show();
    }

    private void doDelete(List<PlaylistHolder.Item> items) {
        opBusy = true;
        new Thread(() -> {
            int ok = 0;
            for (PlaylistHolder.Item it : items) {
                boolean done = false;
                try {
                    done = getContentResolver().delete(Uri.parse(it.uri), null, null) > 0;
                } catch (Throwable ignored) {}
                if (!done && it.path != null && !it.path.isEmpty()) {
                    try { done = new File(it.path).delete(); } catch (Throwable ignored) {}
                }
                if (done) ok++;
            }
            final int okCount = ok, total = items.size();
            runOnUiThread(() -> {
                opBusy = false;
                Toast.makeText(this, okCount == total
                        ? faDigits(okCount) + I18n.t(" فایل حذف شد", " files deleted", " файлов удалено", " ملف تم حذفه")
                        : faDigits(okCount) + I18n.t(" از ", " of ", " из ", " من ") + faDigits(total) + I18n.t(" فایل حذف شد", " files deleted", " файлов удалено", " ملف تم حذفه"),
                        Toast.LENGTH_LONG).show();
                exitSelection();
                loadLibrary();
            });
        }).start();
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_WRITE) {
            int op = pendingOp;
            pendingOp = 0;
            if (resultCode != RESULT_OK) {
                Toast.makeText(this, I18n.t("لغو شد", "Cancelled", "Отменено", "تم الإلغاء"), Toast.LENGTH_SHORT).show();
                return;
            }
            if (op == 1 && pendingItems != null) doMove(pendingItems, pendingDestRel, pendingDestPath);
            else if (op == 2 && pendingItems != null && !pendingItems.isEmpty())
                doRename(pendingItems.get(0), pendingNewName);
        } else if (requestCode == REQ_DELETE) {
            int op = pendingOp;
            pendingOp = 0;
            if (resultCode != RESULT_OK || op != 3 || pendingItems == null) {
                Toast.makeText(this, I18n.t("لغو شد", "Cancelled", "Отменено", "تم الإلغاء"), Toast.LENGTH_SHORT).show();
                return;
            }
            int n = pendingItems.size();
            Toast.makeText(this, faDigits(n) + I18n.t(" فایل حذف شد", " files deleted", " файлов удалено", " ملف تم حذفه"), Toast.LENGTH_LONG).show();
            exitSelection();
            loadLibrary();
        }
    }

    /** Pre-scoped-storage (API < 30) writes need WRITE_EXTERNAL_STORAGE. */
    private void ensureWritePermission(Runnable action) {
        if (Build.VERSION.SDK_INT >= 30
                || checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        == PackageManager.PERMISSION_GRANTED) {
            action.run();
        } else {
            pendingAfterPermission = action;
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 7);
        }
    }

    // Sidecar subtitle (.srt/.vtt/.ass next to the video): best-effort direct
    // file handling so it follows its video on move/rename/copy.
    private File sidecarFile(PlaylistHolder.Item it) {
        if (it.audio || it.path == null || it.path.isEmpty()) return null;
        File video = new File(it.path);
        String base = video.getName();
        int dot = base.lastIndexOf('.');
        if (dot > 0) base = base.substring(0, dot);
        for (String ext : new String[]{"srt", "vtt", "ass", "ssa"}) {
            File sub = new File(video.getParent(), base + "." + ext);
            try {
                if (sub.exists()) return sub;
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private void moveSidecar(PlaylistHolder.Item it, String destPath, String newVideoName) {
        try {
            File sub = sidecarFile(it);
            if (sub == null) return;
            String name = sub.getName();
            if (newVideoName != null) {
                int dot = newVideoName.lastIndexOf('.');
                String base = dot > 0 ? newVideoName.substring(0, dot) : newVideoName;
                int sdot = name.lastIndexOf('.');
                name = base + (sdot > 0 ? name.substring(sdot) : ".srt");
            }
            File dst = new File(destPath != null ? destPath : sub.getParent(), name);
            if (!dst.equals(sub)) sub.renameTo(dst);
        } catch (Throwable ignored) {}
    }

    private void copySidecar(PlaylistHolder.Item it, String destPath) {
        try {
            File sub = sidecarFile(it);
            if (sub == null || destPath == null) return;
            File dst = new File(destPath, sub.getName());
            if (dst.equals(sub) || dst.exists()) return;
            try (InputStream in = new java.io.FileInputStream(sub);
                 OutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
        } catch (Throwable ignored) {}
    }

    // ---------------- random theme ----------------
    private void loadTheme() {
        SharedPreferences sp = getSharedPreferences("mxrust", MODE_PRIVATE);
        themeBg = sp.getInt("theme_bg", themeBg);
        themeBar = sp.getInt("theme_bar", themeBar);
        themeText = sp.getInt("theme_text", themeText);
        themeSub = sp.getInt("theme_sub", themeSub);
        themeAccent = sp.getInt("theme_accent", themeAccent);
        themeFolder = sp.getInt("theme_folder", themeFolder);
        themeFolderTab = sp.getInt("theme_folder_tab", themeFolderTab);
        themeSelected = sp.getInt("theme_selected", themeSelected);
    }

    private void saveTheme() {
        getSharedPreferences("mxrust", MODE_PRIVATE).edit()
                .putInt("theme_bg", themeBg).putInt("theme_bar", themeBar)
                .putInt("theme_text", themeText).putInt("theme_sub", themeSub)
                .putInt("theme_accent", themeAccent).putInt("theme_folder", themeFolder)
                .putInt("theme_folder_tab", themeFolderTab)
                .putInt("theme_selected", themeSelected)
                .apply();
    }

    private int hsv(float h, float s, float v) {
        return Color.HSVToColor(new float[]{((h % 360) + 360) % 360, s, v});
    }

    private double luminance(int color) {
        double r = Color.red(color) / 255.0, g = Color.green(color) / 255.0,
                b = Color.blue(color) / 255.0;
        r = r <= 0.03928 ? r / 12.92 : Math.pow((r + 0.055) / 1.055, 2.4);
        g = g <= 0.03928 ? g / 12.92 : Math.pow((g + 0.055) / 1.055, 2.4);
        b = b <= 0.03928 ? b / 12.92 : Math.pow((b + 0.055) / 1.055, 2.4);
        return 0.2126 * r + 0.7152 * g + 0.0722 * b;
    }

    private double contrast(int a, int b) {
        double la = luminance(a), lb = luminance(b);
        return (Math.max(la, lb) + 0.05) / (Math.min(la, lb) + 0.05);
    }

    /** Guarantee readable text on the random background. */
    private int readable(int fg, int bg, double minRatio) {
        if (contrast(fg, bg) >= minRatio) return fg;
        return contrast(Color.WHITE, bg) >= contrast(Color.BLACK, bg)
                ? Color.WHITE : Color.BLACK;
    }

    private int blend(int a, int b, float t) {
        return Color.rgb(
                Math.round(Color.red(a) + (Color.red(b) - Color.red(a)) * t),
                Math.round(Color.green(a) + (Color.green(b) - Color.green(a)) * t),
                Math.round(Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t));
    }

    private void randomizeTheme() {
        float hue = themeRandom.nextFloat() * 360f;
        boolean light = themeRandom.nextFloat() < 0.25f; // sometimes a light skin
        if (light) {
            themeBg = hsv(hue, 0.08f + themeRandom.nextFloat() * 0.27f,
                    0.82f + themeRandom.nextFloat() * 0.13f);
            themeBar = hsv(hue + 20, 0.18f + themeRandom.nextFloat() * 0.3f, 0.72f);
            themeText = hsv(hue + 180, 0.35f + themeRandom.nextFloat() * 0.4f,
                    0.08f + themeRandom.nextFloat() * 0.17f);
            themeSub = hsv(hue + 180, 0.3f, 0.35f + themeRandom.nextFloat() * 0.15f);
        } else {
            themeBg = hsv(hue, 0.25f + themeRandom.nextFloat() * 0.5f,
                    0.06f + themeRandom.nextFloat() * 0.16f);
            themeBar = hsv(hue + 15, 0.3f + themeRandom.nextFloat() * 0.4f,
                    0.16f + themeRandom.nextFloat() * 0.14f);
            themeText = hsv(hue + 150 + themeRandom.nextFloat() * 60,
                    themeRandom.nextFloat() * 0.35f, 0.88f + themeRandom.nextFloat() * 0.12f);
            themeSub = hsv(hue + 150, 0.2f + themeRandom.nextFloat() * 0.3f,
                    0.55f + themeRandom.nextFloat() * 0.2f);
        }
        themeAccent = hsv(hue + 120 + themeRandom.nextFloat() * 120,
                0.65f + themeRandom.nextFloat() * 0.35f,
                light ? 0.55f + themeRandom.nextFloat() * 0.25f
                        : 0.75f + themeRandom.nextFloat() * 0.25f);
        float folderHue = hue + 40 + themeRandom.nextFloat() * 160;
        themeFolder = hsv(folderHue, 0.45f + themeRandom.nextFloat() * 0.4f,
                0.65f + themeRandom.nextFloat() * 0.3f);
        float[] f = new float[3];
        Color.colorToHSV(themeFolder, f);
        themeFolderTab = hsv(f[0], Math.min(1f, f[1] + 0.08f), f[2] * 0.82f);
        themeSelected = blend(themeBg, themeAccent, 0.35f);
        themeText = readable(themeText, themeBg, 4.5);
        themeSub = readable(themeSub, themeBg, 3.0);
        saveTheme();
        applyTheme();
    }

    private void applyTheme() {
        if (rootView != null) rootView.setBackgroundColor(themeBg);
        if (list != null) list.setBackgroundColor(themeBg);
        if (titleView != null) titleView.setTextColor(themeText);
        if (searchBtnView != null) searchBtnView.setTextColor(themeText);
        if (searchCloseBtn != null) searchCloseBtn.setTextColor(themeText);
        if (searchBox != null) {
            searchBox.setTextColor(themeText);
            searchBox.setHintTextColor(themeSub);
            searchBox.setBackground(rounded(themeBar, dp(20)));
        }
        if (selectionHeader != null) selectionHeader.setBackgroundColor(themeBar);
        if (pickingHeader != null) pickingHeader.setBackgroundColor(themeBar);
        if (bottomBar != null) {
            bottomBar.setBackgroundColor(themeBar);
            for (int i = 0; i < bottomBar.getChildCount(); i++) {
                View child = bottomBar.getChildAt(i);
                if (child instanceof IconView) {
                    ((IconView) child).paint.setColor(themeText);
                    child.invalidate();
                }
            }
        }
        if (selectionCounter != null) selectionCounter.setTextColor(themeText);
        if (pickingTitle != null) pickingTitle.setTextColor(themeText);
        if (resumeBtn != null) {
            GradientDrawable circle = new GradientDrawable();
            circle.setShape(GradientDrawable.OVAL);
            circle.setColor(themeAccent);
            resumeBtn.setBackground(circle);
            resumeBtn.setTextColor(readable(Color.WHITE, themeAccent, 3.0));
        }
        adapter.notifyDataSetChanged();
    }

    private void showLanguageDialog() {
        String[] names = {"English", "فارسی", "العربية", "Русский"};
        int[] codes = {I18n.EN, I18n.FA, I18n.AR, I18n.RU};
        int checked = 0;
        for (int i = 0; i < codes.length; i++) if (codes[i] == I18n.lang) checked = i;
        new AlertDialog.Builder(this)
                .setTitle(I18n.t("زبان", "Language", "Язык", "اللغة"))
                .setSingleChoiceItems(names, checked, (d, which) -> {
                    d.dismiss();
                    if (codes[which] != I18n.lang) {
                        I18n.set(this, codes[which]);
                        recreate(); // rebuild all strings + RTL/LTR direction
                    }
                })
                .setNegativeButton(I18n.t("لغو", "Cancel", "Отмена", "إلغاء"), null)
                .show();
    }

    private void resumeLast() {
        SharedPreferences sp = getSharedPreferences("mxrust", MODE_PRIVATE);
        String uri = sp.getString("last_uri", null);
        if (uri == null) {
            Toast.makeText(this, I18n.t("هنوز ویدیویی پخش نشده است", "No video played yet", "Видео ещё не воспроизводилось", "لم يتم تشغيل أي فيديو بعد"), Toast.LENGTH_SHORT).show();
            return;
        }
        PlaylistHolder.Item item = new PlaylistHolder.Item(
                uri,
                sp.getString("last_title", I18n.t("ویدیو", "video", "видео", "فيديو")),
                sp.getString("last_path", ""),
                sp.getLong("last_size", 0),
                sp.getLong("last_mtime", 0),
                sp.getLong("last_duration", 0),
                sp.getBoolean("last_audio", false));
        List<PlaylistHolder.Item> one = new ArrayList<>();
        one.add(item);
        play(one, 0);
    }

    private void play(List<PlaylistHolder.Item> items, int index) {
        PlaylistHolder.items = new ArrayList<>(items);
        PlaylistHolder.index = index;
        startActivity(new Intent(this, PlayerActivity.class));
    }

    private void openSearch() {
        searching = true;
        searchBox.setVisibility(View.VISIBLE);
        searchCloseBtn.setVisibility(View.VISIBLE);
        if (themeSpacer != null) themeSpacer.setVisibility(View.GONE);
        titleView.setVisibility(View.GONE);
        searchBox.requestFocus();
        refresh();
    }

    private void closeSearch() {
        searching = false;
        query = "";
        searchBox.setText("");
        searchBox.setVisibility(View.GONE);
        searchCloseBtn.setVisibility(View.GONE);
        if (themeSpacer != null) themeSpacer.setVisibility(View.VISIBLE);
        titleView.setText(openFolder != null ? openFolder.name : I18n.t("پوشه‌ها", "Folders", "Папки", "المجلدات"));
        titleView.setVisibility(View.VISIBLE);
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(searchBox.getWindowToken(), 0);
        } catch (Throwable ignored) {}
        refresh();
    }

    @Override public void onBackPressed() {
        if (pickingMode != 0) {
            pickingMode = 0;
            updateSelectionUi();
            refresh();
        } else if (selecting) {
            exitSelection();
        } else if (searching) {
            closeSearch();
        } else if (openFolder != null) {
            openFolder = null;
            titleView.setText(I18n.t("پوشه‌ها", "Folders", "Папки", "المجلدات"));
            refresh();
        } else super.onBackPressed();
    }

    private void loadLibrary() {
        new Thread(() -> {
            Map<String, Folder> map = new LinkedHashMap<>();
            queryMedia(map, false);
            queryMedia(map, true);
            List<Folder> all = new ArrayList<>(map.values());
            Collections.sort(all, (a, b) -> a.name.compareToIgnoreCase(b.name));
            for (Folder f : all)
                Collections.sort(f.items, (a, b) -> a.title.compareToIgnoreCase(b.title));
            runOnUiThread(() -> {
                folders.clear();
                folders.addAll(all);
                sidecarCache.clear();
                // rebind the open folder to the rebuilt list (after file ops)
                if (openFolder != null) {
                    Folder found = null;
                    for (Folder f : folders)
                        if (f.path != null && f.path.equals(openFolder.path)) { found = f; break; }
                    openFolder = found;
                    titleView.setText(openFolder != null ? openFolder.name : I18n.t("پوشه‌ها", "Folders", "Папки", "المجلدات"));
                }
                refresh();
                if (selecting) updateSelectionUi();
            });
        }).start();
    }

    private void queryMedia(Map<String, Folder> map, boolean audio) {
        Uri collection = audio
                ? MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                : MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
        String[] proj = {
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.DATA,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.DURATION,
                MediaStore.MediaColumns.BUCKET_DISPLAY_NAME
        };
        try (Cursor c = getContentResolver().query(collection, proj, null, null,
                MediaStore.MediaColumns.DATE_MODIFIED + " DESC")) {
            if (c == null) return;
            while (c.moveToNext()) {
                long id = c.getLong(0);
                String name = c.getString(1);
                String path = c.getString(2);
                if (name == null) continue;
                String folderPath = path != null ? new File(path).getParent() : null;
                String folderName = c.getString(6);
                if (folderName == null && folderPath != null) folderName = new File(folderPath).getName();
                if (folderName == null) folderName = audio ? I18n.t("موزیک", "music", "музыка", "موسيقى") : I18n.t("ویدیو", "video", "видео", "فيديو");
                String key = (folderPath != null ? folderPath : folderName);
                Folder f = map.get(key);
                if (f == null) {
                    f = new Folder();
                    f.name = folderName;
                    f.path = key;
                    map.put(key, f);
                }
                Uri uri = ContentUris.withAppendedId(collection, id);
                f.items.add(new PlaylistHolder.Item(
                        uri.toString(), name, path == null ? "" : path,
                        c.getLong(3), c.getLong(4), c.getLong(5), audio));
                if (audio) f.hasAudio = true; else f.hasVideo = true;
            }
        } catch (Throwable ignored) {}
    }

    private void refresh() {
        if (pickingMode != 0) {
            shownFolders = folders;
        } else if (openFolder == null && query.isEmpty()) {
            shownFolders = folders;
        } else {
            shownItems = new ArrayList<>();
            if (openFolder != null) {
                for (PlaylistHolder.Item it : openFolder.items)
                    if (query.isEmpty() || RustCore.searchScoreSafe(it.title, query) >= 0)
                        shownItems.add(it);
            } else {
                // global search across all folders, ranked by Rust fuzzy score
                List<Object[]> scored = new ArrayList<>();
                for (Folder f : folders)
                    for (PlaylistHolder.Item it : f.items) {
                        int s = RustCore.searchScoreSafe(it.title, query);
                        if (s >= 0) scored.add(new Object[]{s, it});
                    }
                Collections.sort(scored, (a, b) -> (int) b[0] - (int) a[0]);
                for (Object[] o : scored) shownItems.add((PlaylistHolder.Item) o[1]);
            }
        }
        adapter.notifyDataSetChanged();
        if (!showingFolders()) prefetchThumbs(0, 24);
    }

    /** Warm the cache for upcoming rows on the low-priority thread. */
    private void prefetchThumbs(int from, int count) {
        if (shownItems == null) return;
        int end = Math.min(shownItems.size(), from + count);
        final List<PlaylistHolder.Item> snapshot = shownItems;
        for (int i = Math.max(0, from); i < end; i++) {
            PlaylistHolder.Item it = shownItems.get(i);
            String key = thumbKey(it);
            if (thumbCache.get(key) != null || thumbRecentlyFailed(key)) continue;
            if (!thumbInFlight.add(key)) continue;
            submitThumb(1, () -> {
                // Stale prefetch (folder/search changed): drop it instead
                // of clogging the pool ahead of visible rows.
                if (snapshot != shownItems) { thumbInFlight.remove(key); return; }
                Bitmap bmp = null;
                // Prefetch = cheap paths only (VLC serializes native
                // thumbnailing; expensive FFmpeg grabs are reserved
                // for visible rows so the pool never clogs).
                try { bmp = loadThumbBitmap(it, key, false); } catch (Throwable ignored) {}
                thumbInFlight.remove(key);
                if (bmp != null) {
                    thumbFailedAt.remove(key);
                    thumbCache.put(key, bmp);
                    deliverThumb(key, bmp);
                } else {
                    // Visible row may be waiting on this cheap prefetch:
                    // upgrade it to the full expensive path instead of
                    // leaving the placeholder forever.
                    boolean hasWaiters;
                    synchronized (thumbWaiters) { hasWaiters = thumbWaiters.containsKey(key); }
                    if (hasWaiters && snapshot == shownItems && thumbInFlight.add(key)) {
                        submitThumb(0, () -> {
                            Bitmap b2 = null;
                            try { b2 = loadThumbBitmap(it, key, true); } catch (Throwable ignored) {}
                            thumbInFlight.remove(key);
                            if (b2 != null) {
                                thumbFailedAt.remove(key);
                                thumbCache.put(key, b2);
                                deliverThumb(key, b2);
                            } else {
                                thumbFailedAt.put(key, System.currentTimeMillis());
                                synchronized (thumbWaiters) { thumbWaiters.remove(key); }
                            }
                        });
                    }
                }
            });
        }
    }

    private void deliverThumb(String key, Bitmap bmp) {
        List<Object[]> waiters;
        synchronized (thumbWaiters) { waiters = thumbWaiters.remove(key); }
        if (waiters == null) return;
        runOnUiThread(() -> {
            for (Object[] w : waiters) {
                FrameLayout fl = (FrameLayout) w[0];
                ImageView img = (ImageView) w[1];
                TextView glyph = (TextView) w[2];
                if (key.equals(fl.getTag())) {
                    img.setAlpha(0f);
                    img.setImageBitmap(bmp);
                    img.animate().alpha(1f).setDuration(150).start();
                    if (glyph != null) glyph.setVisibility(View.GONE);
                }
            }
        });
    }

    // Row holders: rows are recycled while scrolling (no rebuild per row).
    static class FolderHolder {
        LinearLayout row; FrameLayout icon; TextView name, count;
        int folderColor = 0;
    }
    static class ItemHolder {
        LinearLayout row; FrameLayout thumb; ImageView img; TextView glyph, dur, check, name, badge;
    }

    private final BaseAdapter adapter = new BaseAdapter() {
        public int getCount() {
            return showingFolders() ? shownFolders.size() : shownItems.size();
        }
        public Object getItem(int pos) { return pos; }
        public long getItemId(int pos) { return pos; }
        public int getViewTypeCount() { return 2; }
        public int getItemViewType(int pos) { return showingFolders() ? 0 : 1; }

        public View getView(int pos, View convert, ViewGroup parent) {
            // Rows always LTR like the MX photos: icon/thumbnail on the left,
            // name immediately to its right, in every language.
            if (showingFolders()) {
                Folder f = shownFolders.get(pos);
                FolderHolder h;
                if (convert != null && convert.getTag() instanceof FolderHolder) {
                    h = (FolderHolder) convert.getTag();
                } else {
                    h = new FolderHolder();
                    h.row = new LinearLayout(MainActivity.this);
                    h.row.setOrientation(LinearLayout.HORIZONTAL);
                    h.row.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
                    h.row.setGravity(Gravity.CENTER_VERTICAL);
                    h.row.setPadding(dp(14), dp(9), dp(14), dp(9));
                    h.icon = folderIcon();
                    h.row.addView(h.icon, new LinearLayout.LayoutParams(dp(82), dp(60)));
                    LinearLayout texts = new LinearLayout(MainActivity.this);
                    texts.setOrientation(LinearLayout.VERTICAL);
                    texts.setPadding(dp(16), 0, 0, 0);
                    h.name = new TextView(MainActivity.this);
                    h.name.setTextSize(18);
                    h.name.setMaxLines(1);
                    h.name.setEllipsize(TextUtils.TruncateAt.END);
                    texts.addView(h.name);
                    h.count = new TextView(MainActivity.this);
                    h.count.setTextSize(13);
                    h.count.setMaxLines(1);
                    texts.addView(h.count);
                    h.row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1));
                    h.row.setTag(h);
                }
                // folder colors may have changed with the random theme
                if (h.folderColor != themeFolder) {
                    h.folderColor = themeFolder;
                    h.icon.removeAllViews();
                    FrameLayout fresh = folderIcon();
                    while (fresh.getChildCount() > 0) {
                        View child = fresh.getChildAt(0);
                        fresh.removeView(child);
                        h.icon.addView(child, child.getLayoutParams());
                    }
                }
                h.name.setText(f.name);
                h.name.setTextColor(pos == 0 ? themeAccent : themeText);
                int n = f.items.size();
                h.count.setText(faDigits(n) + " " + (n == 1 ? (f.hasAudio && !f.hasVideo ? I18n.t("موزیک", "music", "музыка", "موسيقى") : I18n.t("ویدیو", "video", "видео", "فيديو"))
                        : (f.hasAudio && !f.hasVideo ? I18n.t("موزیک‌ها", "songs", "песен", "أغانٍ") : I18n.t("فیلم‌ها", "videos", "видео", "مقاطع فيديو"))));
                h.count.setTextColor(themeSub);
                return h.row;
            }

            PlaylistHolder.Item it = shownItems.get(pos);
            boolean isSelected = selecting && selected.contains(it.uri);
            ItemHolder h;
            if (convert != null && convert.getTag() instanceof ItemHolder) {
                h = (ItemHolder) convert.getTag();
            } else {
                h = new ItemHolder();
                h.row = new LinearLayout(MainActivity.this);
                h.row.setOrientation(LinearLayout.HORIZONTAL);
                h.row.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
                h.row.setGravity(Gravity.CENTER_VERTICAL);
                h.row.setPadding(dp(12), dp(8), dp(12), dp(8));
                h.thumb = new FrameLayout(MainActivity.this);
                h.thumb.setClipToOutline(true);
                h.img = new ImageView(MainActivity.this);
                h.img.setScaleType(ImageView.ScaleType.CENTER_CROP);
                h.thumb.addView(h.img, new FrameLayout.LayoutParams(-1, -1));
                h.glyph = new TextView(MainActivity.this);
                h.glyph.setTextColor(Color.WHITE);
                h.glyph.setTextSize(20);
                h.glyph.setGravity(Gravity.CENTER);
                h.glyph.setShadowLayer(6, 0, 1, Color.BLACK);
                h.thumb.addView(h.glyph, new FrameLayout.LayoutParams(-1, -1));
                h.dur = new TextView(MainActivity.this);
                h.dur.setTextColor(Color.WHITE);
                h.dur.setTextSize(11);
                h.dur.setBackground(rounded(0xCC000000, dp(4)));
                h.dur.setPadding(dp(5), dp(1), dp(5), dp(1));
                FrameLayout.LayoutParams dp2 = new FrameLayout.LayoutParams(-2, -2);
                dp2.gravity = Gravity.BOTTOM | Gravity.RIGHT;
                dp2.setMargins(0, 0, dp(4), dp(4));
                h.thumb.addView(h.dur, dp2);
                h.check = new TextView(MainActivity.this);
                h.check.setText("✓");
                h.check.setTextSize(15);
                h.check.setTypeface(Typeface.DEFAULT_BOLD);
                h.check.setGravity(Gravity.CENTER);
                GradientDrawable circle = new GradientDrawable();
                circle.setShape(GradientDrawable.OVAL);
                circle.setColor(Color.WHITE);
                h.check.setBackground(circle);
                FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(dp(24), dp(24));
                cp.gravity = Gravity.TOP | Gravity.RIGHT;
                cp.setMargins(0, dp(4), dp(4), 0);
                h.thumb.addView(h.check, cp);
                h.row.addView(h.thumb, new LinearLayout.LayoutParams(dp(104), dp(60)));
                LinearLayout texts = new LinearLayout(MainActivity.this);
                texts.setOrientation(LinearLayout.VERTICAL);
                texts.setPadding(dp(14), 0, 0, 0);
                h.name = new TextView(MainActivity.this);
                h.name.setTextSize(15);
                h.name.setMaxLines(2);
                h.name.setEllipsize(TextUtils.TruncateAt.END);
                texts.addView(h.name);
                h.badge = new TextView(MainActivity.this);
                h.badge.setTextColor(Color.WHITE);
                h.badge.setTextSize(11);
                h.badge.setTypeface(Typeface.DEFAULT_BOLD);
                h.badge.setBackground(rounded(0xFF2FBF71, dp(4)));
                h.badge.setPadding(dp(6), dp(1), dp(6), dp(1));
                LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-2, -2);
                bp.setMargins(0, dp(4), 0, 0);
                texts.addView(h.badge, bp);
                h.row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1));
                h.row.setTag(h);
            }
            h.row.setBackgroundColor(isSelected ? themeSelected : Color.TRANSPARENT);
            h.thumb.setBackground(rounded(themeBar, dp(6)));
            h.name.setText(it.title);
            h.name.setTextColor(themeText);
            String sidecar = sidecarExt(it);
            h.badge.setVisibility(sidecar != null ? View.VISIBLE : View.GONE);
            if (sidecar != null) h.badge.setText(sidecar);
            h.dur.setVisibility(it.durationMs > 0 ? View.VISIBLE : View.GONE);
            if (it.durationMs > 0)
                h.dur.setText(faDigits(RustCore.formatTimeSafe(it.durationMs)));
            h.check.setVisibility(isSelected ? View.VISIBLE : View.GONE);
            h.check.setTextColor(themeAccent);
            // MX thumbnails have no play overlay; music keeps a note until art loads
            h.glyph.setText(it.audio ? "♪" : "🎬");
            String key = thumbKey(it);
            h.thumb.setTag(key);
            Bitmap cached = thumbCache.get(key);
            if (cached != null) {
                h.img.setAlpha(1f);
                h.img.setImageBitmap(cached);
                h.glyph.setVisibility(View.GONE);
            } else {
                h.img.setImageBitmap(null);
                h.glyph.setVisibility(View.VISIBLE); // placeholder until thumbnail arrives
                if (!thumbRecentlyFailed(key))
                    requestThumb(it, key, h.thumb, h.img, h.glyph);
            }
            return h.row;
        }
    };

    private FrameLayout folderIcon() {
        FrameLayout fl = new FrameLayout(this);
        fl.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        View tab = new View(this);
        tab.setBackground(rounded(themeFolderTab, dp(6)));
        FrameLayout.LayoutParams tp = new FrameLayout.LayoutParams(dp(36), dp(14));
        tp.gravity = Gravity.TOP | Gravity.LEFT;
        tp.leftMargin = dp(4);
        fl.addView(tab, tp);
        View body = new View(this);
        GradientDrawable bd = new GradientDrawable();
        bd.setColor(themeFolder);
        bd.setCornerRadii(new float[]{dp(4), dp(4), dp(8), dp(8), dp(8), dp(8), dp(8), dp(8)});
        body.setBackground(bd);
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(-1, dp(50));
        bp.gravity = Gravity.BOTTOM;
        fl.addView(body, bp);
        return fl;
    }

    // ---------------- thumbnails (lazy, cached, low-RAM) ----------------
    private String thumbKey(PlaylistHolder.Item it) {
        return it.uri + "|" + it.mtime + "|" + it.size;
    }

    /** "SRT"/"VTT"/"ASS" when a sidecar subtitle exists next to the video. */
    private String sidecarExt(PlaylistHolder.Item it) {
        if (it.audio || it.path == null || it.path.isEmpty()) return null;
        if (sidecarCache.containsKey(it.path)) return sidecarCache.get(it.path);
        String found = null;
        File sub = sidecarFile(it);
        if (sub != null) {
            String n = sub.getName();
            int dot = n.lastIndexOf('.');
            if (dot > 0) found = n.substring(dot + 1).toUpperCase(Locale.US);
        }
        sidecarCache.put(it.path, found);
        return found;
    }

    private void requestThumb(PlaylistHolder.Item it, String key,
                              FrameLayout fl, ImageView img, TextView glyph) {
        synchronized (thumbWaiters) {
            List<Object[]> list = thumbWaiters.get(key);
            if (list == null) { list = new ArrayList<>(); thumbWaiters.put(key, list); }
            list.add(new Object[]{fl, img, glyph});
        }
        if (!thumbInFlight.add(key)) return; // already loading; waiter gets it
        submitThumb(0, () -> {
            Bitmap bmp = null;
            try { bmp = loadThumbBitmap(it, key, true); } catch (Throwable ignored) {}
            thumbInFlight.remove(key);
            if (bmp != null) {
                thumbFailedAt.remove(key);
                thumbCache.put(key, bmp);
                deliverThumb(key, bmp);
            } else {
                // Cooldown, not permanent: retry on a later visit.
                thumbFailedAt.put(key, System.currentTimeMillis());
                synchronized (thumbWaiters) { thumbWaiters.remove(key); }
            }
        });
    }

    /** Candidate frame times (us): early enough to avoid black intros,
     *  never past the end of short clips. */
    private static long[] thumbTimesUs(long durationMs) {
        java.util.LinkedHashSet<Long> out = new java.util.LinkedHashSet<>();
        if (durationMs > 0) {
            long durUs = durationMs * 1000L;
            long[] candMs = {
                    Math.min(2500, Math.max(500, durationMs / 10)),
                    1000, 5000, durationMs / 10, durationMs / 4, 0};
            for (long ms : candMs) {
                long us = Math.min(ms * 1000L, Math.max(0, durUs - 100_000L));
                out.add(us);
            }
        } else {
            out.add(1_000_000L); out.add(5_000_000L); out.add(0L);
        }
        long[] r = new long[out.size()];
        int i = 0;
        for (Long v : out) r[i++] = v;
        return r;
    }

    /** True if the frame is (nearly) all black, e.g. a fade-in intro. */
    private static boolean isMostlyBlack(Bitmap b) {
        try {
            int w = b.getWidth(), h = b.getHeight();
            if (w == 0 || h == 0) return true;
            long sum = 0; int n = 0;
            for (int y = 0; y < 4; y++) for (int x = 0; x < 4; x++) {
                int px = b.getPixel(Math.min(w - 1, w * (2 * x + 1) / 8),
                        Math.min(h - 1, h * (2 * y + 1) / 8));
                sum += ((px >> 16) & 0xFF) + ((px >> 8) & 0xFF) + (px & 0xFF);
                n++;
            }
            return sum / Math.max(1, n) < 24; // avg channel < 8
        } catch (Throwable t) { return false; }
    }

    private static String thumbFileName(String key) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 16; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString() + ".jpg";
        } catch (Throwable t) {
            return Integer.toHexString(key.hashCode()) + ".jpg";
        }
    }

    private Bitmap loadThumbBitmap(PlaylistHolder.Item it, String key, boolean expensive) {
        // 1) disk cache v5 (SHA-256 names; v1 hashCode names could collide,
        //    v2/v3 could hold black frames from the old Main10 paths;
        //    bumping the dir makes previously failed/black files retry
        //    immediately through the FFmpeg path after an update)
        File dir = new File(getCacheDir(), "thumbs6");
        File file = new File(dir, thumbFileName(key));
        if (file.isFile() && file.length() > 0) {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(file.getAbsolutePath(), o);
            o.inSampleSize = 1;
            while (o.outWidth / (o.inSampleSize * 2) >= THUMB_W) o.inSampleSize *= 2;
            o.inJustDecodeBounds = false;
            Bitmap b = BitmapFactory.decodeFile(file.getAbsolutePath(), o);
            if (b != null && !isMostlyBlack(b)) { thumbDiag.put(key, "ok (disk)"); return b; }
            if (b != null) { b.recycle(); file.delete(); } // poisoned black cache
        }
        Bitmap bmp = null;
        Uri uri = Uri.parse(it.uri);
        // Rust first for Matroska/WebM (also during prefetch): the
        // system paths below each fail slowly on HEVC Main10/VP9 —
        // MediaStore x2 + retriever frame attempts burned seconds
        // before Rust ever ran. expensive=false (prefetch) still
        // allows Rust; only FFmpeg-renderer/MediaCodec stay gated.
        boolean rustEligible = !it.audio && it.path != null && !it.path.isEmpty()
                && (it.path.toLowerCase(Locale.US).endsWith(".mkv")
                    || it.path.toLowerCase(Locale.US).endsWith(".webm"));
        if (rustEligible) {
            try { bmp = rustThumb(it); } catch (Throwable ignored) {}
            if (bmp != null && !isMostlyBlack(bmp)) {
                thumbDiag.put(key, "ok (rust)");
                return saveThumbCache(bmp, dir, file);
            }
        }
        // 2) system thumbnail (MediaStore, API 29+): exact size first, then
        //    a larger request some OEM stores only honour.
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                bmp = getContentResolver().loadThumbnail(uri, new Size(THUMB_W, THUMB_H), null);
            } catch (Throwable ignored) {}
            if (bmp == null) {
                try {
                    bmp = getContentResolver().loadThumbnail(uri, new Size(384, 216), null);
                } catch (Throwable ignored) {}
            }
        }
        // 3) retriever: embedded picture (audio art / attached pic), then
        //    frame grabs at several timestamps. URI first, raw path as
        //    fallback for files MediaStore has not indexed.
        if (bmp == null || isMostlyBlack(bmp)) {
            Bitmap r = retrieverThumb(it, uri);
            if (r != null && (bmp == null || !isMostlyBlack(r))) bmp = r;
        }
        if (bmp == null && !rustEligible && it.path != null && !it.path.isEmpty())
            bmp = retrieverThumb(it, null);
        // 4) FFmpeg renderer frame grab (HEVC Main10 / VP9 / AV1 the
        //    retriever and MediaCodec path cannot thumbnail on this
        //    chip, but which play fine through NextLib FFmpeg), then
        //    hand-rolled MediaCodec as the last resort. A black frame
        //    from the system/retriever counts as failure here,
        //    otherwise it would block this fallback forever.
        if (expensive && !it.audio && (bmp == null || isMostlyBlack(bmp))) {
            Bitmap decoded = null;
            if (decoded == null || isMostlyBlack(decoded)) {
                try {
                    Bitmap ff = ffmpegThumb(it, uri);
                    if (ff != null && !isMostlyBlack(ff)) decoded = ff;
                    else if (decoded == null) decoded = ff;
                } catch (Throwable ignored) {}
            }
            if (decoded == null || isMostlyBlack(decoded)) {
                try {
                    Bitmap codec = codecThumb(it, uri);
                    if (codec != null && !isMostlyBlack(codec)) decoded = codec;
                    else if (decoded == null) decoded = codec;
                } catch (Throwable ignored) {}
            }
            if (decoded != null && !isMostlyBlack(decoded)) {
                if (bmp != null && bmp != decoded) bmp.recycle();
                bmp = decoded;
            } else if (bmp == null) {
                bmp = decoded;
            }
        }
        if (bmp == null) {
            thumbDiag.put(key, "failed: " + rustThumbDiag + " | " + FfmpegThumb.lastError());
            return null;
        }
        thumbDiag.put(key, isMostlyBlack(bmp) ? "black frame" : "ok");
        return saveThumbCache(bmp, dir, file);
    }

    private Bitmap saveThumbCache(Bitmap bmp, File dir, File file) {
        bmp = scaleDown(bmp, THUMB_W);
        if (isMostlyBlack(bmp)) return bmp; // never poison disk cache
        try {
            if (!dir.exists()) dir.mkdirs();
            try (FileOutputStream os = new FileOutputStream(file)) {
                bmp.compress(Bitmap.CompressFormat.JPEG, 75, os);
            }
        } catch (Throwable ignored) {}
        return bmp;
    }

    /** Retriever thumbnail; uri==null means use the raw file path. */
    private Bitmap retrieverThumb(PlaylistHolder.Item it, Uri uri) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            if (uri != null) r.setDataSource(this, uri);
            else r.setDataSource(it.path);
            byte[] pic = null;
            try { pic = r.getEmbeddedPicture(); } catch (Throwable ignored) {}
            if (pic != null) {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(pic, 0, pic.length, o);
                o.inSampleSize = 1;
                while (o.outWidth / (o.inSampleSize * 2) >= THUMB_W) o.inSampleSize *= 2;
                o.inJustDecodeBounds = false;
                Bitmap b = BitmapFactory.decodeByteArray(pic, 0, pic.length, o);
                if (b != null) return b;
            }
            if (it.audio) return null;
            Bitmap black = null;
            long[] rtimes = thumbTimesUs(it.durationMs);
            for (int ti = 0; ti < Math.min(3, rtimes.length); ti++) {
                long atUs = rtimes[ti];
                Bitmap b = null;
                try {
                    if (Build.VERSION.SDK_INT >= 27)
                        b = r.getScaledFrameAtTime(atUs,
                                MediaMetadataRetriever.OPTION_CLOSEST_SYNC, THUMB_W, THUMB_H);
                    if (b == null)
                        b = r.getFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                } catch (Throwable ignored) {}
                if (b == null) continue;
                if (!isMostlyBlack(b)) return b;
                if (black == null) black = b; else b.recycle();
            }
            return black;
        } catch (Throwable ignored) {
            return null;
        } finally {
            try { r.release(); } catch (Throwable ignored) {}
        }
    }


    private volatile String rustThumbDiag = "rust-thumb: not tried";
    private Bitmap rustThumb(PlaylistHolder.Item it) {
        if (it.path == null || it.path.isEmpty() || !RustCore.isLoaded()) {
            rustThumbDiag = "rust-thumb: no path/core";
            return null;
        }
        long[] times = thumbTimesUs(it.durationMs);
        Bitmap best = null;
        for (int i = 0; i < Math.min(2, times.length); i++) {
            // Display width directly: 384-wide RGBA + Java downscale
            // quadrupled conversion work for no visible gain.
            byte[] raw = RustCore.extractThumbnail(it.path, times[i] / 1000L, THUMB_W);
            rustThumbDiag = RustCore.thumbDiag();
            if (raw == null || raw.length < 8) return best; // unsupported: 2nd time won't help
            int w = (raw[0] & 0xFF) | ((raw[1] & 0xFF) << 8) | ((raw[2] & 0xFF) << 16) | ((raw[3] & 0xFF) << 24);
            int h = (raw[4] & 0xFF) | ((raw[5] & 0xFF) << 8) | ((raw[6] & 0xFF) << 16) | ((raw[7] & 0xFF) << 24);
            if (w <= 0 || h <= 0 || raw.length < 8 + w * h * 4) return best;
            Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            b.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(raw, 8, w * h * 4));
            if (!isMostlyBlack(b)) return b;
            if (best == null) best = b; else b.recycle();
            // black intro: one retry at a later candidate time
        }
        return best;
    }

    /** Frame grab through the bundled FFmpeg renderer (offscreen
     *  ExoPlayer + ImageReader). Primary fallback for HEVC Main10 etc.:
     *  it decodes exactly what playback decodes. Tries the first two
     *  candidate timestamps, 8s timeout each. */
    private Bitmap ffmpegThumb(PlaylistHolder.Item it, Uri uri) {
        long[] times = thumbTimesUs(it.durationMs);
        Bitmap best = null;
        for (int i = 0; i < Math.min(2, times.length); i++) {
            Bitmap b = FfmpegThumb.grab(this, uri, times[i] / 1000L,
                    THUMB_W * 2, THUMB_H * 2, 10000);
            if (b != null && !isMostlyBlack(b)) return b;
            if (best == null) best = b;
        }
        return best;
    }

    /** Decode a single frame via MediaCodec for files MediaStore/retriever
     *  cannot thumbnail, e.g. HEVC Main10 MKV.
     *
     *  Why the old path failed on Main10: it rendered to an ImageReader
     *  YUV_420_888 surface. A 10-bit decoder either refuses that surface
     *  format or delivers P010 planes the 8-bit conversion misread, and
     *  the software HEVC decoder was tried first although it may not
     *  support the Main10 profile at all.
     *
     *  Now: decoders that actually declare the file's profile are tried
     *  first (hardware first for 10-bit profiles), output is ByteBuffer
     *  mode with COLOR_FormatYUV420Flexible, and the output Image planes
     *  are converted with ThumbYuv which handles 8-bit and 16-bit
     *  (P010) samples. Surface/ImageReader remains as a last fallback.
     *  Bounded: up to 3 decoders, ~4s each, two timestamps. */
    private Bitmap codecThumb(PlaylistHolder.Item it, Uri uri) {
        MediaExtractor ex = new MediaExtractor();
        try {
            try {
                ex.setDataSource(this, uri, null);
            } catch (Throwable t) {
                if (it.path == null || it.path.isEmpty()) throw t;
                ex.setDataSource(it.path);
            }
            int track = -1; MediaFormat fmt = null; String mime = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("video/")) { track = i; fmt = f; mime = m; break; }
            }
            if (track < 0) return null;
            int w = fmt.containsKey(MediaFormat.KEY_WIDTH) ? fmt.getInteger(MediaFormat.KEY_WIDTH) : 0;
            int h = fmt.containsKey(MediaFormat.KEY_HEIGHT) ? fmt.getInteger(MediaFormat.KEY_HEIGHT) : 0;
            if (w <= 0 || h <= 0 || w > 3840 || h > 2160) return null;
            int profile = fmt.containsKey(MediaFormat.KEY_PROFILE)
                    ? fmt.getInteger(MediaFormat.KEY_PROFILE) : -1;
            // HEVC Main10 = profile 2, VP9 Profile 2 = 2: 10-bit output.
            boolean tenBit = profile >= 2;
            ex.selectTrack(track);

            // Candidate decoders, best first: declares this profile >
            // hardware (for 10-bit) / software (8-bit) > the rest.
            List<String[]> cand = new ArrayList<>(); // {name, score}
            for (MediaCodecInfo ci : new MediaCodecList(MediaCodecList.ALL_CODECS).getCodecInfos()) {
                if (ci.isEncoder()) continue;
                boolean supports = false, profileOk = profile < 0;
                for (String t : ci.getSupportedTypes()) {
                    if (!t.equalsIgnoreCase(mime)) continue;
                    supports = true;
                    try {
                        for (MediaCodecInfo.CodecProfileLevel pl
                                : ci.getCapabilitiesForType(t).profileLevels) {
                            if (pl.profile == profile) profileOk = true;
                        }
                    } catch (Throwable ignored) {}
                }
                if (!supports) continue;
                String n = ci.getName();
                boolean sw = n.startsWith("c2.android") || n.startsWith("OMX.google")
                        || (Build.VERSION.SDK_INT >= 29 && ci.isSoftwareOnly());
                int score = (profileOk ? 4 : 0) + (tenBit ? (sw ? 0 : 2) : (sw ? 2 : 0));
                cand.add(new String[]{n, String.valueOf(score)});
            }
            cand.sort((a, b) -> Integer.compare(
                    Integer.parseInt(b[1]), Integer.parseInt(a[1])));
            java.util.LinkedHashSet<String> tryNames = new java.util.LinkedHashSet<>();
            for (String[] c : cand) {
                tryNames.add(c[0]);
                if (tryNames.size() >= 3) break;
            }
            long[] times = thumbTimesUs(it.durationMs);
            Bitmap black = null;
            for (String name : tryNames) {
                for (int ti = 0; ti < Math.min(2, times.length); ti++) {
                    ex.seekTo(times[ti], MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                    Bitmap b = decodeOneFrame(ex, fmt, name, w, h, false);
                    if (b == null) {
                        ex.seekTo(times[ti], MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                        b = decodeOneFrame(ex, fmt, name, w, h, true);
                    }
                    if (b != null && !isMostlyBlack(b)) return b;
                    if (b != null && black == null) black = b;
                    else if (b != null) b.recycle();
                    if (black != null) break; // frame decoded; other time won't help much
                }
            }
            return black;
        } catch (Throwable ignored) {
            return null;
        } finally {
            try { ex.release(); } catch (Throwable ignored) {}
        }
    }

    /** Decode one frame. useSurface=false: ByteBuffer output +
     *  getOutputImage (handles P010). useSurface=true: ImageReader
     *  YUV_420_888 surface fallback for decoders refusing byte buffers. */
    private Bitmap decodeOneFrame(MediaExtractor ex, MediaFormat fmt, String codecName,
                                  int w, int h, boolean useSurface) {
        MediaCodec codec = null;
        ImageReader reader = null;
        try {
            MediaFormat outFmt = new MediaFormat();
            // Copy integer keys the decoder may need (profile/level etc.);
            // getKeys() is API 29+, manual list keeps minSdk 26 safe.
            for (String k : new String[]{MediaFormat.KEY_PROFILE, MediaFormat.KEY_LEVEL,
                    MediaFormat.KEY_FRAME_RATE, MediaFormat.KEY_BIT_RATE,
                    MediaFormat.KEY_ROTATION, MediaFormat.KEY_MAX_INPUT_SIZE}) {
                if (fmt.containsKey(k)) {
                    try { outFmt.setInteger(k, fmt.getInteger(k)); }
                    catch (Throwable ignored) {}
                }
            }
            outFmt.setString(MediaFormat.KEY_MIME, fmt.getString(MediaFormat.KEY_MIME));
            outFmt.setInteger(MediaFormat.KEY_WIDTH, w);
            outFmt.setInteger(MediaFormat.KEY_HEIGHT, h);
            for (String csd : new String[]{"csd-0", "csd-1", "csd-2"}) {
                if (fmt.containsKey(csd)) {
                    ByteBuffer b = fmt.getByteBuffer(csd);
                    if (b != null) outFmt.setByteBuffer(csd, b.duplicate());
                }
            }
            if (!useSurface) {
                outFmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            }
            codec = MediaCodec.createByCodecName(codecName);
            if (useSurface) {
                reader = ImageReader.newInstance(w, h, ImageFormat.YUV_420_888, 2);
                codec.configure(outFmt, reader.getSurface(), null, 0);
            } else {
                codec.configure(outFmt, null, null, 0);
            }
            codec.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            long deadline = System.currentTimeMillis() + 4000;
            int fed = 0;
            while (System.currentTimeMillis() < deadline) {
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        ByteBuffer in = codec.getInputBuffer(inIdx);
                        int size = in == null ? -1 : ex.readSampleData(in, 0);
                        if (size < 0 || fed > 240) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, ex.getSampleTime(), 0);
                            ex.advance();
                            fed++;
                        }
                    }
                }
                int outIdx = codec.dequeueOutputBuffer(info, 10000);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
                if (outIdx >= 0) {
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if (info.size > 0) {
                        if (!useSurface) {
                            Image img = null;
                            try { img = codec.getOutputImage(outIdx); }
                            catch (Throwable ignored) {}
                            Bitmap b = img == null ? null : yuvToBitmap(img);
                            if (img != null) img.close();
                            codec.releaseOutputBuffer(outIdx, false);
                            if (b != null) return b;
                        } else {
                            codec.releaseOutputBuffer(outIdx, true);
                            for (int tries = 0; tries < 20; tries++) {
                                Image img = reader.acquireLatestImage();
                                if (img != null) {
                                    try { return yuvToBitmap(img); }
                                    finally { img.close(); }
                                }
                                Thread.sleep(25);
                            }
                            return null;
                        }
                    } else {
                        codec.releaseOutputBuffer(outIdx, false);
                    }
                    if (eos) return null;
                }
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (Throwable ignored) {}
                try { codec.release(); } catch (Throwable ignored) {}
            }
            if (reader != null) try { reader.close(); } catch (Throwable ignored) {}
        }
    }

    private Bitmap yuvToBitmap(Image img) {
        try {
            Rect crop = img.getCropRect();
            int w = crop.width(), h = crop.height();
            if (w <= 0 || h <= 0) return null;
            Image.Plane[] planes = img.getPlanes();
            if (planes == null || planes.length < 3) return null;
            // YUV_420_888 is always 8-bit (chroma may be semi-planar with
            // pixelStride 2). Anything else from a 10-bit decoder
            // (P010 / vendor private) carries 16-bit samples.
            int sampleBytes = img.getFormat() == ImageFormat.YUV_420_888 ? 1 : 2;
            int[] argb = ThumbYuv.toArgb(
                    planes[0].getBuffer(), planes[0].getRowStride(), planes[0].getPixelStride(),
                    planes[1].getBuffer(), planes[1].getRowStride(), planes[1].getPixelStride(),
                    planes[2].getBuffer(), planes[2].getRowStride(), planes[2].getPixelStride(),
                    crop.left, crop.top, w, h, sampleBytes);
            Bitmap full = Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888);
            return scaleDown(full, THUMB_W);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Bitmap scaleDown(Bitmap bmp, int maxW) {
        if (bmp.getWidth() <= maxW) return bmp;
        int h = Math.max(1, Math.round((float) bmp.getHeight() * maxW / bmp.getWidth()));
        Bitmap scaled = Bitmap.createScaledBitmap(bmp, maxW, h, true);
        if (scaled != bmp) bmp.recycle();
        return scaled;
    }

    @Override protected void onDestroy() {
        thumbPool.shutdownNow();
        super.onDestroy();
    }
}
