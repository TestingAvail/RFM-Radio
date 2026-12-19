package com.vlad805.fmradio.view;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.util.AttributeSet;
import android.view.GestureDetector;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewParent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.google.android.material.color.MaterialColors;
import com.vlad805.fmradio.R;
import com.vlad805.fmradio.controller.RadioState;

import java.util.Arrays;
import java.util.Locale;

/**
 * Interactive FM band spectrum view with TEF6686-style vertical color gradient,
 * RMSSI/SINR mode switching, pinch-to-zoom (1x..10x), horizontal pan,
 * crosshair with horizontal Y-axis value badge, and tap-to-tune.
 */
public final class SpectrumGraphView extends View {
    public static final int SPECTRUM_STEP_KHZ = 50;
    public static final float MIN_ZOOM = 1f;
    public static final float MAX_ZOOM = 10f;

    public enum Metric {
        RMSSI,
        SINR
    }

    public interface OnFrequencyInteractionListener {
        void onPreview(int frequencyKhz, int rmssi, int sinr);

        void onPreviewCleared();

        void onSelectFrequency(int frequencyKhz);

        void onZoomChanged(float zoom);
    }

    private static final int DEFAULT_LOWER_KHZ = 87_500;
    private static final int DEFAULT_UPPER_KHZ = 108_000;
    private static final int DEFAULT_RMSSI_MIN = -110;
    private static final int DEFAULT_RMSSI_MAX = -45;
    private static final int DEFAULT_SINR_MIN = -5;
    private static final int DEFAULT_SINR_MAX = 30;

    // Vertical spectrum gradient (top = strong peak, bottom = noise floor).
    // Shifted slightly so low noise valleys stay cool blue/teal while real peaks hit yellow/orange/red.
    private static final int[] FILL_GRADIENT_COLORS = {
            0xEBFF3B30, // vivid red (strong peak)
            0xEBFF9500, // orange
            0xEBFFD60A, // yellow
            0xE034C759, // green
            0xD600B4D8, // cyan-teal
            0xCC1E6FFF  // deep blue (noise floor)
    };
    private static final int[] STROKE_GRADIENT_COLORS = {
            0xFFFF5247,
            0xFFFFA929,
            0xFFFFE14D,
            0xFF4CD964,
            0xFF38CCF0,
            0xFF4DA3FF
    };
    private static final float[] GRADIENT_POSITIONS = {0f, 0.22f, 0.44f, 0.66f, 0.84f, 1f};

    private final Paint mGridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mAxisPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mLabelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mPlaceholderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mCurrentBandPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mCurrentLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mSweepCursorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mTouchLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mTouchHorizPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mTouchDotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mTouchHaloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBadgeBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBadgeTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Path mFillPath = new Path();
    private final Path mStrokePath = new Path();
    private final RectF mBadgeRect = new RectF();

    private final ScaleGestureDetector mScaleDetector;
    private final GestureDetector mGestureDetector;
    private final float mTouchSlop;

    private int mLowerKhz = DEFAULT_LOWER_KHZ;
    private int mUpperKhz = DEFAULT_UPPER_KHZ;
    private int mSnapStepKhz = 100;
    private Metric mMetric = Metric.RMSSI;
    private int[] mRmssi = new int[0];
    private int[] mSinr = new int[0];
    private int mValidCount = 0;
    private int mCurrentFrequencyKhz = 0;
    private int mLastScannedFrequencyKhz = 0;
    private int mPreviewFrequencyKhz = 0;
    private boolean mScanning = false;

    // Visible frequency viewport for zoom & pan (in kHz, floating-point for smooth panning).
    private float mZoom = MIN_ZOOM;
    private float mViewStartKhz = DEFAULT_LOWER_KHZ;
    private float mViewEndKhz = DEFAULT_UPPER_KHZ;

    // Touch gesture state.
    private boolean mIsScaling = false;
    private boolean mIsLongPressScrub = false;
    private boolean mIsScrubbingAt1x = false;
    private boolean mIsPanning = false;
    private boolean mTouchMoved = false;
    private float mDownX = 0f;
    private float mDownY = 0f;
    private float mLastPanX = 0f;
    private float mLastScaleFocusX = 0f;

    private float mChartLeft = 0f;
    private float mChartRight = 1f;
    private float mChartTop = 0f;
    private float mChartBottom = 1f;
    private float mGradientTop = Float.NaN;
    private float mGradientBottom = Float.NaN;

    private final String mEmptyText;

    @Nullable
    private OnFrequencyInteractionListener mListener;

    public SpectrumGraphView(@NonNull final Context context) {
        this(context, null);
    }

    public SpectrumGraphView(@NonNull final Context context, @Nullable final AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public SpectrumGraphView(
            @NonNull final Context context,
            @Nullable final AttributeSet attrs,
            final int defStyleAttr
    ) {
        super(context, attrs, defStyleAttr);
        final float density = getResources().getDisplayMetrics().density;
        final float scaledDensity = getResources().getDisplayMetrics().scaledDensity;

        mEmptyText = context.getString(R.string.signal_inspector_spectrum_empty);
        mTouchSlop = ViewConfiguration.get(context).getScaledTouchSlop();

        mGridPaint.setStyle(Paint.Style.STROKE);
        mGridPaint.setStrokeWidth(1f * density);
        mGridPaint.setPathEffect(new DashPathEffect(new float[]{2.5f * density, 3.5f * density}, 0f));

        mAxisPaint.setStyle(Paint.Style.STROKE);
        mAxisPaint.setStrokeWidth(1f * density);

        mLabelPaint.setTextSize(9.5f * scaledDensity);
        mLabelPaint.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL));

        mPlaceholderPaint.setTextSize(12f * scaledDensity);
        mPlaceholderPaint.setTextAlign(Paint.Align.CENTER);

        mFillPaint.setStyle(Paint.Style.FILL);

        mStrokePaint.setStyle(Paint.Style.STROKE);
        mStrokePaint.setStrokeWidth(1.3f * density);
        mStrokePaint.setStrokeJoin(Paint.Join.ROUND);
        mStrokePaint.setStrokeCap(Paint.Cap.ROUND);

        mCurrentBandPaint.setStyle(Paint.Style.FILL);
        mCurrentLinePaint.setStyle(Paint.Style.STROKE);
        mCurrentLinePaint.setStrokeWidth(1.1f * density);

        mSweepCursorPaint.setStyle(Paint.Style.STROKE);
        mSweepCursorPaint.setStrokeWidth(1.6f * density);

        mTouchLinePaint.setStyle(Paint.Style.STROKE);
        mTouchLinePaint.setStrokeWidth(1.3f * density);

        mTouchHorizPaint.setStyle(Paint.Style.STROKE);
        mTouchHorizPaint.setStrokeWidth(1.1f * density);
        mTouchHorizPaint.setPathEffect(new DashPathEffect(new float[]{4f * density, 3f * density}, 0f));

        mTouchDotPaint.setStyle(Paint.Style.FILL);
        mTouchHaloPaint.setStyle(Paint.Style.FILL);

        mBadgeBgPaint.setStyle(Paint.Style.FILL);
        mBadgeTextPaint.setTextSize(9.5f * scaledDensity);
        mBadgeTextPaint.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        mBadgeTextPaint.setTextAlign(Paint.Align.CENTER);

        mScaleDetector = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScaleBegin(@NonNull final ScaleGestureDetector detector) {
                mIsScaling = true;
                mIsPanning = false;
                mIsLongPressScrub = false;
                mIsScrubbingAt1x = false;
                clearPreview();
                mLastScaleFocusX = detector.getFocusX();
                return true;
            }

            @Override
            public boolean onScale(@NonNull final ScaleGestureDetector detector) {
                final float focusX = detector.getFocusX();
                final float scaleFactor = detector.getScaleFactor();
                final float panDeltaPx = focusX - mLastScaleFocusX;
                mLastScaleFocusX = focusX;

                applyZoomAndPan(mZoom * scaleFactor, focusX, panDeltaPx);
                return true;
            }

            @Override
            public void onScaleEnd(@NonNull final ScaleGestureDetector detector) {
                mIsScaling = false;
            }
        });

        mGestureDetector = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public void onLongPress(@NonNull final MotionEvent e) {
                if (mIsScaling || mIsPanning || mTouchMoved) {
                    return;
                }

                mIsLongPressScrub = true;
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                updatePreviewFromTouch(e.getX());
            }
        });

        allocateBins(DEFAULT_LOWER_KHZ, DEFAULT_UPPER_KHZ);
    }

    public void setOnFrequencyInteractionListener(@Nullable final OnFrequencyInteractionListener listener) {
        mListener = listener;
    }

    public void setMetric(@NonNull final Metric metric) {
        if (mMetric == metric) {
            return;
        }

        mMetric = metric;
        invalidate();
    }

    @NonNull
    public Metric getMetric() {
        return mMetric;
    }

    public float getZoom() {
        return mZoom;
    }

    public void resetZoom() {
        if (mZoom <= MIN_ZOOM + 0.001f && mViewStartKhz == mLowerKhz && mViewEndKhz == mUpperKhz) {
            return;
        }

        mZoom = MIN_ZOOM;
        mViewStartKhz = mLowerKhz;
        mViewEndKhz = mUpperKhz;
        invalidate();

        if (mListener != null) {
            mListener.onZoomChanged(mZoom);
        }
    }

    public void setBandBounds(final int lowerKhz, final int upperKhz, final int snapStepKhz) {
        final int validSnap = snapStepKhz > 0 ? snapStepKhz : SPECTRUM_STEP_KHZ;
        mSnapStepKhz = validSnap;

        if (lowerKhz != mLowerKhz || upperKhz != mUpperKhz) {
            allocateBins(lowerKhz, upperKhz);
        }

        invalidate();
    }

    public void setCurrentFrequency(final int frequencyKhz) {
        if (mCurrentFrequencyKhz == frequencyKhz) {
            return;
        }

        mCurrentFrequencyKhz = frequencyKhz;
        invalidate();
    }

    public void setSpectrumData(
            final int lowerKhz,
            final int upperKhz,
            @NonNull final int[] rmssi,
            @NonNull final int[] sinr,
            final int validCount,
            final int lastScannedFrequencyKhz,
            final boolean scanning
    ) {
        final boolean boundsChanged = lowerKhz != mLowerKhz || upperKhz != mUpperKhz;
        mLowerKhz = lowerKhz;
        mUpperKhz = upperKhz;
        mRmssi = rmssi;
        mSinr = sinr;
        mValidCount = validCount;
        mLastScannedFrequencyKhz = lastScannedFrequencyKhz;
        mScanning = scanning;

        if (boundsChanged) {
            mZoom = MIN_ZOOM;
            mViewStartKhz = mLowerKhz;
            mViewEndKhz = mUpperKhz;
        }

        invalidate();
    }

    private void allocateBins(final int lowerKhz, final int upperKhz) {
        mLowerKhz = lowerKhz;
        mUpperKhz = Math.max(lowerKhz + SPECTRUM_STEP_KHZ, upperKhz);
        final int count = ((mUpperKhz - mLowerKhz) / SPECTRUM_STEP_KHZ) + 1;
        mRmssi = new int[count];
        mSinr = new int[count];
        Arrays.fill(mRmssi, RadioState.RMSSI_UNKNOWN);
        Arrays.fill(mSinr, RadioState.SINR_UNKNOWN);
        mValidCount = 0;
        mLastScannedFrequencyKhz = 0;
        mPreviewFrequencyKhz = 0;
        mZoom = MIN_ZOOM;
        mViewStartKhz = mLowerKhz;
        mViewEndKhz = mUpperKhz;
    }

    static int snapFrequencyKhz(final int rawKhz, final int lowerKhz, final int upperKhz, final int stepKhz) {
        final int safeStep = Math.max(SPECTRUM_STEP_KHZ, stepKhz);
        final int clamped = Math.max(lowerKhz, Math.min(upperKhz, rawKhz));
        final int offset = clamped - lowerKhz;
        final int snapped = lowerKhz + Math.round(offset / (float) safeStep) * safeStep;
        return Math.max(lowerKhz, Math.min(upperKhz, snapped));
    }

    static float[] computeZoomedViewport(
            final float currentStart,
            final float currentEnd,
            final float bandLower,
            final float bandUpper,
            final float targetZoom,
            final float focusFraction
    ) {
        final float clampedZoom = Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, targetZoom));
        final float bandSpan = Math.max(SPECTRUM_STEP_KHZ, bandUpper - bandLower);
        final float newSpan = bandSpan / clampedZoom;
        final float clampedFocus = Math.max(0f, Math.min(1f, focusFraction));
        final float focusFreq = currentStart + clampedFocus * (currentEnd - currentStart);

        float newStart = focusFreq - clampedFocus * newSpan;
        float newEnd = newStart + newSpan;

        if (newStart < bandLower) {
            newStart = bandLower;
            newEnd = bandLower + newSpan;
        }

        if (newEnd > bandUpper) {
            newEnd = bandUpper;
            newStart = Math.max(bandLower, bandUpper - newSpan);
        }

        return new float[]{clampedZoom, newStart, newEnd};
    }

    private void applyZoomAndPan(final float targetZoom, final float focusX, final float panDeltaPx) {
        final float chartWidth = Math.max(1f, mChartRight - mChartLeft);
        final float focusFraction = Math.max(0f, Math.min(1f, (focusX - mChartLeft) / chartWidth));
        final float[] vp = computeZoomedViewport(
                mViewStartKhz, mViewEndKhz, mLowerKhz, mUpperKhz, targetZoom, focusFraction
        );

        final float prevZoom = mZoom;
        mZoom = vp[0];
        mViewStartKhz = vp[1];
        mViewEndKhz = vp[2];

        if (Math.abs(panDeltaPx) > 0.1f && mZoom > MIN_ZOOM + 0.001f) {
            panByPixels(panDeltaPx);
        }

        invalidate();

        if (mListener != null && Math.abs(mZoom - prevZoom) > 0.005f) {
            mListener.onZoomChanged(mZoom);
        }
    }

    private void panByPixels(final float deltaPx) {
        final float chartWidth = Math.max(1f, mChartRight - mChartLeft);
        final float visibleSpan = mViewEndKhz - mViewStartKhz;
        final float deltaKhz = -(deltaPx / chartWidth) * visibleSpan;

        float newStart = mViewStartKhz + deltaKhz;
        float newEnd = newStart + visibleSpan;

        if (newStart < mLowerKhz) {
            newStart = mLowerKhz;
            newEnd = mLowerKhz + visibleSpan;
        }

        if (newEnd > mUpperKhz) {
            newEnd = mUpperKhz;
            newStart = Math.max(mLowerKhz, mUpperKhz - visibleSpan);
        }

        mViewStartKhz = newStart;
        mViewEndKhz = newEnd;
    }

    private int indexForFrequency(final int freqKhz) {
        if (mRmssi.length == 0 || freqKhz < mLowerKhz || freqKhz > mUpperKhz) {
            return -1;
        }

        final int idx = Math.round((freqKhz - mLowerKhz) / (float) SPECTRUM_STEP_KHZ);
        return (idx >= 0 && idx < mRmssi.length) ? idx : -1;
    }

    private float frequencyToX(final float freqKhz) {
        final float span = Math.max(SPECTRUM_STEP_KHZ, mViewEndKhz - mViewStartKhz);
        final float ratio = (freqKhz - mViewStartKhz) / span;
        return mChartLeft + ratio * (mChartRight - mChartLeft);
    }

    private int xToFrequency(final float x, final int snapStepKhz) {
        final float width = Math.max(1f, mChartRight - mChartLeft);
        final float ratio = Math.max(0f, Math.min(1f, (x - mChartLeft) / width));
        final int rawKhz = Math.round(mViewStartKhz + ratio * (mViewEndKhz - mViewStartKhz));
        return snapFrequencyKhz(rawKhz, mLowerKhz, mUpperKhz, snapStepKhz);
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(@NonNull final MotionEvent event) {
        if (!isEnabled() || mChartRight <= mChartLeft) {
            return false;
        }

        mScaleDetector.onTouchEvent(event);
        mGestureDetector.onTouchEvent(event);

        final int action = event.getActionMasked();

        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                final ViewParent parent = getParent();

                if (parent != null) {
                    parent.requestDisallowInterceptTouchEvent(true);
                }

                mDownX = event.getX();
                mDownY = event.getY();
                mLastPanX = mDownX;
                mTouchMoved = false;
                mIsPanning = false;
                mIsLongPressScrub = false;
                mIsScrubbingAt1x = false;
                return true;
            }

            case MotionEvent.ACTION_POINTER_DOWN: {
                // Entering multi-touch (pinch): cancel single-finger gestures.
                mTouchMoved = true;
                mIsPanning = false;
                mIsLongPressScrub = false;
                mIsScrubbingAt1x = false;
                clearPreview();
                return true;
            }

            case MotionEvent.ACTION_MOVE: {
                if (mIsScaling || event.getPointerCount() > 1) {
                    return true;
                }

                final float x = event.getX();
                final float y = event.getY();
                final float dxFromDown = x - mDownX;
                final float dyFromDown = y - mDownY;

                if (!mTouchMoved && Math.hypot(dxFromDown, dyFromDown) > mTouchSlop) {
                    mTouchMoved = true;
                }

                if (mIsLongPressScrub) {
                    updatePreviewFromTouch(x);
                } else if (mZoom > MIN_ZOOM + 0.01f) {
                    if (mTouchMoved) {
                        mIsPanning = true;
                        panByPixels(x - mLastPanX);
                        invalidate();
                    }
                } else if (mTouchMoved) {
                    // At 1x zoom, single-finger drag scrubs the measurement crosshair.
                    mIsScrubbingAt1x = true;
                    updatePreviewFromTouch(x);
                }

                mLastPanX = x;
                return true;
            }

            case MotionEvent.ACTION_UP: {
                final boolean wasTap = !mTouchMoved && !mIsScaling && !mIsPanning
                        && !mIsLongPressScrub && !mIsScrubbingAt1x;

                mIsPanning = false;
                mIsLongPressScrub = false;
                mIsScrubbingAt1x = false;
                clearPreview();

                if (wasTap && !mScanning && mListener != null) {
                    final int selectedFreq = xToFrequency(event.getX(), mSnapStepKhz);
                    mListener.onSelectFrequency(selectedFreq);
                }

                return true;
            }

            case MotionEvent.ACTION_CANCEL: {
                mIsScaling = false;
                mIsPanning = false;
                mIsLongPressScrub = false;
                mIsScrubbingAt1x = false;
                clearPreview();
                return true;
            }

            default: {
                return super.onTouchEvent(event);
            }
        }
    }

    private void updatePreviewFromTouch(final float x) {
        // Use 50 kHz resolution while inspecting the curve so every bin is readable.
        final int freqKhz = xToFrequency(x, SPECTRUM_STEP_KHZ);
        mPreviewFrequencyKhz = freqKhz;
        invalidate();

        if (mListener == null) {
            return;
        }

        final int idx = indexForFrequency(freqKhz);
        final int rmssi = (idx >= 0 && idx < mRmssi.length) ? mRmssi[idx] : RadioState.RMSSI_UNKNOWN;
        final int sinr = (idx >= 0 && idx < mSinr.length) ? mSinr[idx] : RadioState.SINR_UNKNOWN;
        mListener.onPreview(freqKhz, rmssi, sinr);
    }

    private void clearPreview() {
        if (mPreviewFrequencyKhz != 0) {
            mPreviewFrequencyKhz = 0;
            invalidate();

            if (mListener != null) {
                mListener.onPreviewCleared();
            }
        }
    }

    @Override
    protected void onDraw(@NonNull final Canvas canvas) {
        super.onDraw(canvas);

        final int width = getWidth();
        final int height = getHeight();

        if (width <= 0 || height <= 0) {
            return;
        }

        final float density = getResources().getDisplayMetrics().density;

        final int borderColor = MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOutlineVariant,
                ContextCompat.getColor(getContext(), R.color.rfm_md_secondary_container)
        );
        final int mutedColor = MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnSurfaceVariant,
                ContextCompat.getColor(getContext(), R.color.text_secondary)
        );
        final int onSurfaceColor = MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnSurface,
                ContextCompat.getColor(getContext(), R.color.text_primary)
        );
        final int primaryColor = MaterialColors.getColor(
                this,
                androidx.appcompat.R.attr.colorPrimary,
                ContextCompat.getColor(getContext(), R.color.rfm_md_primary)
        );
        final int onPrimaryColor = MaterialColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnPrimary,
                ContextCompat.getColor(getContext(), R.color.rfm_md_on_primary)
        );

        mGridPaint.setColor(borderColor);
        mGridPaint.setAlpha(135);
        mAxisPaint.setColor(borderColor);
        mAxisPaint.setAlpha(190);
        mLabelPaint.setColor(mutedColor);
        mLabelPaint.setAlpha(205);
        mPlaceholderPaint.setColor(mutedColor);

        // Scan observed min/max for both metrics across the full band (so Y-scale stays stable during pan).
        boolean hasRmssi = false;
        boolean hasSinr = false;
        int minRmssi = Integer.MAX_VALUE;
        int maxRmssi = Integer.MIN_VALUE;
        int minSinr = Integer.MAX_VALUE;
        int maxSinr = Integer.MIN_VALUE;

        for (int i = 0; i < mRmssi.length; i++) {
            final int r = mRmssi[i];

            if (r != RadioState.RMSSI_UNKNOWN) {
                hasRmssi = true;

                if (r < minRmssi) {
                    minRmssi = r;
                }

                if (r > maxRmssi) {
                    maxRmssi = r;
                }
            }

            final int s = mSinr[i];

            if (s != RadioState.SINR_UNKNOWN) {
                hasSinr = true;

                if (s < minSinr) {
                    minSinr = s;
                }

                if (s > maxSinr) {
                    maxSinr = s;
                }
            }
        }

        final boolean useRmssi = mMetric == Metric.RMSSI || !hasSinr;
        final int axisMin;
        final int axisMax;

        if (useRmssi) {
            if (hasRmssi) {
                axisMin = Math.max(-125, Math.min(-85, minRmssi - 3));
                axisMax = Math.max(axisMin + 24, Math.min(-15, maxRmssi + 4));
            } else {
                axisMin = DEFAULT_RMSSI_MIN;
                axisMax = DEFAULT_RMSSI_MAX;
            }
        } else {
            axisMin = Math.max(-20, Math.min(0, minSinr - 1));
            axisMax = Math.max(axisMin + 15, maxSinr + 3);
        }

        final String maxLabel = String.valueOf(axisMax);
        final String minLabel = String.valueOf(axisMin);
        final float axisLabelWidth = Math.max(
                mLabelPaint.measureText("-110"),
                Math.max(mLabelPaint.measureText(minLabel), mLabelPaint.measureText(maxLabel))
        );

        final float padTop = 8f * density;
        final float padRight = 12f * density;
        final float xAxisHeight = 20f * density;

        mChartLeft = axisLabelWidth + 8f * density;
        mChartRight = width - padRight;
        mChartTop = padTop;
        mChartBottom = height - xAxisHeight;

        final float chartWidth = Math.max(1f, mChartRight - mChartLeft);
        final float chartHeight = Math.max(1f, mChartBottom - mChartTop);

        if (mGradientTop != mChartTop || mGradientBottom != mChartBottom) {
            mGradientTop = mChartTop;
            mGradientBottom = mChartBottom;
            mFillPaint.setShader(new LinearGradient(
                    0f, mChartTop, 0f, mChartBottom,
                    FILL_GRADIENT_COLORS, GRADIENT_POSITIONS, Shader.TileMode.CLAMP
            ));
            mStrokePaint.setShader(new LinearGradient(
                    0f, mChartTop, 0f, mChartBottom,
                    STROKE_GRADIENT_COLORS, GRADIENT_POSITIONS, Shader.TileMode.CLAMP
            ));
        }

        // Horizontal grid lines and Y-axis labels (4 static levels).
        final Paint.FontMetrics fm = mLabelPaint.getFontMetrics();
        mLabelPaint.setTextAlign(Paint.Align.RIGHT);
        final int ySteps = 3;

        for (int i = 0; i <= ySteps; i++) {
            final float frac = i / (float) ySteps;
            final float y = mChartTop + chartHeight * frac;
            final int val = Math.round(axisMax - (axisMax - axisMin) * frac);
            canvas.drawLine(mChartLeft, y, mChartRight, y, i == ySteps ? mAxisPaint : mGridPaint);
            final float baseline = y - (fm.ascent + fm.descent) * 0.5f;
            canvas.drawText(String.valueOf(val), mChartLeft - 5f * density, baseline, mLabelPaint);
        }

        // Adaptive X-axis grid lines & frequency labels based on visible span (zoom level).
        drawXAxis(canvas, chartWidth, density, fm);

        // Left border axis line.
        canvas.drawLine(mChartLeft, mChartTop, mChartLeft, mChartBottom, mAxisPaint);

        // Clip plot contents cleanly to chart area so zoomed edges never bleed over Y-axis.
        canvas.save();
        canvas.clipRect(mChartLeft, mChartTop, mChartRight, mChartBottom);

        // Current tuned frequency highlight band.
        if (mCurrentFrequencyKhz >= mLowerKhz && mCurrentFrequencyKhz <= mUpperKhz) {
            final float cx = frequencyToX(mCurrentFrequencyKhz);
            final float halfBand = 3.5f * density;
            mCurrentBandPaint.setColor((onSurfaceColor & 0x00FFFFFF) | (40 << 24));
            canvas.drawRect(cx - halfBand, mChartTop, cx + halfBand, mChartBottom, mCurrentBandPaint);
        }

        // Spectrum curve & vertical gradient fill.
        if (mValidCount > 0) {
            drawSpectrumCurve(canvas, useRmssi, axisMin, axisMax, chartHeight);
        } else if (!mScanning) {
            final Paint.FontMetrics pfm = mPlaceholderPaint.getFontMetrics();
            final float centerY = (mChartTop + mChartBottom) * 0.5f - (pfm.ascent + pfm.descent) * 0.5f;
            canvas.drawText(mEmptyText, (mChartLeft + mChartRight) * 0.5f, centerY, mPlaceholderPaint);
        }

        // Crisp center hairline for current frequency.
        if (mCurrentFrequencyKhz >= mLowerKhz && mCurrentFrequencyKhz <= mUpperKhz) {
            final float cx = frequencyToX(mCurrentFrequencyKhz);
            mCurrentLinePaint.setColor((onSurfaceColor & 0x00FFFFFF) | (150 << 24));
            canvas.drawLine(cx, mChartTop, cx, mChartBottom, mCurrentLinePaint);
        }

        // Live sweep cursor while scanning.
        if (mScanning && mLastScannedFrequencyKhz >= mLowerKhz && mLastScannedFrequencyKhz <= mUpperKhz) {
            final float sx = frequencyToX(mLastScannedFrequencyKhz);
            mSweepCursorPaint.setColor(primaryColor);
            canvas.drawLine(sx, mChartTop, sx, mChartBottom, mSweepCursorPaint);
        }

        // Crosshair vertical/horizontal lines & dot (clipped inside chart).
        boolean drawCrosshairBadges = false;
        float crossX = 0f;
        float crossY = 0f;
        int crossVal = 0;
        boolean hasCrossVal = false;

        if (mPreviewFrequencyKhz >= mLowerKhz && mPreviewFrequencyKhz <= mUpperKhz) {
            crossX = frequencyToX(mPreviewFrequencyKhz);

            if (crossX >= mChartLeft && crossX <= mChartRight) {
                drawCrosshairBadges = true;
                mTouchLinePaint.setColor(onSurfaceColor);
                mTouchLinePaint.setAlpha(220);
                canvas.drawLine(crossX, mChartTop, crossX, mChartBottom, mTouchLinePaint);

                final int idx = indexForFrequency(mPreviewFrequencyKhz);

                if (idx >= 0) {
                    final int val = useRmssi ? mRmssi[idx] : mSinr[idx];
                    final int unknown = useRmssi ? RadioState.RMSSI_UNKNOWN : RadioState.SINR_UNKNOWN;

                    if (val != unknown) {
                        hasCrossVal = true;
                        crossVal = val;
                        final float norm = SignalGraphView.normalize(val, axisMin, axisMax);
                        crossY = mChartBottom - norm * chartHeight;

                        // Horizontal dashed line to the left Y-axis.
                        mTouchHorizPaint.setColor(primaryColor);
                        mTouchHorizPaint.setAlpha(210);
                        canvas.drawLine(mChartLeft, crossY, crossX, crossY, mTouchHorizPaint);

                        mTouchHaloPaint.setColor((onSurfaceColor & 0x00FFFFFF) | (75 << 24));
                        mTouchDotPaint.setColor(onSurfaceColor);
                        canvas.drawCircle(crossX, crossY, 6f * density, mTouchHaloPaint);
                        canvas.drawCircle(crossX, crossY, 3f * density, mTouchDotPaint);
                    }
                }
            }
        }

        canvas.restore();

        // Draw dynamic Y-axis and X-axis value pills outside the chart clip so they sit cleanly on the axes.
        if (drawCrosshairBadges) {
            mBadgeBgPaint.setColor(primaryColor);
            mBadgeTextPaint.setColor(onPrimaryColor);
            final Paint.FontMetrics bfm = mBadgeTextPaint.getFontMetrics();
            final float badgeHeight = (bfm.descent - bfm.ascent) + 4f * density;
            final float radius = 4f * density;

            if (hasCrossVal) {
                final String valText = String.valueOf(crossVal);
                final float badgeW = Math.max(24f * density, mChartLeft - 3f * density);
                final float top = Math.max(0f, Math.min(mChartBottom - badgeHeight, crossY - badgeHeight * 0.5f));
                final float right = mChartLeft - 2f * density;
                final float left = Math.max(0f, right - badgeW);
                mBadgeRect.set(left, top, right, top + badgeHeight);
                canvas.drawRoundRect(mBadgeRect, radius, radius, mBadgeBgPaint);
                final float baseline = mBadgeRect.centerY() - (bfm.ascent + bfm.descent) * 0.5f;
                canvas.drawText(valText, mBadgeRect.centerX(), baseline, mBadgeTextPaint);
            }

            final String freqText = String.format(Locale.US, "%.2f", mPreviewFrequencyKhz / 1000.0);
            final float freqBadgeW = mBadgeTextPaint.measureText("108.00") + 10f * density;
            final float halfW = freqBadgeW * 0.5f;
            final float centerX = Math.max(mChartLeft + halfW, Math.min(mChartRight - halfW, crossX));
            final float top = mChartBottom + 2f * density;
            mBadgeRect.set(centerX - halfW, top, centerX + halfW, Math.min(height, top + badgeHeight));
            canvas.drawRoundRect(mBadgeRect, radius, radius, mBadgeBgPaint);
            final float baseline = mBadgeRect.centerY() - (bfm.ascent + bfm.descent) * 0.5f;
            canvas.drawText(freqText, mBadgeRect.centerX(), baseline, mBadgeTextPaint);
        }
    }

    private void drawXAxis(
            @NonNull final Canvas canvas,
            final float chartWidth,
            final float density,
            @NonNull final Paint.FontMetrics fm
    ) {
        final float visibleSpanKhz = Math.max(SPECTRUM_STEP_KHZ, mViewEndKhz - mViewStartKhz);
        final int[] candidateStepsKhz = {200, 500, 1000, 2000, 5000, 10000};
        final float intLabelSpacingPx = mLabelPaint.measureText("108") + 10f * density;
        final float decLabelSpacingPx = mLabelPaint.measureText("108.00") + 10f * density;

        int stepKhz = candidateStepsKhz[candidateStepsKhz.length - 1];

        for (final int candidate : candidateStepsKhz) {
            final float pxPerStep = (candidate / visibleSpanKhz) * chartWidth;
            final float minSpacing = candidate < 1000 ? decLabelSpacingPx : intLabelSpacingPx;

            if (pxPerStep >= minSpacing) {
                stepKhz = candidate;
                break;
            }
        }

        final boolean showDecimal = stepKhz < 1000;
        final int firstTickKhz = ((int) Math.ceil(mViewStartKhz / stepKhz)) * stepKhz;
        final int lastTickKhz = (int) Math.floor(mViewEndKhz);
        final float xLabelBaseline = mChartBottom - fm.ascent + 3f * density;
        mLabelPaint.setTextAlign(Paint.Align.CENTER);

        for (int freqKhz = firstTickKhz; freqKhz <= lastTickKhz; freqKhz += stepKhz) {
            final float x = frequencyToX(freqKhz);

            if (x < mChartLeft - 1f || x > mChartRight + 1f) {
                continue;
            }

            canvas.drawLine(x, mChartTop, x, mChartBottom, mGridPaint);
            final String text = showDecimal
                    ? String.format(Locale.US, "%.2f", freqKhz / 1000.0)
                    : String.format(Locale.US, "%d", freqKhz / 1000);
            final float halfW = mLabelPaint.measureText(text) * 0.5f;

            if (x - halfW >= mChartLeft - 2f * density && x + halfW <= getWidth() - 2f * density) {
                canvas.drawText(text, x, xLabelBaseline, mLabelPaint);
            }
        }
    }

    private void drawSpectrumCurve(
            @NonNull final Canvas canvas,
            final boolean useRmssi,
            final int axisMin,
            final int axisMax,
            final float chartHeight
    ) {
        final int[] values = useRmssi ? mRmssi : mSinr;
        final int unknown = useRmssi ? RadioState.RMSSI_UNKNOWN : RadioState.SINR_UNKNOWN;

        if (values.length == 0) {
            return;
        }

        // Only iterate bins overlapping the visible viewport (+1 margin bin on each side for clean edges).
        final int startIdx = Math.max(
                0,
                (int) Math.floor((mViewStartKhz - mLowerKhz) / SPECTRUM_STEP_KHZ) - 1
        );
        final int endIdx = Math.min(
                values.length - 1,
                (int) Math.ceil((mViewEndKhz - mLowerKhz) / SPECTRUM_STEP_KHZ) + 1
        );

        mFillPath.reset();
        mStrokePath.reset();

        boolean inSegment = false;
        float segmentLastX = 0f;
        int segmentPoints = 0;

        for (int i = startIdx; i <= endIdx; i++) {
            final int val = values[i];

            if (val == unknown) {
                if (inSegment) {
                    closeSegment(segmentLastX);
                    inSegment = false;
                    segmentPoints = 0;
                }

                continue;
            }

            final float x = frequencyToX(mLowerKhz + i * SPECTRUM_STEP_KHZ);
            final float y = mChartBottom - SignalGraphView.normalize(val, axisMin, axisMax) * chartHeight;

            if (!inSegment) {
                mFillPath.moveTo(x, mChartBottom);
                mFillPath.lineTo(x, y);
                mStrokePath.moveTo(x, y);
                inSegment = true;
                segmentPoints = 1;
            } else {
                mFillPath.lineTo(x, y);
                mStrokePath.lineTo(x, y);
                segmentPoints++;
            }

            segmentLastX = x;
        }

        if (inSegment) {
            if (segmentPoints == 1) {
                mFillPath.lineTo(segmentLastX + 2f, mChartBottom);
            } else {
                closeSegment(segmentLastX);
            }
        }

        canvas.drawPath(mFillPath, mFillPaint);
        canvas.drawPath(mStrokePath, mStrokePaint);
    }

    private void closeSegment(final float lastX) {
        mFillPath.lineTo(lastX, mChartBottom);
        mFillPath.close();
    }
}
