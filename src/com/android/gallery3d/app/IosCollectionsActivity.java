package com.android.gallery3d.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.LruCache;
import android.util.Size;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Native iOS 26 Photos ("Collections" + "Library") frontend for Gallery2,
 * backed directly by real MediaStore queries with zero external dependencies.
 * Light & Dark adaptive, with floating frosted pill tab bar + circular search button.
 */
public class IosCollectionsActivity extends Activity {
    private static final int REQ_STORAGE = 101;
    private static final int TAB_LIBRARY = 0;
    private static final int TAB_COLLECTIONS = 1;

    private static final class MediaEntry {
        final long id;
        final Uri uri;
        final String title;
        final String bucket;
        final long dateSec;
        final long sizeBytes;
        final boolean isVideo;

        MediaEntry(long id, Uri uri, String title, String bucket, long dateSec, long sizeBytes, boolean isVideo) {
            this.id = id;
            this.uri = uri;
            this.title = title == null ? "" : title;
            this.bucket = bucket == null ? "Other" : bucket;
            this.dateSec = dateSec;
            this.sizeBytes = sizeBytes;
            this.isVideo = isVideo;
        }
    }

    private final Handler mUi = new Handler(Looper.getMainLooper());
    private final ExecutorService mExec = Executors.newFixedThreadPool(2);
    private final LruCache<String, Bitmap> mThumbCache = new LruCache<String, Bitmap>(16 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value.getByteCount();
        }
    };

    private boolean mDark;
    private int mBg, mCard, mPill, mTextPri, mTextSec, mAccent, mStroke, mGlassBar;
    private int mCurrentTab = TAB_COLLECTIONS;
    private boolean mMediaExpanded = true;
    private boolean mUtilExpanded = true;
    private String mFilterLabel = null;
    private List<MediaEntry> mAllMedia = new ArrayList<>();
    private List<MediaEntry> mDisplayMedia = new ArrayList<>();

    private FrameLayout mRoot;
    private ScrollView mScroll;
    private LinearLayout mContent;
    private TextView mTabLibBtn, mTabColBtn;
    private LinearLayout mTabLibWrap, mTabColWrap;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        int uiMode = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        mDark = (uiMode == Configuration.UI_MODE_NIGHT_YES);
        setupPalette();
        setupWindow();
        buildShell();

        if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
            loadMediaAsync();
        } else {
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_STORAGE);
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mExec.shutdownNow();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == REQ_STORAGE) {
            loadMediaAsync();
        }
    }

    private void setupPalette() {
        if (mDark) {
            mBg = 0xFF000000;
            mCard = 0xFF1C1C1E;
            mPill = 0xFF2C2C2E;
            mTextPri = 0xFFFFFFFF;
            mTextSec = 0xFF8E8E93;
            mAccent = 0xFF0A84FF;
            mStroke = 0x24FFFFFF;
            mGlassBar = 0xE61C1C1E;
        } else {
            mBg = 0xFFFFFFFF;
            mCard = 0xFFF2F2F7;
            mPill = 0xFFE5E5EA;
            mTextPri = 0xFF000000;
            mTextSec = 0xFF6C6C70;
            mAccent = 0xFF007AFF;
            mStroke = 0x1A000000;
            mGlassBar = 0xEBFFFFFF;
        }
    }

    private void setupWindow() {
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window w = getWindow();
        w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        w.setStatusBarColor(mBg);
        w.setNavigationBarColor(mBg);
        if (!mDark) {
            w.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        } else {
            w.getDecorView().setSystemUiVisibility(0);
        }
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private GradientDrawable roundBg(int fill, float radiusDp, int strokeColor, float strokeDp) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0 && strokeColor != 0) {
            g.setStroke(dp(strokeDp), strokeColor);
        }
        return g;
    }

    private void buildShell() {
        mRoot = new FrameLayout(this);
        mRoot.setBackgroundColor(mBg);

        mScroll = new ScrollView(this);
        mScroll.setVerticalScrollBarEnabled(false);
        mScroll.setClipToPadding(false);
        mContent = new LinearLayout(this);
        mContent.setOrientation(LinearLayout.VERTICAL);
        mContent.setPadding(dp(16), dp(14), dp(16), dp(136));
        mScroll.addView(mContent, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        mRoot.addView(mScroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Bottom floating frosted pill tab bar (Library | Collections) + circular Search button
        LinearLayout dock = new LinearLayout(this);
        dock.setOrientation(LinearLayout.HORIZONTAL);
        dock.setGravity(Gravity.CENTER_VERTICAL);
        dock.setPadding(dp(18), dp(0), dp(18), dp(18));

        LinearLayout pillBar = new LinearLayout(this);
        pillBar.setOrientation(LinearLayout.HORIZONTAL);
        pillBar.setGravity(Gravity.CENTER_VERTICAL);
        pillBar.setPadding(dp(4), dp(4), dp(4), dp(4));
        pillBar.setBackground(roundBg(mGlassBar, 30, mStroke, 0.75f));
        pillBar.setElevation(dp(10));

        mTabLibWrap = makeTabItem("Library", false, v -> {
            mCurrentTab = TAB_LIBRARY;
            mFilterLabel = null;
            mDisplayMedia = new ArrayList<>(mAllMedia);
            render();
        });
        mTabLibBtn = (TextView) mTabLibWrap.getChildAt(1);

        mTabColWrap = makeTabItem("Collections", true, v -> {
            mCurrentTab = TAB_COLLECTIONS;
            mFilterLabel = null;
            render();
        });
        mTabColBtn = (TextView) mTabColWrap.getChildAt(1);

        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, dp(52), 1f);
        pillBar.addView(mTabLibWrap, tlp);
        pillBar.addView(mTabColWrap, new LinearLayout.LayoutParams(0, dp(52), 1f));

        LinearLayout.LayoutParams pblp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        pblp.rightMargin = dp(12);
        dock.addView(pillBar, pblp);

        FrameLayout searchCircle = new FrameLayout(this);
        searchCircle.setBackground(roundBg(mGlassBar, 30, mStroke, 0.75f));
        searchCircle.setElevation(dp(10));
        TextView sIcon = new TextView(this);
        sIcon.setText("⌕");
        sIcon.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        sIcon.setTextColor(mTextPri);
        sIcon.setGravity(Gravity.CENTER);
        searchCircle.addView(sIcon, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        searchCircle.setOnClickListener(v -> showSearchDialog());
        dock.addView(searchCircle, new LinearLayout.LayoutParams(dp(58), dp(58)));

        FrameLayout.LayoutParams dockLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        mRoot.addView(dock, dockLp);

        setContentView(mRoot);
        render();
    }

    private LinearLayout makeTabItem(String label, boolean isCollections, View.OnClickListener onClick) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setOnClickListener(onClick);
        GlyphView gv = new GlyphView(this, isCollections ? GlyphView.TYPE_STACK : GlyphView.TYPE_PHOTO);
        box.addView(gv, new LinearLayout.LayoutParams(dp(20), dp(20)));
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(0, dp(2), 0, 0);
        box.addView(tv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return box;
    }

    private void updateTabChrome() {
        boolean lib = (mCurrentTab == TAB_LIBRARY);
        mTabLibWrap.setBackground(lib ? roundBg(mDark ? 0x33FFFFFF : 0x1A007AFF, 26, 0, 0) : null);
        mTabColWrap.setBackground(!lib ? roundBg(mDark ? 0x33FFFFFF : 0x1A007AFF, 26, 0, 0) : null);
        ((GlyphView) mTabLibWrap.getChildAt(0)).setTint(lib ? mAccent : mTextPri);
        ((GlyphView) mTabColWrap.getChildAt(0)).setTint(!lib ? mAccent : mTextPri);
        mTabLibBtn.setTextColor(lib ? mAccent : mTextPri);
        mTabColBtn.setTextColor(!lib ? mAccent : mTextPri);
    }

    private void loadMediaAsync() {
        mExec.execute(() -> {
            List<MediaEntry> list = new ArrayList<>();
            ContentResolver cr = getContentResolver();
            // Images
            queryMedia(cr, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false, list);
            // Videos
            queryMedia(cr, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, list);
            Collections.sort(list, (a, b) -> Long.compare(b.dateSec, a.dateSec));
            mUi.post(() -> {
                mAllMedia = list;
                if (mFilterLabel == null) {
                    mDisplayMedia = new ArrayList<>(list);
                }
                render();
            });
        });
    }

    private void queryMedia(ContentResolver cr, Uri baseUri, boolean isVideo, List<MediaEntry> out) {
        String[] proj = {
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
                MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.SIZE
        };
        try (Cursor c = cr.query(baseUri, proj, null, null, MediaStore.MediaColumns.DATE_MODIFIED + " DESC")) {
            if (c == null) return;
            while (c.moveToNext()) {
                long id = c.getLong(0);
                String name = c.getString(1);
                String bucket = c.getString(2);
                long date = c.getLong(3);
                long sz = c.getLong(4);
                Uri uri = ContentUris.withAppendedId(baseUri, id);
                out.add(new MediaEntry(id, uri, name, bucket, date, sz, isVideo));
            }
        } catch (Throwable ignored) {
        }
    }

    private void render() {
        updateTabChrome();
        mContent.removeAllViews();

        // Top Header (matches iOS 26 Collections screenshot)
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(2), dp(8), dp(2), dp(14));

        TextView title = new TextView(this);
        String heading = mFilterLabel != null ? mFilterLabel : (mCurrentTab == TAB_LIBRARY ? "Library" : "Collections");
        title.setText(heading);
        title.setTextColor(mTextPri);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 32);
        title.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (mFilterLabel != null) {
            TextView backBtn = makeCircleIcon("‹", mPill, mTextPri);
            backBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
            backBtn.setOnClickListener(v -> {
                mFilterLabel = null;
                mCurrentTab = TAB_COLLECTIONS;
                render();
            });
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(38), dp(38));
            blp.rightMargin = dp(8);
            header.addView(backBtn, blp);
        }

        TextView moreBtn = makeCircleIcon("•••", mPill, mTextPri);
        moreBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        moreBtn.setOnClickListener(v -> openLegacyGallery());
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(dp(38), dp(38));
        mlp.rightMargin = dp(8);
        header.addView(moreBtn, mlp);

        TextView avatarBtn = makeCircleIcon("A", mDark ? 0xFF0A84FF : 0xFF34C759, Color.WHITE);
        avatarBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        avatarBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        avatarBtn.setOnClickListener(v -> openLegacyGallery());
        header.addView(avatarBtn, new LinearLayout.LayoutParams(dp(38), dp(38)));

        mContent.addView(header);

        if (mCurrentTab == TAB_LIBRARY || mFilterLabel != null) {
            renderLibraryGrid(mDisplayMedia);
        } else {
            renderCollections();
        }
        mScroll.scrollTo(0, 0);
    }

    private TextView makeCircleIcon(String glyph, int bg, int fg) {
        TextView tv = new TextView(this);
        tv.setText(glyph);
        tv.setTextColor(fg);
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(roundBg(bg, 99, mStroke, 0.5f));
        return tv;
    }

    private void renderCollections() {
        // Group counts
        int videoCount = 0, screenshotCount = 0, cameraCount = 0, downloadCount = 0;
        int panoCount = 0, docCount = 0, largeCount = 0;
        Map<String, List<MediaEntry>> buckets = new LinkedHashMap<>();
        Map<String, List<MediaEntry>> days = new LinkedHashMap<>();
        SimpleDateFormat dayFmt = new SimpleDateFormat("MMM d", Locale.US);

        for (MediaEntry m : mAllMedia) {
            if (m.isVideo) videoCount++;
            String bLow = m.bucket.toLowerCase(Locale.US);
            String tLow = m.title.toLowerCase(Locale.US);
            if (bLow.contains("screenshot") || tLow.contains("screenshot")) screenshotCount++;
            if (bLow.contains("camera") || bLow.contains("dcim")) cameraCount++;
            if (bLow.contains("download")) downloadCount++;
            if (tLow.contains("pano")) panoCount++;
            if (tLow.contains("ktp") || tLow.contains("doc") || tLow.contains("scan") || bLow.contains("document")) docCount++;
            if (m.sizeBytes >= 2 * 1024 * 1024) largeCount++;

            buckets.computeIfAbsent(m.bucket, k -> new ArrayList<>()).add(m);
            String day = dayFmt.format(new Date(m.dateSec * 1000L));
            days.computeIfAbsent(day, k -> new ArrayList<>()).add(m);
        }

        // Section 1: Recent Days
        mContent.addView(makeSectionHeader("Recent Days", false, false, v -> {
            mCurrentTab = TAB_LIBRARY;
            mDisplayMedia = new ArrayList<>(mAllMedia);
            render();
        }));
        if (!days.isEmpty()) {
            HorizontalScrollView hsv = new HorizontalScrollView(this);
            hsv.setHorizontalScrollBarEnabled(false);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            int shown = 0;
            for (Map.Entry<String, List<MediaEntry>> e : days.entrySet()) {
                if (shown++ >= 8) break;
                row.addView(makeAlbumCard(e.getKey(), e.getValue().size() + " items", e.getValue().get(0), v -> {
                    mFilterLabel = e.getKey();
                    mDisplayMedia = e.getValue();
                    mCurrentTab = TAB_LIBRARY;
                    render();
                }));
            }
            hsv.addView(row);
            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hlp.bottomMargin = dp(20);
            mContent.addView(hsv, hlp);
        } else {
            TextView empty = new TextView(this);
            empty.setText("No photos yet");
            empty.setTextColor(mTextSec);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            empty.setPadding(dp(4), 0, 0, dp(16));
            mContent.addView(empty);
        }

        // Section 2: Media Types (2-column pill grid, exact screenshot match)
        mContent.addView(makeSectionHeader("Media Types", true, mMediaExpanded, v -> {
            mMediaExpanded = !mMediaExpanded;
            render();
        }));
        if (mMediaExpanded) {
            addPillPair("Videos", videoCount, "▶", "Camera", cameraCount, "◉",
                    v -> openFiltered("Videos", m -> m.isVideo),
                    v -> openFiltered("Camera", m -> m.bucket.toLowerCase(Locale.US).contains("camera") || m.bucket.toLowerCase(Locale.US).contains("dcim")));
            addPillPair("Screenshots", screenshotCount, "▢", "Downloads", downloadCount, "↓",
                    v -> openFiltered("Screenshots", m -> m.bucket.toLowerCase(Locale.US).contains("screenshot") || m.title.toLowerCase(Locale.US).contains("screenshot")),
                    v -> openFiltered("Downloads", m -> m.bucket.toLowerCase(Locale.US).contains("download")));
            addPillPair("Panoramas", panoCount, "▭", "All Media", mAllMedia.size(), "▦",
                    v -> openFiltered("Panoramas", m -> m.title.toLowerCase(Locale.US).contains("pano")),
                    v -> { mCurrentTab = TAB_LIBRARY; mFilterLabel = null; mDisplayMedia = new ArrayList<>(mAllMedia); render(); });
        }

        View sp1 = new View(this);
        mContent.addView(sp1, new LinearLayout.LayoutParams(1, dp(14)));

        // Section 3: Utilities (2-column pill grid matching screenshot)
        mContent.addView(makeSectionHeader("Utilities", true, mUtilExpanded, v -> {
            mUtilExpanded = !mUtilExpanded;
            render();
        }));
        if (mUtilExpanded) {
            addPillPair("Identity Documents", docCount, "▤", "Captured by Me", cameraCount, "⌖",
                    v -> openFiltered("Identity Documents", m -> {
                        String t = m.title.toLowerCase(Locale.US);
                        return t.contains("ktp") || t.contains("doc") || t.contains("scan");
                    }),
                    v -> openFiltered("Captured by Me", m -> m.bucket.toLowerCase(Locale.US).contains("camera") || m.bucket.toLowerCase(Locale.US).contains("dcim")));
            addPillPair("Large Files", largeCount, "▣", "Legacy Albums", buckets.size(), "⊞",
                    v -> openFiltered("Large Files", m -> m.sizeBytes >= 2 * 1024 * 1024),
                    v -> openLegacyGallery());
        }

        View sp2 = new View(this);
        mContent.addView(sp2, new LinearLayout.LayoutParams(1, dp(16)));

        // Section 4: Albums (matches Shared Albums horizontal cards)
        mContent.addView(makeSectionHeader("Albums", false, false, v -> openLegacyGallery()));
        if (!buckets.isEmpty()) {
            HorizontalScrollView hsv = new HorizontalScrollView(this);
            hsv.setHorizontalScrollBarEnabled(false);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (Map.Entry<String, List<MediaEntry>> e : buckets.entrySet()) {
                row.addView(makeAlbumCard(e.getKey(), e.getValue().size() + " items", e.getValue().get(0), v -> {
                    mFilterLabel = e.getKey();
                    mDisplayMedia = e.getValue();
                    mCurrentTab = TAB_LIBRARY;
                    render();
                }));
            }
            hsv.addView(row);
            mContent.addView(hsv);
        }
    }

    private interface Predicate {
        boolean test(MediaEntry m);
    }

    private void openFiltered(String label, Predicate pred) {
        List<MediaEntry> out = new ArrayList<>();
        for (MediaEntry m : mAllMedia) {
            if (pred.test(m)) out.add(m);
        }
        mFilterLabel = label;
        mDisplayMedia = out;
        mCurrentTab = TAB_LIBRARY;
        render();
    }

    private LinearLayout makeSectionHeader(String titleText, boolean collapsible, boolean expanded, View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(2), dp(6), dp(2), dp(10));
        row.setOnClickListener(onClick);

        TextView tv = new TextView(this);
        tv.setText(titleText + "  ›");
        tv.setTextColor(mTextPri);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        tv.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView chev = new TextView(this);
        chev.setText(collapsible ? (expanded ? "⌄" : "›") : "›");
        chev.setTextColor(mAccent);
        chev.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        chev.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        chev.setGravity(Gravity.CENTER);
        chev.setBackground(roundBg(mCard, 99, 0, 0));
        row.addView(chev, new LinearLayout.LayoutParams(dp(28), dp(28)));
        return row;
    }

    private void addPillPair(String t1, int c1, String i1, String t2, int c2, String i2,
                             View.OnClickListener o1, View.OnClickListener o2) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams p1 = new LinearLayout.LayoutParams(0, dp(48), 1f);
        p1.rightMargin = dp(8);
        row.addView(makeUtilPill(i1, t1, c1, o1), p1);
        row.addView(makeUtilPill(i2, t2, c2, o2), new LinearLayout.LayoutParams(0, dp(48), 1f));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.bottomMargin = dp(8);
        mContent.addView(row, rlp);
    }

    private LinearLayout makeUtilPill(String glyph, String label, int count, View.OnClickListener onClick) {
        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setPadding(dp(12), 0, dp(12), 0);
        pill.setBackground(roundBg(mCard, 12, mStroke, 0.5f));
        pill.setOnClickListener(onClick);

        TextView ic = new TextView(this);
        ic.setText(glyph);
        ic.setTextColor(mTextSec);
        ic.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        ic.setPadding(0, 0, dp(8), 0);
        pill.addView(ic);

        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(mTextPri);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        pill.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (count > 0) {
            TextView cv = new TextView(this);
            cv.setText(String.valueOf(count));
            cv.setTextColor(mTextSec);
            cv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            cv.setPadding(dp(6), 0, 0, 0);
            pill.addView(cv);
        }
        return pill;
    }

    private FrameLayout makeAlbumCard(String name, String sub, MediaEntry cover, View.OnClickListener onClick) {
        FrameLayout card = new FrameLayout(this);
        card.setBackground(roundBg(mCard, 16, mStroke, 0.5f));
        card.setClipToOutline(true);
        card.setOnClickListener(onClick);

        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        card.addView(iv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (cover != null) bindThumb(iv, cover, 320);

        View scrim = new View(this);
        scrim.setBackground(new GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                new int[]{0xB8000000, 0x00000000}));
        card.addView(scrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(72), Gravity.BOTTOM));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(dp(10), dp(6), dp(10), dp(10));
        TextView t1 = new TextView(this);
        t1.setText(name);
        t1.setTextColor(Color.WHITE);
        t1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        t1.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        t1.setSingleLine(true);
        t1.setEllipsize(TextUtils.TruncateAt.END);
        TextView t2 = new TextView(this);
        t2.setText(sub);
        t2.setTextColor(0xDDFFFFFF);
        t2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        texts.addView(t1);
        texts.addView(t2);
        card.addView(texts, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(136), dp(136));
        lp.rightMargin = dp(10);
        card.setLayoutParams(lp);
        return card;
    }

    private void renderLibraryGrid(List<MediaEntry> items) {
        if (items.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("No photos or videos in this view");
            empty.setTextColor(mTextSec);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, dp(80), 0, 0);
            mContent.addView(empty);
            return;
        }
        int cols = 3;
        int totalW = getResources().getDisplayMetrics().widthPixels - dp(32);
        int cell = (totalW - dp(8)) / cols;
        for (int i = 0; i < items.size(); i += cols) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int c = 0; c < cols; c++) {
                int idx = i + c;
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(cell, cell);
                if (c < cols - 1) clp.rightMargin = dp(4);
                if (idx < items.size()) {
                    final MediaEntry m = items.get(idx);
                    FrameLayout tile = new FrameLayout(this);
                    tile.setBackground(roundBg(mCard, 8, 0, 0));
                    tile.setClipToOutline(true);
                    ImageView iv = new ImageView(this);
                    iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    tile.addView(iv, new FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                    bindThumb(iv, m, cell);
                    if (m.isVideo) {
                        TextView vid = new TextView(this);
                        vid.setText("▶");
                        vid.setTextColor(Color.WHITE);
                        vid.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                        vid.setGravity(Gravity.CENTER);
                        vid.setBackground(roundBg(0x99000000, 99, 0, 0));
                        FrameLayout.LayoutParams vlp = new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.BOTTOM | Gravity.END);
                        vlp.setMargins(0, 0, dp(6), dp(6));
                        tile.addView(vid, vlp);
                    }
                    tile.setOnClickListener(v -> openItem(m));
                    row.addView(tile, clp);
                } else {
                    row.addView(new View(this), clp);
                }
            }
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.bottomMargin = dp(4);
            mContent.addView(row, rlp);
        }
    }

    private void bindThumb(ImageView iv, MediaEntry m, int px) {
        String key = m.uri.toString();
        String ivTag = key + "@" + System.identityHashCode(iv);
        iv.setTag(ivTag);
        Bitmap cached = mThumbCache.get(key);
        if (cached != null) {
            iv.setImageBitmap(cached);
            return;
        }
        iv.setImageBitmap(null);
        mExec.execute(() -> {
            Bitmap bm = null;
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    bm = getContentResolver().loadThumbnail(m.uri, new Size(px, px), null);
                }
            } catch (Throwable ignored) {
            }
            if (bm == null) return;
            final Bitmap finalBm = bm;
            mThumbCache.put(key, finalBm);
            mUi.post(() -> {
                if (ivTag.equals(iv.getTag())) {
                    iv.setImageBitmap(finalBm);
                }
            });
        });
    }

    private void openItem(MediaEntry m) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(m.uri, m.isVideo ? "video/*" : "image/*");
            i.setClass(this, GalleryActivity.class);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(i);
        } catch (Throwable t) {
            Toast.makeText(this, "Cannot open item", Toast.LENGTH_SHORT).show();
        }
    }

    private void openLegacyGallery() {
        Intent i = new Intent(this, GalleryActivity.class);
        startActivity(i);
    }

    private void showSearchDialog() {
        EditText input = new EditText(this);
        input.setHint("Search photos, albums, dates...");
        input.setSingleLine(true);
        input.setPadding(dp(20), dp(14), dp(20), dp(14));
        new AlertDialog.Builder(this, mDark ? android.R.style.Theme_DeviceDefault_Dialog_Alert : android.R.style.Theme_DeviceDefault_Light_Dialog_Alert)
                .setTitle("Search Library")
                .setView(input)
                .setPositiveButton("Search", (d, w) -> {
                    String q = input.getText().toString().trim().toLowerCase(Locale.US);
                    if (q.isEmpty()) return;
                    openFiltered("“" + q + "”", m ->
                            m.title.toLowerCase(Locale.US).contains(q)
                            || m.bucket.toLowerCase(Locale.US).contains(q));
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static final class GlyphView extends View {
        static final int TYPE_PHOTO = 1;
        static final int TYPE_STACK = 2;
        private final int mType;
        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mRect = new RectF();
        private final Path mPath = new Path();

        GlyphView(Activity ctx, int type) {
            super(ctx);
            mType = type;
            mPaint.setStyle(Paint.Style.STROKE);
            mPaint.setStrokeWidth(ctx.getResources().getDisplayMetrics().density * 1.7f);
            mPaint.setStrokeCap(Paint.Cap.ROUND);
            mPaint.setStrokeJoin(Paint.Join.ROUND);
        }

        void setTint(int color) {
            mPaint.setColor(color);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            if (mType == TYPE_PHOTO) {
                mPaint.setStyle(Paint.Style.STROKE);
                mRect.set(w * 0.12f, h * 0.18f, w * 0.88f, h * 0.84f);
                canvas.drawRoundRect(mRect, w * 0.14f, w * 0.14f, mPaint);
                mPath.reset();
                mPath.moveTo(w * 0.18f, h * 0.72f);
                mPath.lineTo(w * 0.39f, h * 0.48f);
                mPath.lineTo(w * 0.56f, h * 0.66f);
                mPath.lineTo(w * 0.70f, h * 0.53f);
                mPath.lineTo(w * 0.84f, h * 0.72f);
                canvas.drawPath(mPath, mPaint);
            } else {
                mPaint.setStyle(Paint.Style.FILL);
                mRect.set(w * 0.15f, h * 0.34f, w * 0.85f, h * 0.86f);
                canvas.drawRoundRect(mRect, w * 0.14f, w * 0.14f, mPaint);
                mRect.set(w * 0.25f, h * 0.20f, w * 0.75f, h * 0.29f);
                canvas.drawRoundRect(mRect, w * 0.08f, w * 0.08f, mPaint);
                mRect.set(w * 0.34f, h * 0.09f, w * 0.66f, h * 0.16f);
                canvas.drawRoundRect(mRect, w * 0.06f, w * 0.06f, mPaint);
            }
        }
    }
}
