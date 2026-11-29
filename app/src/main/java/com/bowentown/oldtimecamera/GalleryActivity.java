package com.bowentown.oldtimecamera;

import android.app.AlertDialog;
import android.app.RecoverableSecurityException;
import android.content.ClipData;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.LruCache;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.IntentSenderRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.RequiresApi;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * In-app darkroom archive: browse exposed frames, inspect in a swipeable
 * lightbox, share/delete, and assemble 35mm contact sheets.
 */
public final class GalleryActivity extends ComponentActivity {

    private static final String FILTER_ALL = "__all__";
    private static final String FILTER_NEGATIVES = "__neg__";

    private final List<PhotoSaver.PhotoItem> allItems = new ArrayList<>();
    private final List<PhotoSaver.PhotoItem> items = new ArrayList<>();
    private final Map<String, String> stockTagCache = new HashMap<>();
    private final Set<String> negativeUriKeys = new HashSet<>();
    private String activeFilter = FILTER_ALL;
    private final Set<Uri> selectedUris = new LinkedHashSet<>();
    /**
     * Two decode threads with a bounded queue: an unbounded pool accumulated hundreds of
     * stale thumbnail jobs when the grid was flung quickly.
     */
    private final ExecutorService worker = new ThreadPoolExecutor(0, 2, 30L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(48), new ThreadPoolExecutor.DiscardOldestPolicy());
    private final Handler main = new Handler(Looper.getMainLooper());

    private LruCache<String, Bitmap> thumbCache;
    private GridView gridView;
    private HorizontalScrollView filterScroll;
    private LinearLayout filterContainer;
    private TextView subtitleView, emptyView, sheetToggleBtn, makeSheetBtn;
    private LinearLayout sheetSelectBar;
    private View lightboxOverlay;
    private ImageView lightboxImage;
    private TextView lightboxTitle, lightboxMeta;
    private View lightboxRedevelop, lightboxRedevelopDivider;
    private View lightboxAiCritique, lightboxAiDivider;
    private View lightboxAiCard, lightboxAiRows;
    private TextView lightboxAiStatus, lightboxAiGood, lightboxAiIssue, lightboxAiNext;
    private boolean aiBusy = false;

    private CameraPrefs prefs;
    private FrameAdapter adapter;
    private boolean selectMode = false;
    private int lightboxIndex = -1;
    private Uri pendingDeleteUri;
    private Bitmap lightboxBitmap;
    private NegativeVault.Entry currentNegativeEntry;
    private float lightboxScale = 1f;
    private float lightboxTx = 0f;
    private float lightboxTy = 0f;
    private boolean lightboxPinching = false;

    private final ActivityResultLauncher<IntentSenderRequest> deleteSenderLauncher =
            registerForActivityResult(new ActivityResultContracts.StartIntentSenderForResult(), result -> {
                if (result.getResultCode() == RESULT_OK) {
                    onPhotoRemoved(pendingDeleteUri);
                } else if (pendingDeleteUri != null) {
                    Toast.makeText(this, R.string.gallery_delete_failed, Toast.LENGTH_SHORT).show();
                }
                pendingDeleteUri = null;
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_gallery);

        prefs = new CameraPrefs(this);
        int cacheKb = (int) (Runtime.getRuntime().maxMemory() / 1024L / 8L);
        thumbCache = new LruCache<String, Bitmap>(Math.max(4096, cacheKb)) {
            @Override
            protected int sizeOf(String key, Bitmap value) {
                return value.getByteCount() / 1024;
            }
            // Deliberately no entryRemoved() recycling here: an evicted bitmap may still be
            // bound to a visible ImageView, and drawing a recycled bitmap throws. The cache
            // is capped at 1/8 of the heap and thumbnails are sampled on decode, which is
            // what actually bounds memory.
        };

        View root = findViewById(R.id.galleryRoot);
        FilmUiHelper.applySystemBarPadding(root);

        gridView = findViewById(R.id.galleryGrid);
        filterScroll = findViewById(R.id.galleryFilterScroll);
        filterContainer = findViewById(R.id.galleryFilterContainer);
        subtitleView = findViewById(R.id.gallerySubtitle);
        emptyView = findViewById(R.id.galleryEmpty);
        sheetToggleBtn = findViewById(R.id.gallerySheetToggle);
        sheetSelectBar = findViewById(R.id.sheetSelectBar);
        makeSheetBtn = findViewById(R.id.makeSheetButton);
        lightboxOverlay = findViewById(R.id.lightboxOverlay);
        lightboxImage = findViewById(R.id.lightboxImage);
        lightboxTitle = findViewById(R.id.lightboxTitle);
        lightboxMeta = findViewById(R.id.lightboxMeta);
        lightboxRedevelop = findViewById(R.id.lightboxRedevelop);
        lightboxRedevelopDivider = findViewById(R.id.lightboxRedevelopDivider);
        lightboxAiCritique = findViewById(R.id.lightboxAiCritique);
        lightboxAiDivider = findViewById(R.id.lightboxAiDivider);
        lightboxAiCard = findViewById(R.id.lightboxAiCard);
        lightboxAiRows = findViewById(R.id.lightboxAiRows);
        lightboxAiStatus = findViewById(R.id.lightboxAiStatus);
        lightboxAiGood = findViewById(R.id.lightboxAiGood);
        lightboxAiIssue = findViewById(R.id.lightboxAiIssue);
        lightboxAiNext = findViewById(R.id.lightboxAiNext);

        adapter = new FrameAdapter();
        gridView.setAdapter(adapter);

        findViewById(R.id.galleryBack).setOnClickListener(v -> finish());
        sheetToggleBtn.setOnClickListener(v -> toggleSelectMode());
        makeSheetBtn.setOnClickListener(v -> exportContactSheet());

        findViewById(R.id.lightboxClose).setOnClickListener(v -> closeLightbox());
        findViewById(R.id.lightboxShare).setOnClickListener(v -> shareCurrent());
        lightboxRedevelop.setOnClickListener(v -> onRedevelopTapped());
        findViewById(R.id.lightboxDelete).setOnClickListener(v -> confirmDeleteCurrent());
        lightboxAiCritique.setOnClickListener(v -> onAiCritiqueTapped());
        findViewById(R.id.lightboxAiRetry).setOnClickListener(v -> requestAiCritique(true));
        findViewById(R.id.lightboxAiDismiss).setOnClickListener(v -> lightboxAiCard.setVisibility(View.GONE));

        syncLightboxAiVisibility();
        setupLightboxGestures();
        loadPhotos();
    }

    private void syncLightboxAiVisibility() {
        int vis = AiKeyStore.hasApiKey(this) ? View.VISIBLE : View.GONE;
        if (lightboxAiCritique != null) lightboxAiCritique.setVisibility(vis);
        if (lightboxAiDivider != null) lightboxAiDivider.setVisibility(vis);
    }

    private void resetLightboxZoom() {
        lightboxScale = 1f;
        lightboxTx = 0f;
        lightboxTy = 0f;
        lightboxPinching = false;
        if (lightboxImage != null) {
            lightboxImage.setScaleX(1f);
            lightboxImage.setScaleY(1f);
            lightboxImage.setTranslationX(0f);
            lightboxImage.setTranslationY(0f);
        }
    }

    private void applyLightboxTransform() {
        if (lightboxImage == null) return;
        lightboxScale = Math.max(1f, Math.min(4f, lightboxScale));
        if (lightboxScale <= 1.01f) {
            lightboxScale = 1f;
            lightboxTx = 0f;
            lightboxTy = 0f;
        } else {
            float maxTx = Math.max(0f, lightboxImage.getWidth() * (lightboxScale - 1f) * 0.5f);
            float maxTy = Math.max(0f, lightboxImage.getHeight() * (lightboxScale - 1f) * 0.5f);
            lightboxTx = Math.max(-maxTx, Math.min(maxTx, lightboxTx));
            lightboxTy = Math.max(-maxTy, Math.min(maxTy, lightboxTy));
        }
        lightboxImage.setScaleX(lightboxScale);
        lightboxImage.setScaleY(lightboxScale);
        lightboxImage.setTranslationX(lightboxTx);
        lightboxImage.setTranslationY(lightboxTy);
    }

    private void setupLightboxGestures() {
        ScaleGestureDetector pinch = new ScaleGestureDetector(this,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override
                    public boolean onScaleBegin(ScaleGestureDetector detector) {
                        lightboxPinching = true;
                        return true;
                    }

                    @Override
                    public boolean onScale(ScaleGestureDetector detector) {
                        float prev = lightboxScale;
                        lightboxScale = Math.max(1f, Math.min(4f, lightboxScale * detector.getScaleFactor()));
                        float ratio = prev > 0f ? (lightboxScale / prev) : 1f;
                        float cx = lightboxImage.getWidth() * 0.5f;
                        float cy = lightboxImage.getHeight() * 0.5f;
                        lightboxTx = (lightboxTx - (detector.getFocusX() - cx)) * ratio
                                + (detector.getFocusX() - cx);
                        lightboxTy = (lightboxTy - (detector.getFocusY() - cy)) * ratio
                                + (detector.getFocusY() - cy);
                        applyLightboxTransform();
                        return true;
                    }

                    @Override
                    public void onScaleEnd(ScaleGestureDetector detector) {
                        lightboxImage.postDelayed(() -> lightboxPinching = false, 120L);
                    }
                });

        GestureDetector gesture = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                if (lightboxScale > 1.15f) {
                    resetLightboxZoom();
                } else {
                    lightboxScale = 2.5f;
                    float cx = lightboxImage.getWidth() * 0.5f;
                    float cy = lightboxImage.getHeight() * 0.5f;
                    lightboxTx = (cx - e.getX()) * (lightboxScale - 1f);
                    lightboxTy = (cy - e.getY()) * (lightboxScale - 1f);
                    applyLightboxTransform();
                }
                return true;
            }

            @Override
            public boolean onScroll(MotionEvent e1, MotionEvent e2, float distanceX, float distanceY) {
                if (lightboxPinching || lightboxScale <= 1.02f) return false;
                lightboxTx -= distanceX;
                lightboxTy -= distanceY;
                applyLightboxTransform();
                return true;
            }

            @Override
            public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                if (lightboxPinching || lightboxScale > 1.05f || e1 == null || e2 == null) return false;
                float dx = e2.getX() - e1.getX();
                if (Math.abs(dx) > 90 && Math.abs(vx) > 200) {
                    if (dx < 0 && lightboxIndex + 1 < items.size()) {
                        openLightbox(lightboxIndex + 1);
                        return true;
                    } else if (dx > 0 && lightboxIndex - 1 >= 0) {
                        openLightbox(lightboxIndex - 1);
                        return true;
                    }
                }
                return false;
            }
        });

        lightboxImage.setOnTouchListener((v, event) -> {
            boolean handled = pinch.onTouchEvent(event);
            if (!pinch.isInProgress()) {
                handled |= gesture.onTouchEvent(event);
            }
            return handled;
        });
    }

    private void loadPhotos() {
        try {
            worker.execute(() -> {
                List<PhotoSaver.PhotoItem> loaded = PhotoSaver.loadAlbumPhotos(this);
                String queryError = PhotoSaver.lastQueryError;
                main.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    allItems.clear();
                    allItems.addAll(loaded);
                    applyFilterAndRefresh();
                    if (queryError != null && allItems.isEmpty()) {
                        Toast.makeText(this, getString(R.string.gallery_query_failed, queryError),
                                Toast.LENGTH_LONG).show();
                    }
                    if (!allItems.isEmpty()) {
                        prefs.setLastPhotoUri(allItems.get(0).uri);
                        indexMetadataForFiltersAsync(new ArrayList<>(allItems));
                    } else {
                        prefs.setLastPhotoUri(null);
                        filterScroll.setVisibility(View.GONE);
                    }
                });
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // Activity is going away.
        }
    }

    private void indexMetadataForFiltersAsync(List<PhotoSaver.PhotoItem> snapshot) {
        try {
            worker.execute(() -> {
                Map<String, String> newlyParsed = new HashMap<>();
                Set<String> foundNegs = new HashSet<>();
                int scanCap = Math.min(snapshot.size(), 120);
                for (int i = 0; i < scanCap; i++) {
                    PhotoSaver.PhotoItem it = snapshot.get(i);
                    String key = it.uri.toString();
                    if (!stockTagCache.containsKey(key)) {
                        newlyParsed.put(key, PhotoSaver.readRecipeStockId(this, it.uri));
                    }
                    if (NegativeVault.findNegative(this, it.uri, it.displayName) != null) {
                        foundNegs.add(key);
                    }
                }
                main.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    stockTagCache.putAll(newlyParsed);
                    negativeUriKeys.clear();
                    negativeUriKeys.addAll(foundNegs);
                    rebuildFilterChips();
                    if (!FILTER_ALL.equals(activeFilter)) {
                        applyFilterAndRefresh();
                    }
                });
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
        }
    }

    private void rebuildFilterChips() {
        if (filterContainer == null || filterScroll == null) return;
        Set<String> presentStocks = new LinkedHashSet<>();
        for (PhotoSaver.PhotoItem it : allItems) {
            String st = stockTagCache.get(it.uri.toString());
            if (st != null && !st.isEmpty()) {
                presentStocks.add(st);
            }
        }
        boolean hasNegs = !negativeUriKeys.isEmpty();
        if (allItems.size() < 2 || (!hasNegs && presentStocks.isEmpty())) {
            filterScroll.setVisibility(View.GONE);
            if (!FILTER_ALL.equals(activeFilter)) {
                activeFilter = FILTER_ALL;
                applyFilterAndRefresh();
            }
            return;
        }
        if (FILTER_NEGATIVES.equals(activeFilter) && !hasNegs) {
            activeFilter = FILTER_ALL;
        } else if (!FILTER_ALL.equals(activeFilter) && !FILTER_NEGATIVES.equals(activeFilter)
                && !presentStocks.contains(activeFilter)) {
            activeFilter = FILTER_ALL;
        }

        filterContainer.removeAllViews();
        addFilterChip(FILTER_ALL, getString(R.string.gallery_filter_all));
        if (hasNegs) {
            addFilterChip(FILTER_NEGATIVES,
                    getString(R.string.gallery_filter_negatives, negativeUriKeys.size()));
        }
        for (FilmPreset preset : FilmPresets.all()) {
            if (presentStocks.contains(preset.id)) {
                addFilterChip(preset.id, preset.name);
            }
        }
        filterScroll.setVisibility(View.VISIBLE);
    }

    private void addFilterChip(String filterKey, String label) {
        boolean selected = filterKey.equals(activeFilter);
        TextView chip = new TextView(this);
        chip.setTextAppearance(R.style.TextMonoCaption);
        chip.setText(label);
        chip.setGravity(Gravity.CENTER);
        int ph = FilmUiHelper.dp(this, 10);
        chip.setPadding(ph, 0, ph, 0);
        chip.setBackgroundResource(selected ? R.drawable.bg_segment_active : R.drawable.bg_chip);
        chip.setTextColor(getColor(selected ? R.color.ink : R.color.paper_soft));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, FilmUiHelper.dp(this, 26));
        lp.setMarginEnd(FilmUiHelper.dp(this, 6));
        chip.setLayoutParams(lp);
        chip.setOnClickListener(v -> {
            if (filterKey.equals(activeFilter)) return;
            activeFilter = filterKey;
            rebuildFilterChips();
            applyFilterAndRefresh();
        });
        filterContainer.addView(chip);
    }

    private void applyFilterAndRefresh() {
        items.clear();
        for (PhotoSaver.PhotoItem it : allItems) {
            String key = it.uri.toString();
            if (FILTER_ALL.equals(activeFilter)) {
                items.add(it);
            } else if (FILTER_NEGATIVES.equals(activeFilter)) {
                if (negativeUriKeys.contains(key)) items.add(it);
            } else {
                String st = stockTagCache.get(key);
                if (activeFilter.equals(st)) items.add(it);
            }
        }
        adapter.notifyDataSetChanged();
        subtitleView.setText(getString(R.string.gallery_frames, items.size()));
        emptyView.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
        sheetToggleBtn.setVisibility(items.size() >= 2 ? View.VISIBLE : View.GONE);
    }

    private void toggleSelectMode() {
        selectMode = !selectMode;
        selectedUris.clear();
        sheetSelectBar.setVisibility(selectMode ? View.VISIBLE : View.GONE);
        sheetToggleBtn.setText(selectMode ? R.string.cancel : R.string.gallery_contact_sheet);
        updateMakeSheetButton();
        adapter.notifyDataSetChanged();
    }

    private void updateMakeSheetButton() {
        int count = selectedUris.size();
        makeSheetBtn.setText(getString(R.string.gallery_make_sheet, count));
        boolean ready = count >= 2;
        makeSheetBtn.setAlpha(ready ? 1f : 0.42f);
        makeSheetBtn.setEnabled(ready);
    }

    private void exportContactSheet() {
        if (selectedUris.size() < 2) return;
        List<Uri> copy = new ArrayList<>(selectedUris);
        makeSheetBtn.setEnabled(false);
        worker.execute(() -> {
            try {
                Uri out = PhotoSaver.buildContactSheet(this, copy, prefs.getRollNumber());
                prefs.setLastPhotoUri(out);
                main.post(() -> {
                    Toast.makeText(this, R.string.gallery_sheet_saved, Toast.LENGTH_SHORT).show();
                    if (selectMode) toggleSelectMode();
                    loadPhotos();
                });
            } catch (Exception e) {
                main.post(() -> {
                    makeSheetBtn.setEnabled(true);
                    Toast.makeText(this, R.string.save_failed, Toast.LENGTH_SHORT).show();
                });
            }
        });
    }

    private void openLightbox(int index) {
        if (index < 0 || index >= items.size()) return;
        lightboxIndex = index;
        resetLightboxZoom();
        syncLightboxAiVisibility();
        PhotoSaver.PhotoItem item = items.get(index);
        String dateLabel = item.dateMillis > 0
                ? new SimpleDateFormat("yyyy.MM.dd  HH:mm", Locale.US).format(new Date(item.dateMillis))
                : item.displayName;
        lightboxTitle.setText(String.format(Locale.US, "%d / %d  ·  %s",
                index + 1, items.size(), dateLabel));
        lightboxMeta.setVisibility(View.GONE);
        lightboxAiCard.setVisibility(View.GONE);
        currentNegativeEntry = null;
        lightboxRedevelop.setVisibility(View.GONE);
        lightboxRedevelopDivider.setVisibility(View.GONE);
        lightboxOverlay.setVisibility(View.VISIBLE);

        worker.execute(() -> {
            Bitmap bmp = PhotoSaver.decodeScaledUri(this, item.uri, 2048);
            String exifSummary = PhotoSaver.readDisplayExifSummary(this, item.uri);
            AiCoachMath.AiAdvice cachedAi = prefs.getAiAdvice(item.uri.toString());
            NegativeVault.Entry negEntry = NegativeVault.findNegative(
                    this, item.uri, item.displayName);
            final String metaText = exifSummary;
            main.post(() -> {
                if (lightboxIndex != index) {
                    if (bmp != null) bmp.recycle();
                    return;
                }
                Bitmap old = lightboxBitmap;
                lightboxBitmap = bmp;
                lightboxImage.setImageBitmap(bmp);
                currentNegativeEntry = negEntry;
                int negVis = negEntry != null ? View.VISIBLE : View.GONE;
                lightboxRedevelop.setVisibility(negVis);
                lightboxRedevelopDivider.setVisibility(negVis);
                if (!metaText.isEmpty()) {
                    lightboxMeta.setText(metaText);
                    lightboxMeta.setVisibility(View.VISIBLE);
                }
                if (cachedAi != null) {
                    showCritiqueCard(cachedAi);
                }
                if (old != null && !old.isRecycled()) old.recycle();
            });
        });
    }

    private void onRedevelopTapped() {
        if (currentNegativeEntry == null) return;
        int initialIdx = FilmPresets.indexOfId(
                prefs.getPresetId(FilmPresets.all()[FilmPresets.DEFAULT_INDEX].id));
        DarkroomEditorDialog.showRedevelop(this, prefs, currentNegativeEntry, initialIdx,
                (savedUri, thumb) -> {
                    if (thumb != null && !thumb.isRecycled()) thumb.recycle();
                    prefs.setLastPhotoUri(savedUri);
                    closeLightbox();
                    loadPhotos();
                });
    }

    private void onAiCritiqueTapped() {
        if (lightboxIndex < 0 || lightboxIndex >= items.size()) return;
        if (!AiKeyStore.hasApiKey(this)) {
            AiSettingsDialog.show(this, prefs, () -> requestAiCritique(true));
            return;
        }
        String key = items.get(lightboxIndex).uri.toString();
        AiCoachMath.AiAdvice cached = prefs.getAiAdvice(key);
        if (cached != null) {
            if (lightboxAiCard.getVisibility() == View.VISIBLE) {
                lightboxAiCard.setVisibility(View.GONE);
            } else {
                showCritiqueCard(cached);
            }
            return;
        }
        requestAiCritique(false);
    }

    private void requestAiCritique(boolean forceRefresh) {
        if (aiBusy || lightboxIndex < 0 || lightboxIndex >= items.size()) return;
        if (!AiKeyStore.hasApiKey(this)) {
            AiSettingsDialog.show(this, prefs, () -> requestAiCritique(true));
            return;
        }
        final int targetIdx = lightboxIndex;
        final PhotoSaver.PhotoItem item = items.get(targetIdx);
        final String key = item.uri.toString();
        if (!forceRefresh) {
            AiCoachMath.AiAdvice cached = prefs.getAiAdvice(key);
            if (cached != null) {
                showCritiqueCard(cached);
                return;
            }
        }
        aiBusy = true;
        lightboxAiRows.setVisibility(View.GONE);
        lightboxAiStatus.setText(R.string.ai_critique_thinking);
        lightboxAiStatus.setTextColor(getColor(R.color.paper_soft));
        lightboxAiStatus.setVisibility(View.VISIBLE);
        lightboxAiCard.setVisibility(View.VISIBLE);

        boolean zh = getResources().getConfiguration().getLocales().get(0)
                .getLanguage().startsWith("zh");
        worker.execute(() -> {
            Bitmap scaled = null;
            AiCoachMath.AiAdvice advice = null;
            String err = null;
            try {
                if (prefs.isAiVisionEnabled()) {
                    scaled = PhotoSaver.decodeScaledUri(this, item.uri, 768);
                }
                String exif = PhotoSaver.readDisplayExifSummary(this, item.uri);
                advice = AiCoachClient.reviewPrint(this, prefs, scaled, exif, zh);
                prefs.recordAiAdvice(key, advice);
            } catch (Exception e) {
                err = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            } finally {
                if (scaled != null && !scaled.isRecycled()) scaled.recycle();
            }
            final AiCoachMath.AiAdvice res = advice;
            final String failure = err;
            main.post(() -> {
                aiBusy = false;
                if (isFinishing() || isDestroyed() || lightboxIndex != targetIdx) return;
                if (res != null) {
                    showCritiqueCard(res);
                } else {
                    lightboxAiRows.setVisibility(View.GONE);
                    lightboxAiStatus.setText(String.valueOf(failure));
                    lightboxAiStatus.setTextColor(getColor(R.color.accent));
                    lightboxAiStatus.setVisibility(View.VISIBLE);
                    lightboxAiCard.setVisibility(View.VISIBLE);
                }
            });
        });
    }

    private void showCritiqueCard(AiCoachMath.AiAdvice a) {
        lightboxAiStatus.setVisibility(View.GONE);
        lightboxAiRows.setVisibility(View.VISIBLE);
        lightboxAiGood.setText(getString(R.string.ai_coach_diag_label) + " · " + a.diagnosis);
        lightboxAiIssue.setText(getString(R.string.ai_coach_act_label) + " · " + a.action);
        StringBuilder tip = new StringBuilder();
        if (!a.recommendedPresetId.isEmpty()) {
            tip.append(FilmPresets.all()[FilmPresets.indexOfId(a.recommendedPresetId)].name);
        }
        if (Math.abs(a.evDelta) >= 0.25f) {
            if (tip.length() > 0) tip.append(" · ");
            tip.append(String.format(Locale.US, "EV %+.1f", a.evDelta));
        }
        String tipStr = tip.toString();
        lightboxAiNext.setText(tipStr);
        lightboxAiGood.setVisibility(a.diagnosis.isEmpty() ? View.GONE : View.VISIBLE);
        lightboxAiIssue.setVisibility(a.action.isEmpty() ? View.GONE : View.VISIBLE);
        lightboxAiNext.setVisibility(tipStr.isEmpty() ? View.GONE : View.VISIBLE);
        lightboxAiCard.setVisibility(View.VISIBLE);
    }

    private void closeLightbox() {
        resetLightboxZoom();
        lightboxOverlay.setVisibility(View.GONE);
        lightboxAiCard.setVisibility(View.GONE);
        currentNegativeEntry = null;
        lightboxRedevelop.setVisibility(View.GONE);
        lightboxRedevelopDivider.setVisibility(View.GONE);
        lightboxIndex = -1;
        lightboxImage.setImageDrawable(null);
        if (lightboxBitmap != null && !lightboxBitmap.isRecycled()) {
            lightboxBitmap.recycle();
            lightboxBitmap = null;
        }
    }

    private void shareCurrent() {
        if (lightboxIndex < 0 || lightboxIndex >= items.size()) return;
        Uri uri = items.get(lightboxIndex).uri;
        String mime = getContentResolver().getType(uri);
        Intent share = new Intent(Intent.ACTION_SEND);
        share.setType(mime != null ? mime : "image/jpeg");
        share.putExtra(Intent.EXTRA_STREAM, uri);
        // ClipData is what actually carries the read grant to the chosen target on
        // strict receiving apps; the flag alone is not always enough.
        share.setClipData(ClipData.newUri(getContentResolver(), "OldTimeCamera print", uri));
        share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(Intent.createChooser(share, getString(R.string.gallery_share)));
        } catch (android.content.ActivityNotFoundException e) {
            Toast.makeText(this, R.string.gallery_share_failed, Toast.LENGTH_SHORT).show();
        }
    }

    private void confirmDeleteCurrent() {
        if (lightboxIndex < 0 || lightboxIndex >= items.size()) return;
        Uri uri = items.get(lightboxIndex).uri;
        new AlertDialog.Builder(this)
                .setMessage(R.string.gallery_delete_confirm)
                .setPositiveButton(R.string.gallery_delete, (d, w) -> performDelete(uri))
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void performDelete(Uri uri) {
        try {
            if ("file".equals(uri.getScheme()) && uri.getPath() != null) {
                File f = new File(uri.getPath());
                if (f.delete()) {
                    onPhotoRemoved(uri);
                } else {
                    Toast.makeText(this, R.string.gallery_delete_failed, Toast.LENGTH_SHORT).show();
                }
                return;
            }
            int deleted = getContentResolver().delete(uri, null, null);
            if (deleted > 0) {
                onPhotoRemoved(uri);
                return;
            }
        } catch (SecurityException se) {
            if (Build.VERSION.SDK_INT >= 30) {
                launchDeleteRequestApi30(uri);
                return;
            } else if (Build.VERSION.SDK_INT == 29) {
                if (handleRecoverableApi29(uri, se)) return;
            }
        } catch (Exception e) {
            Toast.makeText(this, R.string.gallery_delete_failed, Toast.LENGTH_SHORT).show();
            return;
        }
        if (Build.VERSION.SDK_INT >= 30) {
            launchDeleteRequestApi30(uri);
            return;
        }
        // API 26-29 without a recoverable intent: tell the user instead of doing nothing.
        Toast.makeText(this, R.string.gallery_delete_failed, Toast.LENGTH_SHORT).show();
    }

    @RequiresApi(30)
    private void launchDeleteRequestApi30(Uri uri) {
        pendingDeleteUri = uri;
        IntentSenderRequest req = new IntentSenderRequest.Builder(
                MediaStore.createDeleteRequest(getContentResolver(),
                        Collections.singletonList(uri)).getIntentSender()).build();
        deleteSenderLauncher.launch(req);
    }

    @RequiresApi(29)
    private boolean handleRecoverableApi29(Uri uri, SecurityException se) {
        if (se instanceof RecoverableSecurityException) {
            pendingDeleteUri = uri;
            RecoverableSecurityException rse = (RecoverableSecurityException) se;
            IntentSenderRequest req = new IntentSenderRequest.Builder(
                    rse.getUserAction().getActionIntent().getIntentSender()).build();
            deleteSenderLauncher.launch(req);
            return true;
        }
        return false;
    }

    private void onPhotoRemoved(Uri uri) {
        if (uri == null) return;
        String removedName = "";
        for (PhotoSaver.PhotoItem it : items) {
            if (uri.equals(it.uri)) {
                removedName = it.displayName != null ? it.displayName : "";
                break;
            }
        }
        final String finalName = removedName;
        try {
            worker.execute(() -> NegativeVault.deleteForPrint(this, uri, finalName));
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
        }
        Toast.makeText(this, R.string.gallery_deleted, Toast.LENGTH_SHORT).show();
        closeLightbox();
        thumbCache.remove(uri.toString());
        loadPhotos();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (lightboxOverlay.getVisibility() == View.VISIBLE) {
            closeLightbox();
            return;
        }
        if (selectMode) {
            toggleSelectMode();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        worker.shutdownNow();
        closeLightbox();
        main.removeCallbacksAndMessages(null);
        thumbCache.evictAll();
        super.onDestroy();
    }

    private final class FrameAdapter extends BaseAdapter {

        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public Object getItem(int position) {
            return items.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            FrameLayout cell;
            ImageView img;
            ImageView check;
            if (convertView == null) {
                int cellSize = (parent.getWidth() > 0)
                        ? (parent.getWidth() - FilmUiHelper.dp(GalleryActivity.this, 20)) / 3
                        : FilmUiHelper.dp(GalleryActivity.this, 112);
                cell = new FrameLayout(GalleryActivity.this);
                cell.setLayoutParams(new GridView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, cellSize));
                cell.setBackgroundResource(R.drawable.bg_gallery_cell);
                cell.setClipToOutline(true);

                img = new ImageView(GalleryActivity.this);
                img.setScaleType(ImageView.ScaleType.CENTER_CROP);
                cell.addView(img, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

                check = new ImageView(GalleryActivity.this);
                int badgeSize = FilmUiHelper.dp(GalleryActivity.this, 22);
                FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                        badgeSize, badgeSize, Gravity.TOP | Gravity.END);
                int m = FilmUiHelper.dp(GalleryActivity.this, 6);
                clp.setMargins(m, m, m, m);
                int p = FilmUiHelper.dp(GalleryActivity.this, 4);
                check.setPadding(p, p, p, p);
                GradientDrawable bg = new GradientDrawable();
                bg.setShape(GradientDrawable.OVAL);
                bg.setColor(0xFFF0E8D8);
                bg.setStroke(FilmUiHelper.dp(GalleryActivity.this, 1), 0x801A1714);
                check.setBackground(bg);
                check.setImageResource(R.drawable.ic_check);
                check.setImageTintList(android.content.res.ColorStateList.valueOf(getColor(R.color.ink)));
                cell.addView(check, clp);

                cell.setTag(new View[]{img, check});
            } else {
                cell = (FrameLayout) convertView;
                View[] refs = (View[]) cell.getTag();
                img = (ImageView) refs[0];
                check = (ImageView) refs[1];
            }

            PhotoSaver.PhotoItem item = items.get(position);
            String key = item.uri.toString();
            img.setTag(key);
            img.setContentDescription(getString(R.string.gallery_frame_desc, position + 1));
            cell.setContentDescription(getString(R.string.gallery_frame_desc, position + 1)
                    + (selectMode ? " · " + getString(R.string.gallery_select_hint) : ""));

            boolean isSelected = selectMode && selectedUris.contains(item.uri);
            check.setVisibility(isSelected ? View.VISIBLE : View.GONE);
            img.setAlpha(selectMode && !isSelected ? 0.72f : 1f);

            Bitmap cached = thumbCache.get(key);
            if (cached != null && !cached.isRecycled()) {
                img.setImageBitmap(cached);
            } else {
                img.setImageDrawable(null);
                worker.execute(() -> {
                    Bitmap bmp = PhotoSaver.decodeScaledUri(GalleryActivity.this, item.uri, 360);
                    if (bmp != null) {
                        thumbCache.put(key, bmp);
                        main.post(() -> {
                            if (key.equals(img.getTag())) {
                                img.setImageBitmap(bmp);
                            }
                        });
                    }
                });
            }

            cell.setOnClickListener(v -> {
                if (selectMode) {
                    if (selectedUris.contains(item.uri)) {
                        selectedUris.remove(item.uri);
                    } else if (selectedUris.size() < 9) {
                        selectedUris.add(item.uri);
                    } else {
                        return;
                    }
                    updateMakeSheetButton();
                    notifyDataSetChanged();
                } else {
                    openLightbox(position);
                }
            });

            return cell;
        }
    }
}
