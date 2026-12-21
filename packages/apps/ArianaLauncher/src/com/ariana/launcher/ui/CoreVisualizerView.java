package com.ariana.launcher.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.view.animation.LinearInterpolator;

import java.util.Random;

public class CoreVisualizerView extends View {

    public enum AgentState {
        IDLE, LISTENING, PROCESSING, EXECUTING, ERROR
    }

    private static final int COLOR_CYAN       = 0xFF00E5FF;
    private static final int COLOR_CYAN_DARK  = 0xFF0091EA;
    private static final int COLOR_BG         = 0xFF060A10;
    private static final int COLOR_AMBER      = 0xFFFFB300;
    private static final int COLOR_RED        = 0xFFFF1744;
    private static final int COLOR_GREEN      = 0xFF00E676;

    private static final int PARTICLE_COUNT = 24;

    private AgentState currentState = AgentState.IDLE;

    private final Paint outerRingPaint;
    private final Paint outerGlowPaint;
    private final Paint middleRingPaint;
    private final Paint coreGradientPaint;
    private final Paint particlePaint;
    private final Paint overlayPaint;

    private float outerRotation = 0f;
    private float middleAlpha = 0.4f;
    private float coreScale = 1.0f;
    private float glowRadius = 8f;
    private float particleSpeedMultiplier = 1.0f;
    private float overlayAlpha = 0f;
    private int overlayColor = COLOR_AMBER;

    private ValueAnimator rotationAnimator;
    private ValueAnimator pulseAnimator;
    private ValueAnimator glowAnimator;
    private ValueAnimator particleAnimator;
    private ValueAnimator overlayAnimator;

    private float centerX;
    private float centerY;
    private float baseRadius;

    private final float[] particleAngles;
    private final float[] particleRadii;
    private final float[] particleSpeeds;
    private final float[] particleSizes;

    private boolean gradientNeedsRebuild = true;

    public CoreVisualizerView(Context context) {
        this(context, null);
    }

    public CoreVisualizerView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public CoreVisualizerView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);

        setLayerType(LAYER_TYPE_HARDWARE, null);

        outerRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        outerRingPaint.setColor(COLOR_CYAN);
        outerRingPaint.setStyle(Paint.Style.STROKE);
        outerRingPaint.setStrokeWidth(3f);
        outerRingPaint.setPathEffect(new DashPathEffect(new float[]{20f, 10f}, 0f));

        outerGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        outerGlowPaint.setColor(COLOR_CYAN);
        outerGlowPaint.setStyle(Paint.Style.STROKE);
        outerGlowPaint.setStrokeWidth(6f);
        outerGlowPaint.setAlpha(60);
        try {
            outerGlowPaint.setMaskFilter(new BlurMaskFilter(8f, BlurMaskFilter.Blur.NORMAL));
        } catch (Exception e) {
            // BlurMaskFilter may not work with hardware layers on some devices;
            // the visual degrades gracefully without it.
        }

        middleRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        middleRingPaint.setColor(COLOR_CYAN_DARK);
        middleRingPaint.setStyle(Paint.Style.STROKE);
        middleRingPaint.setStrokeWidth(2f);

        coreGradientPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        particlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        particlePaint.setColor(COLOR_CYAN);

        overlayPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        overlayPaint.setStyle(Paint.Style.STROKE);
        overlayPaint.setStrokeWidth(4f);

        Random rng = new Random(42);
        particleAngles = new float[PARTICLE_COUNT];
        particleRadii = new float[PARTICLE_COUNT];
        particleSpeeds = new float[PARTICLE_COUNT];
        particleSizes = new float[PARTICLE_COUNT];
        for (int i = 0; i < PARTICLE_COUNT; i++) {
            particleAngles[i] = rng.nextFloat() * 360f;
            particleRadii[i] = 0.55f + rng.nextFloat() * 0.4f;
            particleSpeeds[i] = 0.3f + rng.nextFloat() * 0.7f;
            particleSizes[i] = 1.5f + rng.nextFloat() * 2.5f;
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = getDefaultSize(getSuggestedMinimumWidth(), widthMeasureSpec);
        int height = getDefaultSize(getSuggestedMinimumHeight(), heightMeasureSpec);
        int size = Math.min(width, height);
        setMeasuredDimension(size, size);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        centerX = w / 2f;
        centerY = h / 2f;
        baseRadius = Math.min(w, h) / 2f * 0.85f;
        gradientNeedsRebuild = true;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);

        if (baseRadius <= 0) return;

        if (gradientNeedsRebuild) {
            float coreR = baseRadius * 0.35f;
            RadialGradient gradient = new RadialGradient(
                    centerX, centerY, coreR,
                    COLOR_CYAN, COLOR_BG,
                    Shader.TileMode.CLAMP);
            coreGradientPaint.setShader(gradient);
            gradientNeedsRebuild = false;
        }

        // Inner core
        float coreR = baseRadius * 0.35f * coreScale;
        canvas.drawCircle(centerX, centerY, coreR, coreGradientPaint);

        // Middle ring
        float middleR = baseRadius * 0.55f;
        middleRingPaint.setAlpha((int) (middleAlpha * 255));
        canvas.drawCircle(centerX, centerY, middleR, middleRingPaint);

        // Outer ring with rotation
        canvas.save();
        canvas.rotate(outerRotation, centerX, centerY);
        float outerR = baseRadius * 0.85f;
        canvas.drawCircle(centerX, centerY, outerR, outerRingPaint);
        // Glow layer needs software for BlurMaskFilter
        canvas.drawCircle(centerX, centerY, outerR, outerGlowPaint);
        canvas.restore();

        // Particles
        for (int i = 0; i < PARTICLE_COUNT; i++) {
            float angle = particleAngles[i];
            float r = particleRadii[i] * baseRadius;
            float px = centerX + (float) Math.cos(Math.toRadians(angle)) * r;
            float py = centerY + (float) Math.sin(Math.toRadians(angle)) * r;
            int alpha = 100 + (int) (155 * (particleRadii[i] - 0.55f) / 0.4f);
            particlePaint.setAlpha(Math.min(255, Math.max(0, alpha)));
            canvas.drawCircle(px, py, particleSizes[i], particlePaint);
        }

        // State overlay ring
        if (overlayAlpha > 0.01f) {
            overlayPaint.setColor(overlayColor);
            overlayPaint.setAlpha((int) (overlayAlpha * 255));
            canvas.drawCircle(centerX, centerY, baseRadius * 0.7f, overlayPaint);
        }
    }

    public void setState(AgentState state) {
        if (state == currentState) return;
        currentState = state;
        stopAnimators();
        switch (state) {
            case IDLE:
                startIdleAnimations();
                break;
            case LISTENING:
                startListeningAnimations();
                break;
            case PROCESSING:
                startProcessingAnimations();
                break;
            case EXECUTING:
                startExecutingAnimations();
                break;
            case ERROR:
                startErrorAnimations();
                break;
        }
    }

    public AgentState getState() {
        return currentState;
    }

    private void startIdleAnimations() {
        overlayColor = COLOR_CYAN;
        overlayAlpha = 0f;
        particlePaint.setColor(COLOR_CYAN);

        rotationAnimator = ValueAnimator.ofFloat(0f, 360f);
        rotationAnimator.setDuration(12000);
        rotationAnimator.setRepeatCount(ValueAnimator.INFINITE);
        rotationAnimator.setInterpolator(new LinearInterpolator());
        rotationAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                outerRotation = (Float) animation.getAnimatedValue();
                advanceParticles(0.5f);
                invalidate();
            }
        });
        rotationAnimator.start();

        pulseAnimator = ValueAnimator.ofFloat(0.3f, 0.5f);
        pulseAnimator.setDuration(3000);
        pulseAnimator.setRepeatCount(ValueAnimator.INFINITE);
        pulseAnimator.setRepeatMode(ValueAnimator.REVERSE);
        pulseAnimator.setInterpolator(new AccelerateDecelerateInterpolator());
        pulseAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                middleAlpha = (Float) animation.getAnimatedValue();
            }
        });
        pulseAnimator.start();

        glowAnimator = ValueAnimator.ofFloat(0.95f, 1.05f);
        glowAnimator.setDuration(4000);
        glowAnimator.setRepeatCount(ValueAnimator.INFINITE);
        glowAnimator.setRepeatMode(ValueAnimator.REVERSE);
        glowAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                coreScale = (Float) animation.getAnimatedValue();
            }
        });
        glowAnimator.start();
    }

    private void startListeningAnimations() {
        overlayColor = COLOR_CYAN;
        overlayAlpha = 0f;
        particlePaint.setColor(COLOR_CYAN);

        rotationAnimator = ValueAnimator.ofFloat(0f, 360f);
        rotationAnimator.setDuration(8000);
        rotationAnimator.setRepeatCount(ValueAnimator.INFINITE);
        rotationAnimator.setInterpolator(new LinearInterpolator());
        rotationAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                outerRotation = (Float) animation.getAnimatedValue();
                advanceParticles(0.8f);
                invalidate();
            }
        });
        rotationAnimator.start();

        pulseAnimator = ValueAnimator.ofFloat(0.9f, 1.15f);
        pulseAnimator.setDuration(1200);
        pulseAnimator.setRepeatCount(ValueAnimator.INFINITE);
        pulseAnimator.setRepeatMode(ValueAnimator.REVERSE);
        pulseAnimator.setInterpolator(new AccelerateDecelerateInterpolator());
        pulseAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                coreScale = (Float) animation.getAnimatedValue();
            }
        });
        pulseAnimator.start();

        glowAnimator = ValueAnimator.ofFloat(0.5f, 0.9f);
        glowAnimator.setDuration(1200);
        glowAnimator.setRepeatCount(ValueAnimator.INFINITE);
        glowAnimator.setRepeatMode(ValueAnimator.REVERSE);
        glowAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                middleAlpha = (Float) animation.getAnimatedValue();
            }
        });
        glowAnimator.start();
    }

    private void startProcessingAnimations() {
        overlayColor = COLOR_CYAN;
        overlayAlpha = 0f;
        particlePaint.setColor(COLOR_CYAN);

        rotationAnimator = ValueAnimator.ofFloat(0f, 360f);
        rotationAnimator.setDuration(2000);
        rotationAnimator.setRepeatCount(ValueAnimator.INFINITE);
        rotationAnimator.setInterpolator(new LinearInterpolator());
        rotationAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                outerRotation = (Float) animation.getAnimatedValue();
                advanceParticles(2.5f);
                invalidate();
            }
        });
        rotationAnimator.start();

        pulseAnimator = ValueAnimator.ofFloat(0.6f, 1.0f);
        pulseAnimator.setDuration(600);
        pulseAnimator.setRepeatCount(ValueAnimator.INFINITE);
        pulseAnimator.setRepeatMode(ValueAnimator.REVERSE);
        pulseAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                middleAlpha = (Float) animation.getAnimatedValue();
            }
        });
        pulseAnimator.start();

        glowAnimator = ValueAnimator.ofFloat(0.98f, 1.08f);
        glowAnimator.setDuration(800);
        glowAnimator.setRepeatCount(ValueAnimator.INFINITE);
        glowAnimator.setRepeatMode(ValueAnimator.REVERSE);
        glowAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                coreScale = (Float) animation.getAnimatedValue();
            }
        });
        glowAnimator.start();
    }

    private void startExecutingAnimations() {
        overlayColor = COLOR_AMBER;
        particlePaint.setColor(COLOR_AMBER);

        rotationAnimator = ValueAnimator.ofFloat(0f, 360f);
        rotationAnimator.setDuration(4000);
        rotationAnimator.setRepeatCount(ValueAnimator.INFINITE);
        rotationAnimator.setInterpolator(new LinearInterpolator());
        rotationAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                outerRotation = (Float) animation.getAnimatedValue();
                advanceParticles(1.5f);
                invalidate();
            }
        });
        rotationAnimator.start();

        overlayAnimator = ValueAnimator.ofFloat(0f, 0.6f, 0f);
        overlayAnimator.setDuration(800);
        overlayAnimator.setRepeatCount(ValueAnimator.INFINITE);
        overlayAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                overlayAlpha = (Float) animation.getAnimatedValue();
            }
        });
        overlayAnimator.start();

        pulseAnimator = ValueAnimator.ofFloat(0.95f, 1.1f, 0.95f);
        pulseAnimator.setDuration(400);
        pulseAnimator.setRepeatCount(ValueAnimator.INFINITE);
        pulseAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                coreScale = (Float) animation.getAnimatedValue();
            }
        });
        pulseAnimator.start();
    }

    private void startErrorAnimations() {
        overlayColor = COLOR_RED;
        particlePaint.setColor(COLOR_RED);

        rotationAnimator = ValueAnimator.ofFloat(0f, 360f);
        rotationAnimator.setDuration(10000);
        rotationAnimator.setRepeatCount(ValueAnimator.INFINITE);
        rotationAnimator.setInterpolator(new LinearInterpolator());
        rotationAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                outerRotation = (Float) animation.getAnimatedValue();
                advanceParticles(0.3f);
                invalidate();
            }
        });
        rotationAnimator.start();

        overlayAnimator = ValueAnimator.ofFloat(0f, 0.8f, 0f);
        overlayAnimator.setDuration(1000);
        overlayAnimator.setRepeatCount(ValueAnimator.INFINITE);
        overlayAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                overlayAlpha = (Float) animation.getAnimatedValue();
            }
        });
        overlayAnimator.start();
    }

    private void advanceParticles(float speedFactor) {
        for (int i = 0; i < PARTICLE_COUNT; i++) {
            particleAngles[i] = (particleAngles[i] + particleSpeeds[i] * speedFactor) % 360f;
        }
    }

    private void stopAnimators() {
        if (rotationAnimator != null) { rotationAnimator.cancel(); rotationAnimator = null; }
        if (pulseAnimator != null) { pulseAnimator.cancel(); pulseAnimator = null; }
        if (glowAnimator != null) { glowAnimator.cancel(); glowAnimator = null; }
        if (particleAnimator != null) { particleAnimator.cancel(); particleAnimator = null; }
        if (overlayAnimator != null) { overlayAnimator.cancel(); overlayAnimator = null; }
        overlayAlpha = 0f;
        coreScale = 1.0f;
        middleAlpha = 0.4f;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        setState(currentState);
    }

    @Override
    protected void onDetachedFromWindow() {
        stopAnimators();
        super.onDetachedFromWindow();
    }
}
