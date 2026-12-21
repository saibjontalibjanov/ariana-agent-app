package com.ariana.launcher.ui;

import android.Manifest;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.fingerprint.FingerprintManager;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.TranslateAnimation;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.ariana.launcher.R;

public class ConfirmationCardView extends FrameLayout {

    public enum RiskLevel {
        LOW, MEDIUM, HIGH, CRITICAL
    }

    public interface OnConfirmationResultListener {
        void onAuthorized();
        void onDenied();
    }

    private static final int COLOR_CYAN  = 0xFF00E5FF;
    private static final int COLOR_AMBER = 0xFFFFB300;
    private static final int COLOR_RED   = 0xFFFF1744;

    private static final long TIMEOUT_MS = 30000;
    private static final long HOLD_DURATION_MS = 3000;
    private static final int ANIM_DURATION = 300;

    private TextView titleView;
    private TextView descriptionView;
    private TextView actionDetailView;
    private View riskBar;
    private View authorizeButton;
    private TextView authorizeText;
    private ProgressBar holdProgress;
    private View denyButton;
    private ImageView fingerprintIcon;
    private TextView fingerprintHint;

    private OnConfirmationResultListener resultListener;
    private RiskLevel currentRiskLevel = RiskLevel.LOW;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private CancellationSignal fpCancelSignal;
    private ValueAnimator pulseAnimator;

    private boolean holdActive = false;
    private long holdStartTime = 0;
    private boolean isShowing = false;

    private final Runnable timeoutRunnable = new Runnable() {
        @Override
        public void run() {
            deny();
        }
    };

    private final Runnable holdTickRunnable = new Runnable() {
        @Override
        public void run() {
            if (!holdActive) return;
            long elapsed = System.currentTimeMillis() - holdStartTime;
            int progress = (int) ((elapsed * 100) / HOLD_DURATION_MS);
            if (progress >= 100) {
                holdProgress.setProgress(100);
                holdActive = false;
                authorize();
            } else {
                holdProgress.setProgress(progress);
                handler.postDelayed(this, 30);
            }
        }
    };

    public ConfirmationCardView(Context context) {
        this(context, null);
    }

    public ConfirmationCardView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public ConfirmationCardView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init(context);
    }

    private void init(Context context) {
        LayoutInflater.from(context).inflate(R.layout.card_confirmation, this, true);

        titleView = (TextView) findViewById(R.id.confirm_title);
        descriptionView = (TextView) findViewById(R.id.confirm_description);
        actionDetailView = (TextView) findViewById(R.id.confirm_action_detail);
        riskBar = findViewById(R.id.confirm_risk_bar);
        authorizeButton = findViewById(R.id.confirm_authorize_btn);
        authorizeText = (TextView) findViewById(R.id.confirm_authorize_text);
        holdProgress = (ProgressBar) findViewById(R.id.confirm_hold_progress);
        denyButton = findViewById(R.id.confirm_deny_btn);
        fingerprintIcon = (ImageView) findViewById(R.id.confirm_fingerprint_icon);
        fingerprintHint = (TextView) findViewById(R.id.confirm_fingerprint_hint);

        setVisibility(GONE);

        denyButton.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                deny();
            }
        });
    }

    public void setOnConfirmationResultListener(OnConfirmationResultListener listener) {
        this.resultListener = listener;
    }

    public void show(String title, String description, String actionDetail, RiskLevel riskLevel) {
        currentRiskLevel = riskLevel;

        titleView.setText(title);
        descriptionView.setText(description);
        actionDetailView.setText(actionDetail);

        int barColor;
        switch (riskLevel) {
            case LOW:
                barColor = COLOR_CYAN;
                break;
            case MEDIUM:
                barColor = COLOR_AMBER;
                break;
            case HIGH:
            case CRITICAL:
                barColor = COLOR_RED;
                break;
            default:
                barColor = COLOR_CYAN;
                break;
        }
        riskBar.setBackgroundColor(barColor);

        boolean needsElevatedAuth = (riskLevel == RiskLevel.HIGH || riskLevel == RiskLevel.CRITICAL);

        setupAuthorizeButton(needsElevatedAuth);
        setupFingerprint(needsElevatedAuth);

        if (riskLevel == RiskLevel.CRITICAL) {
            startPulseAnimation(barColor);
        } else {
            stopPulseAnimation();
        }

        holdProgress.setProgress(0);
        holdProgress.setVisibility(needsElevatedAuth ? VISIBLE : GONE);

        setVisibility(VISIBLE);
        isShowing = true;

        TranslateAnimation slideUp = new TranslateAnimation(
                TranslateAnimation.RELATIVE_TO_SELF, 0f,
                TranslateAnimation.RELATIVE_TO_SELF, 0f,
                TranslateAnimation.RELATIVE_TO_SELF, 1f,
                TranslateAnimation.RELATIVE_TO_SELF, 0f);
        slideUp.setDuration(ANIM_DURATION);
        slideUp.setInterpolator(new DecelerateInterpolator());
        startAnimation(slideUp);

        handler.removeCallbacks(timeoutRunnable);
        handler.postDelayed(timeoutRunnable, TIMEOUT_MS);
    }

    public void dismiss() {
        if (!isShowing) return;
        isShowing = false;

        handler.removeCallbacks(timeoutRunnable);
        handler.removeCallbacks(holdTickRunnable);
        cancelFingerprint();
        stopPulseAnimation();

        TranslateAnimation slideDown = new TranslateAnimation(
                TranslateAnimation.RELATIVE_TO_SELF, 0f,
                TranslateAnimation.RELATIVE_TO_SELF, 0f,
                TranslateAnimation.RELATIVE_TO_SELF, 0f,
                TranslateAnimation.RELATIVE_TO_SELF, 1f);
        slideDown.setDuration(ANIM_DURATION);
        slideDown.setInterpolator(new AccelerateInterpolator());
        startAnimation(slideDown);

        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                setVisibility(GONE);
            }
        }, ANIM_DURATION);
    }

    private void setupAuthorizeButton(final boolean needsHold) {
        if (needsHold) {
            authorizeText.setText("HOLD TO AUTHORIZE");
            authorizeButton.setOnTouchListener(new OnTouchListener() {
                @Override
                public boolean onTouch(View v, MotionEvent event) {
                    switch (event.getAction()) {
                        case MotionEvent.ACTION_DOWN:
                            holdActive = true;
                            holdStartTime = System.currentTimeMillis();
                            handler.post(holdTickRunnable);
                            return true;
                        case MotionEvent.ACTION_UP:
                        case MotionEvent.ACTION_CANCEL:
                            holdActive = false;
                            holdProgress.setProgress(0);
                            handler.removeCallbacks(holdTickRunnable);
                            return true;
                    }
                    return false;
                }
            });
            authorizeButton.setOnClickListener(null);
        } else {
            authorizeText.setText("AUTHORIZE");
            authorizeButton.setOnTouchListener(null);
            authorizeButton.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    authorize();
                }
            });
        }
    }

    private void setupFingerprint(boolean required) {
        if (!required) {
            fingerprintIcon.setVisibility(GONE);
            fingerprintHint.setVisibility(GONE);
            return;
        }

        Context ctx = getContext();
        if (ctx.checkSelfPermission(Manifest.permission.USE_FINGERPRINT)
                != PackageManager.PERMISSION_GRANTED) {
            fingerprintIcon.setVisibility(GONE);
            fingerprintHint.setVisibility(GONE);
            return;
        }

        FingerprintManager fpm = (FingerprintManager) ctx.getSystemService(Context.FINGERPRINT_SERVICE);
        if (fpm == null || !fpm.isHardwareDetected() || !fpm.hasEnrolledFingerprints()) {
            fingerprintIcon.setVisibility(GONE);
            fingerprintHint.setVisibility(GONE);
            return;
        }

        fingerprintIcon.setVisibility(VISIBLE);
        fingerprintHint.setVisibility(VISIBLE);
        fingerprintHint.setText("Touch sensor to authorize");

        fpCancelSignal = new CancellationSignal();
        fpm.authenticate(null, fpCancelSignal, 0,
                new FingerprintManager.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationSucceeded(
                            FingerprintManager.AuthenticationResult result) {
                        authorize();
                    }

                    @Override
                    public void onAuthenticationFailed() {
                        fingerprintHint.setText("Not recognized. Try again.");
                    }

                    @Override
                    public void onAuthenticationError(int errorCode, CharSequence errString) {
                        fingerprintHint.setText(errString);
                    }
                }, handler);
    }

    private void cancelFingerprint() {
        if (fpCancelSignal != null && !fpCancelSignal.isCanceled()) {
            fpCancelSignal.cancel();
        }
        fpCancelSignal = null;
    }

    private void startPulseAnimation(final int color) {
        stopPulseAnimation();
        pulseAnimator = ValueAnimator.ofFloat(1.0f, 0.3f, 1.0f);
        pulseAnimator.setDuration(1000);
        pulseAnimator.setRepeatCount(ValueAnimator.INFINITE);
        pulseAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                float alpha = (Float) animation.getAnimatedValue();
                riskBar.setAlpha(alpha);
            }
        });
        pulseAnimator.start();
    }

    private void stopPulseAnimation() {
        if (pulseAnimator != null) {
            pulseAnimator.cancel();
            pulseAnimator = null;
        }
        riskBar.setAlpha(1.0f);
    }

    private void authorize() {
        dismiss();
        if (resultListener != null) {
            resultListener.onAuthorized();
        }
    }

    private void deny() {
        dismiss();
        if (resultListener != null) {
            resultListener.onDenied();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        handler.removeCallbacksAndMessages(null);
        cancelFingerprint();
        stopPulseAnimation();
        super.onDetachedFromWindow();
    }
}
