package com.bowentown.oldtimecamera;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.DatePickerDialog;
import android.app.Dialog;
import android.app.TimePickerDialog;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Full-screen darkroom editor supporting:
 * <ul>
 *     <li>Single gallery photo developing ({@link #showSingle}),</li>
 *     <li>Batch 2–20 gallery photo developing ({@link #showBatch}),</li>
 *     <li>Lossless master negative re-washing ({@link #showRedevelop}),</li>
 *     <li>Live Paper Style, Aspect Ratio crop, 90° clockwise rotation, Date Mode,
 *         White/Amber stamp color, Custom Date/Time override for rapid multi-timestamp
 *         stamping (dialog stays open after saving in single/re-wash mode),
 *         Kelvin WB, and press-and-hold original comparison.</li>
 * </ul>
 */
public final class DarkroomEditorDialog {

    public interface OnPrintSavedListener {
        void onSaved(Uri uri, Bitmap thumb);
    }

    public interface OnBatchSavedListener {
        void onBatchSaved(int savedCount, Uri lastUri, Bitmap lastThumb);
    }

    public static final int MAX_BATCH_PHOTOS = 20;
    private static final int PREVIEW_EDGE = 1080;
    private static final int EXPORT_EDGE = 2560;

    private DarkroomEditorDialog() {}

    public static void show(Activity activity,
                            FilmCameraView ignoredGlEngine,
                            CameraPrefs prefs,
                            Uri sourceUri,
                            int initialPresetIndex,
                            OnPrintSavedListener listener) {
        showSingle(activity, prefs, sourceUri, initialPresetIndex, listener);
    }

    public static void showSingle(Activity activity,
                                  CameraPrefs prefs,
                                  Uri sourceUri,
                                  int initialPresetIndex,
                                  OnPrintSavedListener listener) {
        if (sourceUri == null) return;
        showInternal(activity, prefs, Collections.singletonList(sourceUri), null,
                initialPresetIndex, listener, null);
    }

    public static void showBatch(Activity activity,
                                 CameraPrefs prefs,
                                 List<Uri> sourceUris,
                                 int initialPresetIndex,
                                 OnBatchSavedListener batchListener) {
        if (sourceUris == null || sourceUris.isEmpty()) return;
        List<Uri> capped = new ArrayList<>();
        for (Uri u : sourceUris) {
            if (u != null) capped.add(u);
            if (capped.size() >= MAX_BATCH_PHOTOS) break;
        }
        if (capped.isEmpty()) return;
        if (sourceUris.size() > MAX_BATCH_PHOTOS) {
            Toast.makeText(activity,
                    activity.getString(R.string.editor_batch_limit_toast, MAX_BATCH_PHOTOS),
                    Toast.LENGTH_SHORT).show();
        }
        showInternal(activity, prefs, capped, null, initialPresetIndex, null, batchListener);
    }

    public static void showRedevelop(Activity activity,
                                     CameraPrefs prefs,
                                     NegativeVault.Entry negativeEntry,
                                     int initialPresetIndex,
                                     OnPrintSavedListener listener) {
        if (negativeEntry == null || negativeEntry.negFile == null
                || !negativeEntry.negFile.isFile()) {
            return;
        }
        Uri negUri = Uri.fromFile(negativeEntry.negFile);
        showInternal(activity, prefs, Collections.singletonList(negUri), negativeEntry,
                initialPresetIndex, listener, null);
    }

    @SuppressLint("ClickableViewAccessibility")
    private static void showInternal(Activity activity,
                                     CameraPrefs prefs,
                                     List<Uri> sourceUris,
                                     NegativeVault.Entry redevelopEntry,
                                     int initialPresetIndex,
                                     OnPrintSavedListener singleListener,
                                     OnBatchSavedListener batchListener) {
        final boolean isRedevelop = redevelopEntry != null;
        final boolean isBatch = !isRedevelop && sourceUris.size() > 1;
        final int totalCount = sourceUris.size();
        final Uri primaryUri = sourceUris.get(0);

        Dialog dialog = new Dialog(activity, R.style.AppTheme);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(R.layout.dialog_darkroom_editor);

        Window window = dialog.getWindow();
        if (window != null) {
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }

        View root = dialog.findViewById(R.id.editorRoot);
        FilmUiHelper.applySystemBarPadding(root);

        TextView titleView = dialog.findViewById(R.id.editorTitle);
        ImageView previewImage = dialog.findViewById(R.id.editorPreview);
        TextView compareBadge = dialog.findViewById(R.id.editorCompareBadge);
        TextView busyLabel = dialog.findViewById(R.id.editorBusy);
        TextView paperPill = dialog.findViewById(R.id.editorPaperPill);
        TextView aspectPill = dialog.findViewById(R.id.editorAspectPill);
        TextView rotatePill = dialog.findViewById(R.id.editorRotatePill);
        TextView datePill = dialog.findViewById(R.id.editorDatePill);
        TextView stampColorPill = dialog.findViewById(R.id.editorStampColorPill);
        TextView timePill = dialog.findViewById(R.id.editorTimePill);
        SeekBar wbSeek = dialog.findViewById(R.id.editorWbSeek);
        TextView wbValue = dialog.findViewById(R.id.editorWbValue);
        EditText noteInput = dialog.findViewById(R.id.editorNoteInput);
        HorizontalScrollView scroll = dialog.findViewById(R.id.editorFilmScroll);
        LinearLayout chipContainer = dialog.findViewById(R.id.editorChipContainer);
        TextView saveBtn = dialog.findViewById(R.id.editorSave);

        FilmPreset[] presets = FilmPresets.all();
        List<LinearLayout> chips = new ArrayList<>();
        int[] selectedIndex = {Math.max(0, Math.min(initialPresetIndex, presets.length - 1))};
        CameraPrefs.PaperStyle[] activePaper = {prefs.getPaperStyle()};
        CameraPrefs.AspectRatio[] activeAspect = {
                isRedevelop ? redevelopEntry.record.aspect : prefs.getAspectRatio()
        };
        boolean[] userChangedAspect = {false};
        int[] rotationDeg = {0};
        CameraPrefs.DateMode[] activeDate = {prefs.getDateMode()};
        CameraPrefs.StampColor[] activeStampColor = {prefs.getStampColor()};
        Date[] customTimestamp = {null}; // null = live developing time
        float[] wbShift = {prefs.getSceneWbShift()};
        boolean[] holdingCompare = {false};
        int[] sessionSavedCount = {0};

        ExecutorService worker = Executors.newSingleThreadExecutor();
        Handler main = new Handler(Looper.getMainLooper());
        AtomicInteger renderSeq = new AtomicInteger(0);
        AtomicBoolean dismissed = new AtomicBoolean(false);
        GLFilmRenderer.OffscreenSession[] glSession = {null};
        Bitmap[] rawPreviewSource = {null};
        Bitmap[] compareSource = {null};
        Bitmap[] currentPreview = {null};
        PhotoSaver.ExifSpec[] primaryExifSpec = {null};
        String[] primaryShortExif = {""};
        boolean[] saving = {false};
        final float sessionSeed = (System.currentTimeMillis() % 997L) / 997f;

        Runnable syncHeaderTitle = () -> {
            if (isBatch) {
                titleView.setText(activity.getString(R.string.editor_batch_title, totalCount));
                saveBtn.setText(activity.getString(R.string.editor_batch_save, totalCount));
            } else if (sessionSavedCount[0] > 0) {
                String base = activity.getString(isRedevelop
                        ? R.string.editor_redevelop_title
                        : R.string.editor_title);
                titleView.setText(activity.getString(
                        R.string.editor_saved_count_title, base, sessionSavedCount[0]));
            } else {
                titleView.setText(isRedevelop ? R.string.editor_redevelop_title : R.string.editor_title);
            }
        };

        Runnable syncControlLabels = () -> {
            paperPill.setText(paperLabel(activity, activePaper[0]));
            aspectPill.setText(activeAspect[0].label);
            rotatePill.setText(rotationDeg[0] == 0
                    ? activity.getString(R.string.editor_rotate_idle)
                    : (rotationDeg[0] + "°"));
            datePill.setText(dateLabel(activity, activeDate[0]));
            stampColorPill.setText(activeStampColor[0] == CameraPrefs.StampColor.WHITE
                    ? R.string.stamp_color_white
                    : R.string.stamp_color_amber);
            stampColorPill.setTextColor(activity.getColor(
                    activeStampColor[0] == CameraPrefs.StampColor.WHITE
                            ? R.color.paper
                            : R.color.amber_led));
            stampColorPill.setVisibility(activeDate[0] == CameraPrefs.DateMode.OFF
                    ? View.GONE : View.VISIBLE);

            if (activeDate[0] == CameraPrefs.DateMode.OFF) {
                timePill.setVisibility(View.GONE);
            } else {
                timePill.setVisibility(View.VISIBLE);
                if (customTimestamp[0] != null) {
                    String fmt = new SimpleDateFormat("MM/dd HH:mm", Locale.US).format(customTimestamp[0]);
                    timePill.setText(activity.getString(R.string.editor_time_custom, fmt));
                    timePill.setTextColor(activity.getColor(R.color.amber_led));
                } else {
                    String hm = new SimpleDateFormat("HH:mm", Locale.US).format(new Date());
                    timePill.setText(activity.getString(R.string.editor_time_now, hm));
                    timePill.setTextColor(activity.getColor(R.color.paper_soft));
                }
            }

            wbValue.setText(FilmLutMath.wbKelvinLabel(wbShift[0]));
            wbValue.setTextColor(activity.getColor(
                    Math.abs(wbShift[0]) > 0.04f ? R.color.amber_led : R.color.paper_soft));
        };
        wbSeek.setProgress(Math.max(0, Math.min(20, Math.round((wbShift[0] + 1f) * 10f))));
        syncHeaderTitle.run();
        syncControlLabels.run();

        Runnable renderPreview = () -> {
            Bitmap rawSrc = rawPreviewSource[0];
            if (rawSrc == null || rawSrc.isRecycled() || dismissed.get()) return;
            int seq = renderSeq.incrementAndGet();
            FilmPreset preset = presets[selectedIndex[0]];
            boolean boostGrain = prefs.isGrainBoost();
            boolean leakEnabled = prefs.isLightLeakEnabled();
            boolean starburst = prefs.isStarburstEnabled();
            boolean fisheye = prefs.isFisheyeEnabled();
            CameraPrefs.PaperStyle paper = activePaper[0];
            CameraPrefs.AspectRatio aspect = activeAspect[0];
            boolean applyCrop = !isRedevelop || userChangedAspect[0];
            int rot = rotationDeg[0];
            CameraPrefs.DateMode dateMode = activeDate[0];
            CameraPrefs.StampColor stampColor = activeStampColor[0];
            Date stampTime = customTimestamp[0];
            float wb = wbShift[0];
            String note = noteInput.getText().toString();
            PhotoSaver.ExifSpec spec = primaryExifSpec[0];
            String shortExif = primaryShortExif[0];

            try {
                worker.execute(() -> {
                    if (dismissed.get() || seq != renderSeq.get()) return;
                    Bitmap working = null;
                    try {
                        if (glSession[0] == null) {
                            glSession[0] = new GLFilmRenderer.OffscreenSession();
                        }
                        working = prepareWorkingBitmap(rawSrc, rot, aspect, applyCrop);
                        FilmPreset effective = prefs.getFilmRecipe().apply(preset);
                        boolean blackMist = prefs.isBlackMistEnabled();
                        Bitmap filtered = glSession[0].render(working, effective, boostGrain,
                                leakEnabled, blackMist, starburst, fisheye, wb, false, sessionSeed);
                        Bitmap print = PhotoSaver.applyPaper(activity, filtered, effective, paper,
                                dateMode, stampColor, aspect,
                                prefs.getExposures() + sessionSavedCount[0] + 1,
                                note, shortExif, spec, stampTime);
                        if (print != filtered) filtered.recycle();
                        final Bitmap preparedForCompare = working;
                        working = null;
                        main.post(() -> {
                            if (seq != renderSeq.get() || !dialog.isShowing() || dismissed.get()) {
                                print.recycle();
                                if (preparedForCompare != rawSrc && !preparedForCompare.isRecycled()) {
                                    preparedForCompare.recycle();
                                }
                                return;
                            }
                            Bitmap prevCompare = compareSource[0];
                            compareSource[0] = preparedForCompare;
                            Bitmap prev = currentPreview[0];
                            currentPreview[0] = print;
                            if (!holdingCompare[0]) {
                                previewImage.setImageBitmap(print);
                            } else {
                                previewImage.setImageBitmap(preparedForCompare);
                            }
                            if (prev != null && !prev.isRecycled()) prev.recycle();
                            if (prevCompare != null && prevCompare != rawSrc
                                    && prevCompare != preparedForCompare && !prevCompare.isRecycled()) {
                                prevCompare.recycle();
                            }
                            busyLabel.setVisibility(View.GONE);
                        });
                    } catch (Exception e) {
                        if (working != null && working != rawSrc && !working.isRecycled()) {
                            working.recycle();
                        }
                        main.post(() -> busyLabel.setVisibility(View.GONE));
                    }
                });
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
            }
        };

        // Press-and-hold on the preview image shows the unfiltered raw rotated+cropped source.
        previewImage.setOnTouchListener((v, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                Bitmap cmp = compareSource[0] != null ? compareSource[0] : rawPreviewSource[0];
                if (cmp != null && !cmp.isRecycled() && !saving[0]) {
                    holdingCompare[0] = true;
                    previewImage.setImageBitmap(cmp);
                    compareBadge.setVisibility(View.VISIBLE);
                    return true;
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (holdingCompare[0]) {
                    holdingCompare[0] = false;
                    compareBadge.setVisibility(View.GONE);
                    if (currentPreview[0] != null && !currentPreview[0].isRecycled()) {
                        previewImage.setImageBitmap(currentPreview[0]);
                    }
                    return true;
                }
            }
            return false;
        });

        paperPill.setOnClickListener(v -> {
            activePaper[0] = activePaper[0].next();
            prefs.setPaperStyle(activePaper[0]);
            syncControlLabels.run();
            renderPreview.run();
        });

        aspectPill.setOnClickListener(v -> {
            activeAspect[0] = activeAspect[0].next();
            userChangedAspect[0] = true;
            syncControlLabels.run();
            renderPreview.run();
        });

        rotatePill.setOnClickListener(v -> {
            rotationDeg[0] = (rotationDeg[0] + 90) % 360;
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            syncControlLabels.run();
            renderPreview.run();
        });

        datePill.setOnClickListener(v -> {
            activeDate[0] = activeDate[0].next();
            prefs.setDateMode(activeDate[0]);
            syncControlLabels.run();
            renderPreview.run();
        });

        stampColorPill.setOnClickListener(v -> {
            activeStampColor[0] = activeStampColor[0].next();
            prefs.setStampColor(activeStampColor[0]);
            syncControlLabels.run();
            renderPreview.run();
        });

        timePill.setOnClickListener(v -> {
            Calendar init = Calendar.getInstance();
            if (customTimestamp[0] != null) {
                init.setTime(customTimestamp[0]);
            }
            DatePickerDialog dp = new DatePickerDialog(
                    activity,
                    (view, year, month, dayOfMonth) -> {
                        Calendar picked = Calendar.getInstance();
                        if (customTimestamp[0] != null) picked.setTime(customTimestamp[0]);
                        picked.set(Calendar.YEAR, year);
                        picked.set(Calendar.MONTH, month);
                        picked.set(Calendar.DAY_OF_MONTH, dayOfMonth);
                        TimePickerDialog tp = new TimePickerDialog(
                                activity,
                                (tView, hourOfDay, minute) -> {
                                    picked.set(Calendar.HOUR_OF_DAY, hourOfDay);
                                    picked.set(Calendar.MINUTE, minute);
                                    picked.set(Calendar.SECOND, 0);
                                    customTimestamp[0] = picked.getTime();
                                    syncControlLabels.run();
                                    renderPreview.run();
                                },
                                init.get(Calendar.HOUR_OF_DAY),
                                init.get(Calendar.MINUTE),
                                true);
                        tp.show();
                    },
                    init.get(Calendar.YEAR),
                    init.get(Calendar.MONTH),
                    init.get(Calendar.DAY_OF_MONTH));
            dp.setButton(DatePickerDialog.BUTTON_NEUTRAL,
                    activity.getString(R.string.editor_time_reset),
                    (d, which) -> {
                        customTimestamp[0] = null;
                        syncControlLabels.run();
                        renderPreview.run();
                    });
            dp.show();
        });
        timePill.setOnLongClickListener(v -> {
            if (customTimestamp[0] != null) {
                customTimestamp[0] = null;
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                syncControlLabels.run();
                renderPreview.run();
                Toast.makeText(activity, R.string.editor_time_reset_toast, Toast.LENGTH_SHORT).show();
                return true;
            }
            return false;
        });

        wbSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser) return;
                wbShift[0] = (progress - 10) / 10f;
                syncControlLabels.run();
                renderPreview.run();
            }

            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });

        wbValue.setOnClickListener(v -> {
            wbShift[0] = 0f;
            wbSeek.setProgress(10);
            syncControlLabels.run();
            renderPreview.run();
        });

        FilmUiHelper.buildFilmStrip(activity, scroll, chipContainer, presets, chips, idx -> {
            selectedIndex[0] = idx;
            FilmUiHelper.updateChipSelection(activity, chips, idx);
            busyLabel.setText(R.string.editor_developing);
            busyLabel.setVisibility(View.VISIBLE);
            renderPreview.run();
        });
        FilmUiHelper.updateChipSelection(activity, chips, selectedIndex[0]);
        FilmUiHelper.centerChip(scroll, chips.get(selectedIndex[0]));

        noteInput.setOnEditorActionListener((v, actionId, event) -> {
            renderPreview.run();
            return false;
        });
        Runnable debouncedNoteRefresh = renderPreview::run;
        noteInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                main.removeCallbacks(debouncedNoteRefresh);
                main.postDelayed(debouncedNoteRefresh, 320);
            }
        });

        dialog.findViewById(R.id.editorClose).setOnClickListener(v -> dialog.dismiss());

        saveBtn.setOnClickListener(v -> {
            if (saving[0]) return;
            saving[0] = true;
            busyLabel.setText(isBatch
                    ? activity.getString(R.string.editor_batch_progress, 1, totalCount)
                    : activity.getString(R.string.editor_developing));
            busyLabel.setVisibility(View.VISIBLE);
            saveBtn.setEnabled(false);

            final FilmPreset preset = presets[selectedIndex[0]];
            final boolean boostGrain = prefs.isGrainBoost();
            final boolean leakEnabled = prefs.isLightLeakEnabled();
            final boolean starburst = prefs.isStarburstEnabled();
            final boolean fisheye = prefs.isFisheyeEnabled();
            final CameraPrefs.PaperStyle paper = activePaper[0];
            final CameraPrefs.AspectRatio aspect = activeAspect[0];
            final boolean applyCrop = !isRedevelop || userChangedAspect[0];
            final int rot = rotationDeg[0];
            final CameraPrefs.DateMode dateMode = activeDate[0];
            final CameraPrefs.StampColor stampColor = activeStampColor[0];
            final Date stampTime = customTimestamp[0] != null
                    ? new Date(customTimestamp[0].getTime())
                    : new Date();
            final float wb = wbShift[0];
            final String note = noteInput.getText().toString();
            final int baseFrame = prefs.getExposures() + sessionSavedCount[0];
            final float saveSeed = (sessionSeed + sessionSavedCount[0] * 0.23f) % 1.0f;

            worker.execute(() -> {
                try {
                    if (glSession[0] == null) {
                        glSession[0] = new GLFilmRenderer.OffscreenSession();
                    }
                    int exportEdge = Math.min(EXPORT_EDGE, glSession[0].getMaxRenderEdge());
                    FilmRecipe recipe = prefs.getFilmRecipe();
                    FilmPreset effective = recipe.apply(preset);
                    boolean blackMist = prefs.isBlackMistEnabled();

                    byte[] redevelopExifBytes = isRedevelop ? redevelopEntry.readJpegBytes() : null;
                    int savedCount = 0;
                    Uri lastSavedUri = null;
                    Bitmap lastThumb = null;
                    int thumbSize = FilmUiHelper.dp(activity, 96);

                    for (int i = 0; i < totalCount; i++) {
                        if (dismissed.get()) break;
                        final int stepIdx = i + 1;
                        if (isBatch) {
                            main.post(() -> {
                                if (dialog.isShowing()) {
                                    busyLabel.setText(activity.getString(
                                            R.string.editor_batch_progress, stepIdx, totalCount));
                                }
                            });
                        }

                        Uri itemUri = sourceUris.get(i);
                        Bitmap fullSrc = PhotoSaver.decodeScaledUri(activity, itemUri, exportEdge);
                        if (fullSrc == null) {
                            if (!isBatch) {
                                throw new IllegalStateException(
                                        activity.getString(R.string.editor_load_failed));
                            }
                            continue;
                        }
                        Bitmap working = prepareWorkingBitmap(fullSrc, rot, aspect, applyCrop);
                        if (working != fullSrc && !fullSrc.isRecycled()) {
                            fullSrc.recycle();
                        }

                        PhotoSaver.ExifSpec itemSpec = redevelopExifBytes != null
                                ? PhotoSaver.extractExifSpec(redevelopExifBytes)
                                : PhotoSaver.extractExifSpec(activity, itemUri);
                        String itemShortExif = redevelopExifBytes != null
                                ? PhotoSaver.extractShortExifTelemetry(redevelopExifBytes)
                                : PhotoSaver.readDisplayExifSummary(activity, itemUri);

                        float itemSeed = (saveSeed + i * 0.29f) % 1.0f;
                        int frameNum = ((baseFrame + i) % CameraPrefs.FRAMES_PER_ROLL) + 1;

                        Bitmap filtered;
                        Bitmap negMaster = (!isRedevelop && !isBatch && sessionSavedCount[0] == 0)
                                ? working : null;
                        try {
                            filtered = glSession[0].render(working, effective, boostGrain,
                                    leakEnabled, blackMist, starburst, fisheye,
                                    wb, false, itemSeed);
                            if (negMaster == null) {
                                if (filtered != working) working.recycle();
                            } else if (filtered == negMaster) {
                                negMaster = filtered.copy(Bitmap.Config.ARGB_8888, false);
                            }

                            Bitmap print = PhotoSaver.applyPaper(activity, filtered, effective, paper,
                                    dateMode, stampColor, aspect, frameNum, note,
                                    itemShortExif, itemSpec, stampTime);
                            if (print != filtered) filtered.recycle();

                            String comment = PhotoSaver.buildRecipeComment(preset, boostGrain,
                                    leakEnabled, prefs.getRollNumber(), frameNum, rot, recipe,
                                    blackMist, CameraPrefs.ShootMode.SINGLE);
                            Uri savedUri = PhotoSaver.save(activity, print, redevelopExifBytes,
                                    isRedevelop ? null : itemUri, comment);

                            if (isRedevelop) {
                                String disp = PhotoSaver.resolveDisplayName(activity, savedUri);
                                NegativeVault.linkDerivedPrint(activity, redevelopEntry, savedUri, disp);
                            } else if (negMaster != null && !negMaster.isRecycled()) {
                                String disp = PhotoSaver.resolveDisplayName(activity, savedUri);
                                NegativeVault.saveNegative(activity, savedUri, disp,
                                        negMaster, null, itemUri, aspect);
                            }

                            if (lastThumb != null && !lastThumb.isRecycled()) {
                                lastThumb.recycle();
                            }
                            lastThumb = Bitmap.createScaledBitmap(print, thumbSize, thumbSize, true);
                            print.recycle();
                            lastSavedUri = savedUri;
                            savedCount++;
                        } finally {
                            if (negMaster != null && !negMaster.isRecycled()) {
                                negMaster.recycle();
                            }
                        }
                    }

                    if (savedCount == 0 || lastSavedUri == null) {
                        throw new IllegalStateException(activity.getString(R.string.save_failed));
                    }

                    final int finalCount = savedCount;
                    final Uri finalUri = lastSavedUri;
                    final Bitmap finalThumb = lastThumb;
                    final String stampSummary = PhotoSaver.dateString(dateMode, stampTime);
                    main.post(() -> {
                        if (isBatch) {
                            if (batchListener != null) {
                                batchListener.onBatchSaved(finalCount, finalUri, finalThumb);
                            }
                            Toast.makeText(activity,
                                    activity.getString(R.string.editor_batch_done, finalCount),
                                    Toast.LENGTH_SHORT).show();
                            dialog.dismiss();
                        } else {
                            // Stay open so the user can change timestamp/stock/paper and keep stamping!
                            sessionSavedCount[0]++;
                            saving[0] = false;
                            saveBtn.setEnabled(true);
                            busyLabel.setVisibility(View.GONE);
                            syncHeaderTitle.run();
                            if (singleListener != null) {
                                singleListener.onSaved(finalUri, finalThumb);
                            }
                            String msg = stampSummary.isEmpty()
                                    ? activity.getString(R.string.saved_to_gallery)
                                    : activity.getString(R.string.editor_saved_with_time, stampSummary);
                            Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show();
                        }
                    });
                } catch (Exception e) {
                    main.post(() -> {
                        saving[0] = false;
                        saveBtn.setEnabled(true);
                        busyLabel.setVisibility(View.GONE);
                        Toast.makeText(activity, R.string.save_failed, Toast.LENGTH_SHORT).show();
                    });
                }
            });
        });

        dialog.setOnDismissListener(d -> {
            dismissed.set(true);
            main.removeCallbacks(debouncedNoteRefresh);
            main.removeCallbacksAndMessages(null);
            renderSeq.incrementAndGet();
            try {
                worker.execute(() -> {
                    if (glSession[0] != null) {
                        glSession[0].close();
                        glSession[0] = null;
                    }
                });
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
            }
            worker.shutdown();
            if (currentPreview[0] != null && !currentPreview[0].isRecycled()) {
                previewImage.setImageDrawable(null);
                currentPreview[0].recycle();
                currentPreview[0] = null;
            }
            compareSource[0] = null;
            rawPreviewSource[0] = null;
        });

        Runnable[] clockTickHolder = {null};
        clockTickHolder[0] = () -> {
            if (dismissed.get() || !dialog.isShowing()) return;
            if (!saving[0] && customTimestamp[0] == null
                    && activeDate[0] != CameraPrefs.DateMode.OFF
                    && rawPreviewSource[0] != null && !rawPreviewSource[0].isRecycled()) {
                syncControlLabels.run();
                renderPreview.run();
            }
            long delayMs = 60_000L - (System.currentTimeMillis() % 60_000L) + 150L;
            main.postDelayed(clockTickHolder[0], delayMs);
        };

        dialog.show();
        long firstTickDelay = 60_000L - (System.currentTimeMillis() % 60_000L) + 150L;
        main.postDelayed(clockTickHolder[0], firstTickDelay);
        busyLabel.setVisibility(View.VISIBLE);
        worker.execute(() -> {
            Bitmap raw = PhotoSaver.decodeScaledUri(activity, primaryUri, PREVIEW_EDGE);
            if (raw == null) {
                main.post(() -> {
                    Toast.makeText(activity, R.string.editor_load_failed, Toast.LENGTH_SHORT).show();
                    dialog.dismiss();
                });
                return;
            }
            byte[] negBytes = isRedevelop ? redevelopEntry.readJpegBytes() : null;
            PhotoSaver.ExifSpec spec = negBytes != null
                    ? PhotoSaver.extractExifSpec(negBytes)
                    : PhotoSaver.extractExifSpec(activity, primaryUri);
            String shortExif = negBytes != null
                    ? PhotoSaver.extractShortExifTelemetry(negBytes)
                    : PhotoSaver.readDisplayExifSummary(activity, primaryUri);

            main.post(() -> {
                if (!dialog.isShowing() || dismissed.get()) {
                    raw.recycle();
                    return;
                }
                primaryExifSpec[0] = spec;
                primaryShortExif[0] = shortExif != null ? shortExif : "";
                rawPreviewSource[0] = raw;
                renderPreview.run();
            });
        });
    }

    private static Bitmap prepareWorkingBitmap(Bitmap raw, int cwDegrees,
                                               CameraPrefs.AspectRatio aspect,
                                               boolean applyCrop) {
        Bitmap rotated = PhotoSaver.rotateBitmapNoRecycle(raw, cwDegrees);
        if (!applyCrop) {
            return rotated;
        }
        boolean landscape = rotated.getWidth() > rotated.getHeight();
        float targetRatio = PhotoSaver.effectiveCropRatio(aspect, landscape);
        int[] b = PhotoSaver.computeCropBounds(rotated.getWidth(), rotated.getHeight(), targetRatio);
        if (b[0] == 0 && b[1] == 0 && b[2] == rotated.getWidth() && b[3] == rotated.getHeight()) {
            return rotated;
        }
        Bitmap cropped = Bitmap.createBitmap(rotated, b[0], b[1], b[2], b[3]);
        if (rotated != raw && rotated != cropped && !rotated.isRecycled()) {
            rotated.recycle();
        }
        return cropped;
    }

    private static String paperLabel(Activity a, CameraPrefs.PaperStyle style) {
        int res;
        switch (style) {
            case BLACK:
                res = R.string.paper_black;
                break;
            case EXIF_FRAME:
                res = R.string.paper_exif;
                break;
            case SPROCKET_35MM:
                res = R.string.paper_sprocket;
                break;
            case NONE:
                res = R.string.paper_none;
                break;
            case IVORY:
            default:
                res = R.string.paper_ivory;
                break;
        }
        return a.getString(R.string.sheet_paper) + "·" + a.getString(res);
    }

    private static String dateLabel(Activity a, CameraPrefs.DateMode mode) {
        int res;
        switch (mode) {
            case RETRO_98:
                res = R.string.date_retro;
                break;
            case OFF:
                res = R.string.date_off;
                break;
            case TODAY:
            default:
                res = R.string.date_today;
                break;
        }
        return a.getString(R.string.sheet_date) + "·" + a.getString(res);
    }
}
