package com.ae.glass;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.*;
import android.opengl.*;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.renderscript.*;
import android.util.AttributeSet;
import android.util.Log;
import android.view.MotionEvent;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;

import androidx.annotation.Nullable;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * 液态玻璃控件（支持动态 CPU / GPU 渲染切换）
 *
 * 效果流水线：
 *   1) 背景捕获（CPU：rootView.draw 到 Bitmap）
 *   2) 上传为纹理
 *   3) Shader Pass 1：光效叠加 + 折射 + 色散（从原纹理采样，输出到 FBO A）
 *   4) Shader Pass 2/3：水平+垂直高斯模糊（半分辨率 FBO B <-> FBO A）
 *   5) Shader Pass 4：色调 + 噪点 + 边缘光 + SDF 圆角裁剪（输出到屏幕）
 *
 * 当 GL 不可用时自动回退到原 CPU 路径（RenderScript + 像素逻辑）。
 */
public class LiquidGlassView extends FrameLayout {

    private static final String TAG = "LiquidGlassView";

    // ==================== 可配置属性 ====================
    private float cornerRadius;
    private float blurSize;
    private int bgColor;
    private float refractionSize;
    private float refractionWidth;
    private float dispersionSize;
    private float dispersionWidth;
    private boolean realTime;
    private boolean drag;
    private boolean lightingEffect;
    private int lightingColor;
    private float lightingWidth;
    private float frostedIntensity;
    private int edgeGlowColor;
    private float edgeGlowWidth;
    private float edgeGlowAlpha;
    
    // ==================== 渲染开关 ====================
    private boolean cpuRendering = false; // true=强制CPU, false=优先GPU

    // ==================== 绘制（CPU fallback 用） ====================
    private Paint glassPaint;
    private Path cornerPath;
    private RectF viewRect;

    // ==================== CPU fallback 状态 ====================
    private Bitmap originalBackground;
    private Bitmap finalBitmap;
    private RenderScript rs;
    private ScriptIntrinsicBlur blurScript;
    private boolean needUpdateBlur = true;
    private float[] edgeDistances;
    private boolean edgeDistancesValid = false;

    // ==================== 实时刷新 ====================
    private Handler handler;
    private Runnable refreshRunnable;
    private int realTimeInterval = 10;

    // ==================== 拖拽 / 光效 ====================
    private float startRawX, startRawY;
    private float startTransX, startTransY;
    private float maxDragOffset;
    private ValueAnimator resetAnimator;
    private ValueAnimator pressAnimator;
    private PointF touchPoint;
    private float lightingAlpha = 0f;
    private ValueAnimator lightingAnimator;

    // ==================== 圆角 ====================
    private float squircleN = 4.0f;
    private boolean useSquircle = true;

    // ==================== GL 相关 ====================
    private TextureView glTextureView;
    private GlRenderer glRenderer;
    private boolean useGl = false;
    private boolean glTried = false;

    // ==================== 构造 ====================
    public LiquidGlassView(Context context) {
        this(context, null);
    }

    public LiquidGlassView(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public LiquidGlassView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        initAttrs(context, attrs);
        initPaints();
        initRenderScript();
        initRealTime();
        setupBlurUpdate();
        // 优先尝试 GL；失败在 attach 后回退 CPU
        tryInitGl();
        if (!useGl) {
            setWillNotDraw(false);
            setLayerType(LAYER_TYPE_SOFTWARE, null);
        }
    }

    // ==================== 初始化 ====================
    private void initAttrs(Context context, AttributeSet attrs) {
        TypedArray ta = context.obtainStyledAttributes(attrs, R.styleable.LiquidGlassView);
        cornerRadius = ta.getDimension(R.styleable.LiquidGlassView_cornerRadius, dpToPx(24));
        blurSize = ta.getFloat(R.styleable.LiquidGlassView_blurSize, 20f);
        bgColor = ta.getColor(R.styleable.LiquidGlassView_bgColor, 0x80FFFFFF);
        refractionSize = ta.getDimension(R.styleable.LiquidGlassView_refractionSize, dpToPx(8));
        refractionWidth = ta.getDimension(R.styleable.LiquidGlassView_refractionWidth, cornerRadius * 2f);
        dispersionSize = ta.getDimension(R.styleable.LiquidGlassView_dispersionSize, dpToPx(6));
        dispersionWidth = ta.getDimension(R.styleable.LiquidGlassView_dispersionWidth, cornerRadius * 1.5f);
        realTime = ta.getBoolean(R.styleable.LiquidGlassView_realTime, false);
        drag = ta.getBoolean(R.styleable.LiquidGlassView_drag, false);
        lightingEffect = ta.getBoolean(R.styleable.LiquidGlassView_lightingEffect, false);
        lightingColor = ta.getColor(R.styleable.LiquidGlassView_lightingColor, 0xFFFFFFFF);
        lightingWidth = ta.getDimension(R.styleable.LiquidGlassView_lightingWidth, dpToPx(60));
        frostedIntensity = ta.getFloat(R.styleable.LiquidGlassView_frostedIntensity, 0f);
        edgeGlowColor = ta.getColor(R.styleable.LiquidGlassView_edgeGlowColor, 0xCCFFFFFF);
        edgeGlowWidth = ta.getDimension(R.styleable.LiquidGlassView_edgeGlowWidth, dpToPx(2));
        edgeGlowAlpha = ta.getFloat(R.styleable.LiquidGlassView_edgeGlowAlpha, 0.6f);
        useSquircle = ta.getBoolean(R.styleable.LiquidGlassView_useSquircle, true);
        squircleN = ta.getFloat(R.styleable.LiquidGlassView_squircleN, 4.0f);
        squircleN = Math.max(2f, Math.min(8f, squircleN));
        
        cpuRendering = ta.getBoolean(R.styleable.LiquidGlassView_cpuRendering, false);
        ta.recycle();

        blurSize = Math.max(0f, Math.min(25f, blurSize));
        refractionWidth = Math.max(1f, refractionWidth);
        dispersionWidth = Math.max(1f, dispersionWidth);
    }

    private void initPaints() {
        glassPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        glassPaint.setStyle(Paint.Style.FILL);
        glassPaint.setColor(bgColor);
    }

    private void initRenderScript() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            try {
                rs = RenderScript.create(getContext());
                blurScript = ScriptIntrinsicBlur.create(rs, Element.U8_4(rs));
            } catch (Exception e) {
                rs = null;
                blurScript = null;
            }
        }
    }

    private void tryInitGl() {
        if (glTried || cpuRendering) return;
        glTried = true;
        // 需要 API 18+（EGL14）
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR2) return;
        try {
            glRenderer = new GlRenderer();
            glTextureView = new TextureView(getContext());
            glTextureView.setOpaque(false);
            glTextureView.setClickable(false);
            glTextureView.setFocusable(false);
            glTextureView.setSurfaceTextureListener(glRenderer);
            // 放到最底层，子视图绘制在其上
            addView(glTextureView, 0, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
            useGl = true;
            setWillNotDraw(true);
            setLayerType(LAYER_TYPE_HARDWARE, null);
        } catch (Throwable t) {
            Log.w(TAG, "GL init failed, fallback to CPU", t);
            useGl = false;
            glRenderer = null;
            glTextureView = null;
        }
    }

    /**
     * 动态切换渲染模式。
     *
     * @param cpu true=强制CPU渲染（RenderScript），false=优先GPU渲染（OpenGL ES）
     */
    public void setCpuRendering(boolean cpu) {
        if (this.cpuRendering == cpu) return;
        this.cpuRendering = cpu;

        if (cpu) {
            // ========== 切换到 CPU ==========
            if (useGl) {
                useGl = false;
                if (glTextureView != null) {
                    removeView(glTextureView);
                    glTextureView = null;
                }
                glRenderer = null;
                setWillNotDraw(false);
                setLayerType(LAYER_TYPE_SOFTWARE, null);
                
                // 释放原有资源
                recycleBitmap(originalBackground);
                originalBackground = null;
                recycleBitmap(finalBitmap);
                finalBitmap = null;
                
                if (rs == null) initRenderScript();
                updateBackgroundBlur(); // CPU 模式重新捕获
            }
        } else {
            // ========== 切换到 GPU ==========
            if (!useGl) {
                // 重置标记，允许重新尝试初始化
                glTried = false;
                tryInitGl();
                if (useGl) {
                    setWillNotDraw(true);
                    setLayerType(LAYER_TYPE_HARDWARE, null);
                    
                    recycleBitmap(originalBackground);
                    originalBackground = null;
                    recycleBitmap(finalBitmap);
                    finalBitmap = null;
                    
                    updateBackgroundBlur(); // GL 模式重新捕获
                } else {
                    // 如果初始化失败，回退到 CPU
                    this.cpuRendering = true;
                    if (rs == null) initRenderScript();
                    updateBackgroundBlur();
                }
            }
        }
        invalidate();
    }

    public boolean isCpuRendering() {
        return cpuRendering;
    }

    private void setupBlurUpdate() {
        getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                getViewTreeObserver().removeOnGlobalLayoutListener(this);
                updateBackgroundBlur();
            }
        });
    }

    private void initRealTime() {
        handler = new Handler(Looper.getMainLooper());
        refreshRunnable = new Runnable() {
            @Override
            public void run() {
                if (realTime && getWidth() > 0 && getHeight() > 0) {
                    refreshRefraction();
                    handler.postDelayed(this, realTimeInterval);
                }
            }
        };
    }

    // ==================== 生命周期 ====================
    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (!useGl && rs == null) initRenderScript();

        if (realTime) {
            startRealTimeRefresh();
        } else if (useGl) {
            if (glRenderer != null && glRenderer.hasBackground()) {
                scheduleGlRender();
            } else {
                getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
                    @Override
                    public boolean onPreDraw() {
                        getViewTreeObserver().removeOnPreDrawListener(this);
                        updateBackgroundBlur();
                        return true;
                    }
                });
            }
        } else {
            if (finalBitmap == null || finalBitmap.isRecycled()) {
                getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
                    @Override
                    public boolean onPreDraw() {
                        getViewTreeObserver().removeOnPreDrawListener(this);
                        updateBackgroundBlur();
                        return true;
                    }
                });
            }
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        stopRealTimeRefresh();

        if (blurScript != null) {
            try { blurScript.destroy(); } catch (Exception ignored) {}
            blurScript = null;
        }
        if (rs != null) {
            try { rs.destroy(); } catch (Exception ignored) {}
            rs = null;
        }
        recycleBitmap(originalBackground);
        recycleBitmap(finalBitmap);
        originalBackground = null;
        finalBitmap = null;

        if (pressAnimator != null && pressAnimator.isRunning()) pressAnimator.cancel();
        super.onDetachedFromWindow();
    }

    private void startRealTimeRefresh() {
        stopRealTimeRefresh();
        handler.postDelayed(refreshRunnable, realTimeInterval);
    }

    private void stopRealTimeRefresh() {
        handler.removeCallbacks(refreshRunnable);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        setPivotX(w / 2f);
        setPivotY(h / 2f);
        maxDragOffset = Math.min(w, h) / 4f;
        viewRect = new RectF(0, 0, w, h);
        updateCornerPath();

        if (useGl) {
            scheduleGlRender();
        } else {
            computeEdgeDistances();
            needUpdateBlur = true;
            if (!realTime) updateBackgroundBlur();
        }
    }

    // ==================== 绘制（CPU fallback） ====================
    @Override
    protected void onDraw(Canvas canvas) {
        if (useGl) {
            // GL 模式下背景/效果由 TextureView 绘制，onDraw 无需处理玻璃本体
            return;
        }
        super.onDraw(canvas);
        if (cornerPath == null) updateCornerPath();

        canvas.save();
        canvas.clipPath(cornerPath);
        if (finalBitmap != null && !finalBitmap.isRecycled()) {
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setFilterBitmap(true);
            canvas.drawBitmap(finalBitmap, null, new RectF(0, 0, getWidth(), getHeight()), paint);
        } else if (originalBackground != null && !originalBackground.isRecycled()) {
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setFilterBitmap(true);
            canvas.drawBitmap(originalBackground, null, new RectF(0, 0, getWidth(), getHeight()), paint);
        } else {
            canvas.drawColor(0x00FFFFFF);
        }
        canvas.restore();

        if (edgeGlowAlpha > 0.01f && edgeGlowWidth > 0.5f) {
            canvas.save();
            canvas.clipPath(cornerPath);
            Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            glowPaint.setStyle(Paint.Style.STROKE);
            float strokeWidth = edgeGlowWidth * 1.5f;
            glowPaint.setStrokeWidth(strokeWidth);
            int alpha = (int) (edgeGlowAlpha * 255);
            int color = (edgeGlowColor & 0x00FFFFFF) | (alpha << 24);
            glowPaint.setColor(color);
            glowPaint.setMaskFilter(new BlurMaskFilter(edgeGlowWidth * 0.8f, BlurMaskFilter.Blur.NORMAL));
            canvas.drawPath(cornerPath, glowPaint);
            canvas.restore();
        }
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        canvas.save();
        if (cornerPath != null) canvas.clipPath(cornerPath);
        super.dispatchDraw(canvas);
        canvas.restore();
    }

    // ==================== 触摸 / 拖拽 / 光效 ====================
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        boolean needHandle = drag || lightingEffect;
        if (!needHandle) return super.onTouchEvent(event);

        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (resetAnimator != null && resetAnimator.isRunning()) resetAnimator.cancel();
                if (pressAnimator != null && pressAnimator.isRunning()) pressAnimator.cancel();
                startRawX = event.getRawX();
                startRawY = event.getRawY();
                startTransX = getTranslationX();
                startTransY = getTranslationY();
                animatePressScale(1.05f, 200);
                if (lightingEffect) {
                    if (touchPoint == null) touchPoint = new PointF();
                    touchPoint.set(event.getX(), event.getY());
                    startLightingAnimation(true);
                }
                break;
            case MotionEvent.ACTION_MOVE:
                if (pressAnimator != null && pressAnimator.isRunning()) pressAnimator.cancel();
                float rawX = event.getRawX();
                float rawY = event.getRawY();
                float dx = rawX - startRawX;
                float dy = rawY - startRawY;
                float distance = (float) Math.hypot(dx, dy);
                float maxDist = maxDragOffset;
                if (distance > 0.01f) {
                    float k = 0.012f;
                    float factor = 1f / (1f + k * distance);
                    float mappedDist = distance * factor;
                    mappedDist = Math.min(mappedDist, maxDist);
                    float ratio = mappedDist / distance;
                    setTranslationX(startTransX + dx * ratio);
                    setTranslationY(startTransY + dy * ratio);

                    float baseScale = 1.05f;
                    float angle = (float) Math.atan2(dy, dx);
                    float cos = Math.abs((float) Math.cos(angle));
                    float sin = Math.abs((float) Math.sin(angle));
                    float stretchAmount = 0.10f * (distance / maxDist);
                    stretchAmount = Math.min(0.10f, stretchAmount);
                    float stretchX = Math.min(1.30f, baseScale + stretchAmount * cos);
                    float stretchY = Math.min(1.30f, baseScale + stretchAmount * sin);
                    setScaleX(stretchX);
                    setScaleY(stretchY);
                } else {
                    setScaleX(1.05f);
                    setScaleY(1.05f);
                }
                if (lightingEffect && touchPoint != null) {
                    touchPoint.set(event.getX(), event.getY());
                }
                if (!realTime) refreshRefraction();
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (pressAnimator != null && pressAnimator.isRunning()) pressAnimator.cancel();
                startResetAnimation();
                if (lightingEffect) startLightingAnimation(false);
                break;
        }
        return true;
    }

    private void startResetAnimation() {
        if (resetAnimator != null && resetAnimator.isRunning()) resetAnimator.cancel();
        final float startX = getTranslationX();
        final float startY = getTranslationY();
        final float startScaleX = getScaleX();
        final float startScaleY = getScaleY();

        if (Math.abs(startX) < 0.5f && Math.abs(startY) < 0.5f
                && Math.abs(startScaleX - 1f) < 0.01f && Math.abs(startScaleY - 1f) < 0.01f) return;

        resetAnimator = ValueAnimator.ofFloat(0f, 1f);
        resetAnimator.addUpdateListener(animation -> {
            float fraction = animation.getAnimatedFraction();
            float value = new OvershootInterpolator(5f).getInterpolation(fraction);
            setTranslationX(startX * (1 - value));
            setTranslationY(startY * (1 - value));
            setScaleX(1f + (startScaleX - 1f) * (1 - value));
            setScaleY(1f + (startScaleY - 1f) * (1 - value));
            if (!realTime) refreshRefraction();
        });
        resetAnimator.setDuration(550);
        resetAnimator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                setTranslationX(0);
                setTranslationY(0);
                setScaleX(1f);
                setScaleY(1f);
            }
        });
        resetAnimator.start();
    }

    private void animatePressScale(float targetScale, int duration) {
        if (pressAnimator != null && pressAnimator.isRunning()) pressAnimator.cancel();
        final float startX = getScaleX();
        if (Math.abs(startX - targetScale) < 0.001f) return;
        pressAnimator = ValueAnimator.ofFloat(0f, 1f);
        pressAnimator.addUpdateListener(animation -> {
            float fraction = animation.getAnimatedFraction();
            fraction = new DecelerateInterpolator().getInterpolation(fraction);
            float currentScale = startX + (targetScale - startX) * fraction;
            setScaleX(currentScale);
            setScaleY(currentScale);
        });
        pressAnimator.setDuration(duration);
        pressAnimator.start();
    }

    private void startLightingAnimation(boolean fadeIn) {
        if (lightingAnimator != null && lightingAnimator.isRunning()) lightingAnimator.cancel();
        float from = lightingAlpha;
        float to = fadeIn ? 1f : 0f;
        if (Math.abs(from - to) < 0.01f) return;
        lightingAnimator = ValueAnimator.ofFloat(from, to);
        lightingAnimator.setDuration(fadeIn ? 200 : 250);
        lightingAnimator.setInterpolator(fadeIn ? new DecelerateInterpolator() : new AccelerateInterpolator());
        lightingAnimator.addUpdateListener(animation -> {
            lightingAlpha = (float) animation.getAnimatedValue();
            if (!realTime) refreshRefraction();
        });
        lightingAnimator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (!fadeIn) lightingAlpha = 0f;
            }
        });
        lightingAnimator.start();
    }

    // ==================== 背景捕获 ====================
    private Bitmap captureBackground() {
        View rootView = getRootView();
        if (rootView == null) return null;

        float scaleX = getScaleX();
        float scaleY = getScaleY();
        int visualWidth = Math.round(getWidth() * scaleX);
        int visualHeight = Math.round(getHeight() * scaleY);
        if (visualWidth <= 0 || visualHeight <= 0) return null;

        int[] location = new int[2];
        getLocationOnScreen(location);
        int left = location[0];
        int top = location[1];

        ViewGroup parent = (ViewGroup) getParent();
        int oldSelfVisibility = getVisibility();
        setVisibility(View.INVISIBLE);

        List<View> upperSiblings = new ArrayList<>();
        List<Integer> originalVisibilities = new ArrayList<>();
        if (parent != null) {
            int childIndex = parent.indexOfChild(this);
            int childCount = parent.getChildCount();
            for (int i = childIndex + 1; i < childCount; i++) {
                View sibling = parent.getChildAt(i);
                if (sibling.getVisibility() != View.GONE) {
                    upperSiblings.add(sibling);
                    originalVisibilities.add(sibling.getVisibility());
                    sibling.setVisibility(View.INVISIBLE);
                }
            }
        }

        Bitmap bitmap = Bitmap.createBitmap(visualWidth, visualHeight, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.translate(-left, -top);
        rootView.draw(canvas);

        setVisibility(oldSelfVisibility);
        for (int i = 0; i < upperSiblings.size(); i++) {
            upperSiblings.get(i).setVisibility(originalVisibilities.get(i));
        }

        if (blurSize > 0) {
            int newW = Math.max(1, Math.round(visualWidth * 0.65f));
            int newH = Math.max(1, Math.round(visualHeight * 0.65f));
            Bitmap scaled = Bitmap.createScaledBitmap(bitmap, newW, newH, true);
            bitmap.recycle();
            return scaled;
        }
        return bitmap;
    }

    /** 触发一次背景刷新（两种模式适配） */
    public void updateBackgroundBlur() {
        if (getWidth() == 0 || getHeight() == 0) return;
        try {
            Bitmap background = captureBackground();
            if (background == null) return;

            if (useGl && glRenderer != null) {
                glRenderer.setBackground(background);
                background.recycle();
                needUpdateBlur = false;
                scheduleGlRender();
            } else {
                if (originalBackground != null && !originalBackground.isRecycled())
                    originalBackground.recycle();
                originalBackground = background.copy(background.getConfig(), true);
                background.recycle();
                updateFinalBitmap();
                needUpdateBlur = false;
                invalidate();
            }
        } catch (Exception e) {
            Log.w(TAG, "updateBackgroundBlur failed", e);
            originalBackground = null;
            if (!useGl) invalidate();
        }
    }

    private void scheduleGlRender() {
        if (glRenderer != null) glRenderer.requestRender();
    }

    // ==================== CPU 效果合成 ====================
    private void applyNoise(int[] pixels, int w, int h, float intensity) {
        if (intensity <= 0) return;
        float effective = intensity * 0.4f;
        float lowFreq = intensity * 0.15f;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int idx = y * w + x;
                int src = pixels[idx];
                int a = (src >> 24) & 0xFF;
                int r = (src >> 16) & 0xFF;
                int g = (src >> 8) & 0xFF;
                int b = src & 0xFF;

                int seed = (x * 0x9e3779b9 + y * 0x85ebca6b) ^ 0x12345678;
                seed ^= (seed << 13);
                seed ^= (seed >>> 17);
                seed ^= (seed << 5);
                float highNoise = ((seed & 0xffff) / 65535f - 0.5f) * 2 * effective;

                int seed2 = (x / 4 * 0x9e3779b9 + y / 4 * 0x85ebca6b) ^ 0x87654321;
                seed2 ^= (seed2 << 13);
                seed2 ^= (seed2 >>> 17);
                seed2 ^= (seed2 << 5);
                float lowNoise = ((seed2 & 0xffff) / 65535f - 0.5f) * 2 * lowFreq;

                float factor = 1f + highNoise + lowNoise;
                r = Math.min(255, Math.max(0, (int) (r * factor)));
                g = Math.min(255, Math.max(0, (int) (g * factor)));
                b = Math.min(255, Math.max(0, (int) (b * factor)));
                pixels[idx] = (a << 24) | (r << 16) | (g << 8) | b;
            }
        }
    }

    private void updateFinalBitmap() {
        if (originalBackground == null || originalBackground.isRecycled()) return;

        int w = originalBackground.getWidth();
        int h = originalBackground.getHeight();
        int cw = getWidth();
        int ch = getHeight();
        boolean useHighPrecision = (blurSize == 0);
        float scaleX = (float) cw / w;
        float scaleY = (float) ch / h;

        if (!edgeDistancesValid || edgeDistances == null || edgeDistances.length != cw * ch) {
            computeEdgeDistances();
        }

        int[] srcPixels = new int[w * h];
        originalBackground.getPixels(srcPixels, 0, w, 0, 0, w, h);
        int[] dispersedPixels = new int[w * h];

        if (lightingEffect && touchPoint != null && lightingAlpha > 0.01f) {
            float cx = touchPoint.x / scaleX;
            float cy = touchPoint.y / scaleY;
            float radius = lightingWidth / Math.min(scaleX, scaleY);
            int centerColor = lightingColor;
            int centerR = (centerColor >> 16) & 0xFF;
            int centerG = (centerColor >> 8) & 0xFF;
            int centerB = centerColor & 0xFF;
            float power = 1.2f;
            for (int y = 0; y < h; y++) {
                float dy = y - cy;
                for (int x = 0; x < w; x++) {
                    float dx = x - cx;
                    float dist = (float) Math.hypot(dx, dy);
                    if (dist < radius) {
                        float t = dist / radius;
                        float intensity = (float) (Math.pow(1 - t, power) * lightingAlpha);
                        if (intensity > 0) {
                            int idx = y * w + x;
                            int src = srcPixels[idx];
                            int r = (src >> 16) & 0xFF;
                            int g = (src >> 8) & 0xFF;
                            int b = src & 0xFF;
                            int a = (src >> 24) & 0xFF;
                            r = (int) (r * (1 - intensity) + centerR * intensity);
                            g = (int) (g * (1 - intensity) + centerG * intensity);
                            b = (int) (b * (1 - intensity) + centerB * intensity);
                            srcPixels[idx] = (a << 24) | (r << 16) | (g << 8) | b;
                        }
                    }
                }
            }
        }

        float centerX = w / 2f;
        float centerY = h / 2f;
        for (int y = 0; y < h; y++) {
            float dy = y - centerY;
            for (int x = 0; x < w; x++) {
                float dx = x - centerX;
                float len = (float) Math.hypot(dx, dy);
                if (len < 0.1f) len = 0.1f;
                float nx = dx / len;
                float ny = dy / len;
                float inX = -nx;
                float inY = -ny;

                float realX = x * scaleX;
                float realY = y * scaleY;
                if (realX < 0 || realX >= cw || realY < 0 || realY >= ch) {
                    dispersedPixels[y * w + x] = srcPixels[y * w + x];
                    continue;
                }
                float distance = sampleDistance(realX, realY, cw, ch);
                float refractIntensity = intensityFactor(distance, refractionWidth);
                float dispersIntensity = intensityFactor(distance, dispersionWidth);

                int refractedPixel = srcPixels[y * w + x];
                float refractX = x;
                float refractY = y;
                if (refractIntensity > 0) {
                    float offset = refractionSize * refractIntensity / scaleX;
                    if (Math.abs(offset) > 0.01f) {
                        float sampleX = x + inX * offset;
                        float sampleY = y + inY * offset;
                        sampleX = Math.min(Math.max(sampleX, 0), w - 1);
                        sampleY = Math.min(Math.max(sampleY, 0), h - 1);
                        refractX = sampleX;
                        refractY = sampleY;
                        if (useHighPrecision) {
                            refractedPixel = bilinearSample(srcPixels, w, h, sampleX, sampleY);
                        } else {
                            int sx = Math.min(Math.max((int) (sampleX + 0.5f), 0), w - 1);
                            int sy = Math.min(Math.max((int) (sampleY + 0.5f), 0), h - 1);
                            refractedPixel = srcPixels[sy * w + sx];
                        }
                    }
                }

                int finalPixel;
                if (dispersIntensity <= 0) {
                    finalPixel = refractedPixel;
                } else {
                    float offset = dispersionSize * dispersIntensity / scaleX;
                    if (Math.abs(offset) <= 0.01f) {
                        finalPixel = refractedPixel;
                    } else if (useHighPrecision) {
                        float rx = Math.min(Math.max(refractX + offset, 0), w - 1);
                        float gx = Math.min(Math.max(refractX + offset * 0.4f, 0), w - 1);
                        float bx = Math.min(Math.max(refractX - offset * 0.6f, 0), w - 1);
                        int rPixel = bilinearSample(srcPixels, w, h, rx, refractY);
                        int gPixel = bilinearSample(srcPixels, w, h, gx, refractY);
                        int bPixel = bilinearSample(srcPixels, w, h, bx, refractY);
                        int r = (rPixel >> 16) & 0xFF;
                        int g = (gPixel >> 8) & 0xFF;
                        int b = bPixel & 0xFF;
                        int a = (refractedPixel >> 24) & 0xFF;
                        finalPixel = (a << 24) | (r << 16) | (g << 8) | b;
                    } else {
                        int rx = Math.min(Math.max((int) (refractX + offset + 0.5f), 0), w - 1);
                        int gx = Math.min(Math.max((int) (refractX + offset * 0.4f + 0.5f), 0), w - 1);
                        int bx = Math.min(Math.max((int) (refractX - offset * 0.6f + 0.5f), 0), w - 1);
                        int ry = Math.min(Math.max((int) (refractY + 0.5f), 0), h - 1);
                        int rPixel = srcPixels[ry * w + rx];
                        int gPixel = srcPixels[ry * w + gx];
                        int bPixel = srcPixels[ry * w + bx];
                        int r = (rPixel >> 16) & 0xFF;
                        int g = (gPixel >> 8) & 0xFF;
                        int b = bPixel & 0xFF;
                        int a = (refractedPixel >> 24) & 0xFF;
                        finalPixel = (a << 24) | (r << 16) | (g << 8) | b;
                    }
                }
                dispersedPixels[y * w + x] = finalPixel;
            }
        }

        Bitmap dispersedBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        dispersedBitmap.setPixels(dispersedPixels, 0, w, 0, 0, w, h);
        Bitmap blurredBitmap = dispersedBitmap;
        if (blurSize > 0 && rs != null && blurScript != null) {
            try {
                float scale = 0.5f;
                int bw = (int) (w * scale);
                int bh = (int) (h * scale);
                Bitmap scaled = Bitmap.createScaledBitmap(dispersedBitmap, bw, bh, true);
                Bitmap output = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
                Allocation in = Allocation.createFromBitmap(rs, scaled);
                Allocation out = Allocation.createFromBitmap(rs, output);
                float radius = Math.min(blurSize * scale, 25f);
                blurScript.setRadius(radius);
                blurScript.setInput(in);
                blurScript.forEach(out);
                out.copyTo(output);
                blurredBitmap = Bitmap.createScaledBitmap(output, w, h, true);
                scaled.recycle();
                output.recycle();
            } catch (Exception e) {
                blurredBitmap = dispersedBitmap;
            }
        }

        int[] blurredPixels = new int[w * h];
        blurredBitmap.getPixels(blurredPixels, 0, w, 0, 0, w, h);
        int[] dstPixels = new int[w * h];
        float toneIntensity = (float) (bgColor >> 24 & 0xFF) / 255f;
        if (toneIntensity > 0) {
            int toneR = (bgColor >> 16) & 0xFF;
            int toneG = (bgColor >> 8) & 0xFF;
            int toneB = bgColor & 0xFF;
            for (int i = 0; i < w * h; i++) {
                int a = (blurredPixels[i] >> 24) & 0xFF;
                int r = (int) (((blurredPixels[i] >> 16) & 0xFF) * (1 - toneIntensity) + toneR * toneIntensity);
                int g = (int) (((blurredPixels[i] >> 8) & 0xFF) * (1 - toneIntensity) + toneG * toneIntensity);
                int b = (int) ((blurredPixels[i] & 0xFF) * (1 - toneIntensity) + toneB * toneIntensity);
                dstPixels[i] = (a << 24) | (r << 16) | (g << 8) | b;
            }
        } else {
            dstPixels = blurredPixels;
        }

        if (blurredBitmap != dispersedBitmap) {
            dispersedBitmap.recycle();
            blurredBitmap.recycle();
        } else {
            dispersedBitmap.recycle();
        }

        applyNoise(dstPixels, w, h, frostedIntensity);

        Bitmap newBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        newBitmap.setPixels(dstPixels, 0, w, 0, 0, w, h);
        recycleBitmap(finalBitmap);
        finalBitmap = newBitmap;
    }

    // ==================== CPU 辅助 ====================
    private int bilinearSample(int[] pixels, int w, int h, float x, float y) {
        int x0 = (int) x;
        int y0 = (int) y;
        int x1 = Math.min(x0 + 1, w - 1);
        int y1 = Math.min(y0 + 1, h - 1);
        float fx = x - x0, fy = y - y0;
        int p00 = pixels[y0 * w + x0];
        int p10 = pixels[y0 * w + x1];
        int p01 = pixels[y1 * w + x0];
        int p11 = pixels[y1 * w + x1];

        int a = (int) (((p00 >> 24) & 0xFF) * (1 - fx) * (1 - fy) + ((p10 >> 24) & 0xFF) * fx * (1 - fy)
                + ((p01 >> 24) & 0xFF) * (1 - fx) * fy + ((p11 >> 24) & 0xFF) * fx * fy);
        int r = (int) (((p00 >> 16) & 0xFF) * (1 - fx) * (1 - fy) + ((p10 >> 16) & 0xFF) * fx * (1 - fy)
                + ((p01 >> 16) & 0xFF) * (1 - fx) * fy + ((p11 >> 16) & 0xFF) * fx * fy);
        int g = (int) (((p00 >> 8) & 0xFF) * (1 - fx) * (1 - fy) + ((p10 >> 8) & 0xFF) * fx * (1 - fy)
                + ((p01 >> 8) & 0xFF) * (1 - fx) * fy + ((p11 >> 8) & 0xFF) * fx * fy);
        int b = (int) ((p00 & 0xFF) * (1 - fx) * (1 - fy) + (p10 & 0xFF) * fx * (1 - fy)
                + (p01 & 0xFF) * (1 - fx) * fy + (p11 & 0xFF) * fx * fy);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private float sampleDistance(float x, float y, int w, int h) {
        int x0 = (int) x;
        int y0 = (int) y;
        int x1 = Math.min(x0 + 1, w - 1);
        int y1 = Math.min(y0 + 1, h - 1);
        float fx = x - x0, fy = y - y0;
        float d00 = edgeDistances[y0 * w + x0];
        float d10 = edgeDistances[y0 * w + x1];
        float d01 = edgeDistances[y1 * w + x0];
        float d11 = edgeDistances[y1 * w + x1];
        return d00 * (1 - fx) * (1 - fy) + d10 * fx * (1 - fy) + d01 * (1 - fx) * fy + d11 * fx * fy;
    }

    private void updateCornerPath() {
        if (viewRect == null) return;
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        float r = Math.min(cornerRadius, Math.min(w, h) / 2f);
        if (r <= 0.5f) {
            cornerPath = new Path();
            cornerPath.addRect(viewRect, Path.Direction.CW);
            return;
        }
        cornerPath = useSquircle ? buildSquirclePath(r) : buildBezierPath(r);
    }

    private Path buildSquirclePath(float r) {
        final float n = squircleN;
        final float exp = 2f / n;
        final int SEG = 16;
        float L = viewRect.left, T = viewRect.top, R = viewRect.right, B = viewRect.bottom;
        Path p = new Path();
        p.moveTo(L + r, T);
        p.lineTo(R - r, T);
        for (int i = 1; i <= SEG; i++) {
            float t = (float) (i * Math.PI / 2 / SEG);
            float s = Math.max(0f, (float) Math.sin(t));
            float c = Math.max(0f, (float) Math.cos(t));
            float cx = R - r + r * (float) Math.pow(s, exp);
            float cy = T + r - r * (float) Math.pow(c, exp);
            if (!Float.isNaN(cx) && !Float.isNaN(cy)) p.lineTo(cx, cy);
        }
        p.lineTo(R, B - r);
        for (int i = 1; i <= SEG; i++) {
            float t = (float) (i * Math.PI / 2 / SEG);
            float s = Math.max(0f, (float) Math.sin(t));
            float c = Math.max(0f, (float) Math.cos(t));
            float cx = R - r + r * (float) Math.pow(c, exp);
            float cy = B - r + r * (float) Math.pow(s, exp);
            if (!Float.isNaN(cx) && !Float.isNaN(cy)) p.lineTo(cx, cy);
        }
        p.lineTo(L + r, B);
        for (int i = 1; i <= SEG; i++) {
            float t = (float) (i * Math.PI / 2 / SEG);
            float s = Math.max(0f, (float) Math.sin(t));
            float c = Math.max(0f, (float) Math.cos(t));
            float cx = L + r - r * (float) Math.pow(s, exp);
            float cy = B - r + r * (float) Math.pow(c, exp);
            if (!Float.isNaN(cx) && !Float.isNaN(cy)) p.lineTo(cx, cy);
        }
        p.lineTo(L, T + r);
        for (int i = 1; i <= SEG; i++) {
            float t = (float) (i * Math.PI / 2 / SEG);
            float s = Math.max(0f, (float) Math.sin(t));
            float c = Math.max(0f, (float) Math.cos(t));
            float cx = L + r - r * (float) Math.pow(c, exp);
            float cy = T + r - r * (float) Math.pow(s, exp);
            if (!Float.isNaN(cx) && !Float.isNaN(cy)) p.lineTo(cx, cy);
        }
        p.close();
        return p;
    }

    private Path buildBezierPath(float r) {
        float control = r * 0.55228475f;
        float L = viewRect.left, T = viewRect.top, R = viewRect.right, B = viewRect.bottom;
        Path p = new Path();
        p.moveTo(L + r, T);
        p.cubicTo(L + r - control, T, L, T + r - control, L, T + r);
        p.lineTo(L, B - r);
        p.cubicTo(L, B - r + control, L + r - control, B, L + r, B);
        p.lineTo(R - r, B);
        p.cubicTo(R - r + control, B, R, B - r + control, R, B - r);
        p.lineTo(R, T + r);
        p.cubicTo(R, T + r - control, R - r + control, T, R - r, T);
        p.close();
        return p;
    }

    private void computeEdgeDistances() {
        int w = getWidth();
        int h = getHeight();
        if (w == 0 || h == 0) return;
        float halfW = w / 2f, halfH = h / 2f;
        float r = Math.min(cornerRadius, Math.min(w, h) / 2f);
        if (r < 1f) r = 1f;
        final boolean isSquircle = useSquircle;
        final float n = isSquircle ? squircleN : 2f;
        final float invN = 1f / n;
        final float innerW = halfW - r, innerH = halfH - r;
        edgeDistances = new float[w * h];
        for (int y = 0; y < h; y++) {
            float py = Math.abs(y - halfH);
            float dy = py - innerH;
            for (int x = 0; x < w; x++) {
                float px = Math.abs(x - halfW);
                float dx = px - innerW;
                float mx = dx > 0f ? dx : 0f;
                float my = dy > 0f ? dy : 0f;
                float outside;
                if (mx > 0f && my > 0f) {
                    if (isSquircle) {
                        outside = (float) Math.pow(Math.pow(mx, n) + Math.pow(my, n), invN);
                    } else {
                        outside = (float) Math.hypot(mx, my);
                    }
                } else {
                    outside = mx + my;
                }
                float inside = Math.min(Math.max(dx, dy), 0f);
                float sdf = outside + inside - r;
                float dist = -sdf;
                if (dist < 0f) dist = 0f;
                edgeDistances[y * w + x] = dist;
            }
        }
        edgeDistancesValid = true;
    }

    private float intensityFactor(float distance, float width) {
        if (width <= 0) return 0;
        if (distance >= width) return 0;
        float t = distance / width;
        float u = 1f - t;
        return u * u * u;
    }

    // ==================== 公开 API ====================
    public void setCornerRadius(float radiusPx) {
        this.cornerRadius = radiusPx;
        updateCornerPath();
        if (useGl) {
            scheduleGlRender();
        } else {
            computeEdgeDistances();
            updateFinalBitmap();
            invalidate();
        }
        requestLayout();
    }

    public void setBlurSize(float size) {
        this.blurSize = Math.max(0f, Math.min(25f, size));
        needUpdateBlur = true;
        updateBackgroundBlur();
    }

    public void setBgColor(int color) {
        this.bgColor = color;
        glassPaint.setColor(color);
        if (useGl) scheduleGlRender();
        else { updateFinalBitmap(); invalidate(); }
    }

    public void setRefractionSize(float sizePx) {
        this.refractionSize = sizePx;
        if (useGl) scheduleGlRender();
        else { updateFinalBitmap(); invalidate(); }
    }

    public void setRefractionWidth(float widthPx) {
        this.refractionWidth = Math.max(1f, widthPx);
        if (useGl) scheduleGlRender();
        else { updateFinalBitmap(); invalidate(); }
    }

    public void setDispersionSize(float sizePx) {
        this.dispersionSize = sizePx;
        if (useGl) scheduleGlRender();
        else { updateFinalBitmap(); invalidate(); }
    }

    public void setDispersionWidth(float widthPx) {
        this.dispersionWidth = Math.max(1f, widthPx);
        if (useGl) scheduleGlRender();
        else { updateFinalBitmap(); invalidate(); }
    }

    public void setRealTime(boolean realTime) {
        if (this.realTime == realTime) return;
        this.realTime = realTime;
        if (realTime && getWidth() > 0 && getHeight() > 0 && getWindowToken() != null) {
            startRealTimeRefresh();
            if (needUpdateBlur) refreshRefraction();
        } else {
            stopRealTimeRefresh();
            if (needUpdateBlur) refreshRefraction();
        }
    }

    public boolean isRealTime() { return realTime; }

    public void setLightingEffect(boolean enable) {
        if (this.lightingEffect == enable) return;
        this.lightingEffect = enable;
        if (!enable) {
            touchPoint = null;
            lightingAlpha = 0f;
            if (lightingAnimator != null) lightingAnimator.cancel();
        }
        if (!realTime) refreshRefraction();
        else if (useGl) scheduleGlRender();
        else invalidate();
    }

    public void setLightingColor(int color) {
        if (this.lightingColor == color) return;
        this.lightingColor = color;
        if (lightingEffect && touchPoint != null && lightingAlpha > 0) {
            if (!realTime) refreshRefraction();
            else if (useGl) scheduleGlRender();
            else invalidate();
        }
    }

    public void setLightingWidth(float widthPx) {
        if (this.lightingWidth == widthPx) return;
        this.lightingWidth = widthPx;
        if (lightingEffect && touchPoint != null && lightingAlpha > 0) {
            if (!realTime) refreshRefraction();
            else if (useGl) scheduleGlRender();
            else invalidate();
        }
    }

    public void setDrag(boolean drag) { this.drag = drag; }

    public void setFrostedIntensity(float intensity) {
        this.frostedIntensity = Math.max(0f, Math.min(1f, intensity));
        if (useGl) scheduleGlRender();
        else { updateFinalBitmap(); invalidate(); }
    }

    public void setEdgeGlowColor(int color) {
        this.edgeGlowColor = color;
        if (useGl) scheduleGlRender();
        else invalidate();
    }

    public void setEdgeGlowWidth(float widthPx) {
        this.edgeGlowWidth = Math.max(0, widthPx);
        if (useGl) scheduleGlRender();
        else invalidate();
    }

    public void setEdgeGlowAlpha(float alpha) {
        this.edgeGlowAlpha = Math.max(0, Math.min(1, alpha));
        if (useGl) scheduleGlRender();
        else invalidate();
    }

    public void setUseSquircle(boolean use) {
        if (this.useSquircle == use) return;
        this.useSquircle = use;
        updateCornerPath();
        if (useGl) {
            scheduleGlRender();
        } else {
            computeEdgeDistances();
            updateFinalBitmap();
            invalidate();
        }
    }

    public boolean isUseSquircle() { return useSquircle; }

    public void setSquircleN(float n) {
        n = Math.max(2f, Math.min(8f, n));
        if (Math.abs(this.squircleN - n) < 0.001f) return;
        this.squircleN = n;
        if (useSquircle) {
            updateCornerPath();
            if (useGl) {
                scheduleGlRender();
            } else {
                computeEdgeDistances();
                updateFinalBitmap();
                invalidate();
            }
        }
    }

    public float getSquircleN() { return squircleN; }
    public int getBgColor() { return bgColor; }

    public void refreshRefraction() {
        needUpdateBlur = true;
        updateBackgroundBlur();
        if (!useGl) invalidate();
    }

    private float dpToPx(float dp) {
        return dp * getResources().getDisplayMetrics().density;
    }

    private static void recycleBitmap(Bitmap b) {
        if (b != null && !b.isRecycled()) b.recycle();
    }

    // ======================================================================
    // ====================  OpenGL Renderer  ===============================
    // ======================================================================
    private class GlRenderer implements TextureView.SurfaceTextureListener {

        private final FloatBuffer vertexBuffer;

        // EGL
        private android.opengl.EGLDisplay eglDisplay = android.opengl.EGL14.EGL_NO_DISPLAY;
        private android.opengl.EGLContext eglContext = android.opengl.EGL14.EGL_NO_CONTEXT;
        private android.opengl.EGLSurface eglSurface = android.opengl.EGL14.EGL_NO_SURFACE;

        private boolean glReady = false;

        // 纹理 / FBO
        private int bgTexture = 0;
        private int texA = 0, texB = 0;
        private int fboA = 0, fboB = 0;
        private int fw = 0, fh = 0;
        private int halfW = 0, halfH = 0;

        // Program 句柄
        private int progRender = 0;
        private int progBlur = 0;
        private int progFinal = 0;

        private boolean renderScheduled = false;

        GlRenderer() {
            ByteBuffer bb = ByteBuffer.allocateDirect(8 * 4);
            bb.order(ByteOrder.nativeOrder());
            vertexBuffer = bb.asFloatBuffer();
            vertexBuffer.put(new float[]{
                    -1f, -1f,
                     1f, -1f,
                    -1f,  1f,
                     1f,  1f
            });
            vertexBuffer.position(0);
        }

        // ---------------- SurfaceTextureListener ----------------
        @Override
        public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
            initEgl(surface);
            if (eglDisplay == android.opengl.EGL14.EGL_NO_DISPLAY) return;
            if (initGlPrograms()) {
                glReady = true;
                if (glViewHasNoBackground()) updateBackgroundBlur();
                renderFrame();
            }
        }

        private boolean glViewHasNoBackground() {
            return bgTexture == 0;
        }

        @Override
        public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {}

        @Override
        public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
            releaseGl();
            releaseEgl();
            glReady = false;
            return true;
        }

        @Override
        public void onSurfaceTextureUpdated(SurfaceTexture surface) {}

        // ---------------- EGL ----------------
        private void initEgl(SurfaceTexture surface) {
            try {
                eglDisplay = android.opengl.EGL14.eglGetDisplay(android.opengl.EGL14.EGL_DEFAULT_DISPLAY);
                int[] version = new int[2];
                if (!android.opengl.EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                    eglDisplay = android.opengl.EGL14.EGL_NO_DISPLAY;
                    return;
                }
                int[] configAttribs = {
                        android.opengl.EGL14.EGL_RED_SIZE, 8,
                        android.opengl.EGL14.EGL_GREEN_SIZE, 8,
                        android.opengl.EGL14.EGL_BLUE_SIZE, 8,
                        android.opengl.EGL14.EGL_ALPHA_SIZE, 8,
                        android.opengl.EGL14.EGL_RENDERABLE_TYPE, android.opengl.EGL14.EGL_OPENGL_ES2_BIT,
                        android.opengl.EGL14.EGL_NONE
                };
                android.opengl.EGLConfig[] configs = new android.opengl.EGLConfig[1];
                int[] numConfigs = new int[1];
                if (!android.opengl.EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0)
                        || numConfigs[0] == 0) {
                    eglDisplay = android.opengl.EGL14.EGL_NO_DISPLAY;
                    return;
                }
                int[] contextAttribs = {
                        android.opengl.EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
                        android.opengl.EGL14.EGL_NONE
                };
                eglContext = android.opengl.EGL14.eglCreateContext(
                        eglDisplay, configs[0], android.opengl.EGL14.EGL_NO_CONTEXT, contextAttribs, 0);
                if (eglContext == android.opengl.EGL14.EGL_NO_CONTEXT) {
                    contextAttribs[1] = 2;
                    eglContext = android.opengl.EGL14.eglCreateContext(
                            eglDisplay, configs[0], android.opengl.EGL14.EGL_NO_CONTEXT, contextAttribs, 0);
                }
                if (eglContext == android.opengl.EGL14.EGL_NO_CONTEXT) {
                    eglDisplay = android.opengl.EGL14.EGL_NO_DISPLAY;
                    return;
                }
                int[] surfaceAttribs = {android.opengl.EGL14.EGL_NONE};
                eglSurface = android.opengl.EGL14.eglCreateWindowSurface(
                        eglDisplay, configs[0], surface, surfaceAttribs, 0);
                if (eglSurface == android.opengl.EGL14.EGL_NO_SURFACE) {
                    eglDisplay = android.opengl.EGL14.EGL_NO_DISPLAY;
                    return;
                }
                if (!android.opengl.EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                    eglDisplay = android.opengl.EGL14.EGL_NO_DISPLAY;
                }
            } catch (Throwable t) {
                Log.w(TAG, "initEgl failed", t);
                eglDisplay = android.opengl.EGL14.EGL_NO_DISPLAY;
            }
        }

        private void releaseEgl() {
            if (eglDisplay != android.opengl.EGL14.EGL_NO_DISPLAY) {
                android.opengl.EGL14.eglMakeCurrent(eglDisplay,
                        android.opengl.EGL14.EGL_NO_SURFACE,
                        android.opengl.EGL14.EGL_NO_SURFACE,
                        android.opengl.EGL14.EGL_NO_CONTEXT);
                if (eglSurface != android.opengl.EGL14.EGL_NO_SURFACE) {
                    android.opengl.EGL14.eglDestroySurface(eglDisplay, eglSurface);
                }
                if (eglContext != android.opengl.EGL14.EGL_NO_CONTEXT) {
                    android.opengl.EGL14.eglDestroyContext(eglDisplay, eglContext);
                }
                android.opengl.EGL14.eglTerminate(eglDisplay);
            }
            eglDisplay = android.opengl.EGL14.EGL_NO_DISPLAY;
            eglContext = android.opengl.EGL14.EGL_NO_CONTEXT;
            eglSurface = android.opengl.EGL14.EGL_NO_SURFACE;
        }

        // ---------------- 纹理 / FBO ----------------
        private void setBackground(Bitmap bitmap) {
            if (!glReady) return;
            makeCurrent();
            ensureFboSize(bitmap.getWidth(), bitmap.getHeight());
            if (bgTexture == 0) {
                int[] tex = new int[1];
                GLES20.glGenTextures(1, tex, 0);
                bgTexture = tex[0];
            }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bgTexture);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0);
        }

        private boolean hasBackground() { return bgTexture != 0; }

        private void ensureFboSize(int w, int h) {
            if (w == fw && h == fh && fboA != 0 && fboB != 0) return;
            releaseFbos();
            fw = w; fh = h;
            halfW = Math.max(1, w / 2);
            halfH = Math.max(1, h / 2);

            texA = createTexture(fw, fh);
            fboA = createFbo(texA);

            texB = createTexture(halfW, halfH);
            fboB = createFbo(texB);
        }

        private int createTexture(int w, int h) {
            int[] tex = new int[1];
            GLES20.glGenTextures(1, tex, 0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0]);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            return tex[0];
        }

        private int createFbo(int tex) {
            int[] fbo = new int[1];
            GLES20.glGenFramebuffers(1, fbo, 0);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0]);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D, tex, 0);
            int status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
            if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                Log.w(TAG, "FBO incomplete: 0x" + Integer.toHexString(status));
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            return fbo[0];
        }

        private void releaseFbos() {
            if (texA != 0) { GLES20.glDeleteTextures(1, new int[]{texA}, 0); texA = 0; }
            if (fboA != 0) { GLES20.glDeleteFramebuffers(1, new int[]{fboA}, 0); fboA = 0; }
            if (texB != 0) { GLES20.glDeleteTextures(1, new int[]{texB}, 0); texB = 0; }
            if (fboB != 0) { GLES20.glDeleteFramebuffers(1, new int[]{fboB}, 0); fboB = 0; }
            if (texC != 0) { GLES20.glDeleteTextures(1, new int[]{texC}, 0); texC = 0; }
            if (fboC != 0) { GLES20.glDeleteFramebuffers(1, new int[]{fboC}, 0); fboC = 0; }
            fw = fh = halfW = halfH = cw = ch = 0;
        }

        private void releaseGl() {
            if (bgTexture != 0) { GLES20.glDeleteTextures(1, new int[]{bgTexture}, 0); bgTexture = 0; }
            releaseFbos();
            if (progRender != 0) { GLES20.glDeleteProgram(progRender); progRender = 0; }
            if (progBlur   != 0) { GLES20.glDeleteProgram(progBlur);   progBlur   = 0; }
            if (progFinal  != 0) { GLES20.glDeleteProgram(progFinal);  progFinal  = 0; }
        }

        private void ensureTexC() {
            if (texC != 0 && cw == halfW && ch == halfH) return;
            if (texC != 0) { GLES20.glDeleteTextures(1, new int[]{texC}, 0); texC = 0; }
            if (fboC != 0) { GLES20.glDeleteFramebuffers(1, new int[]{fboC}, 0); fboC = 0; }
            if (halfW <= 0 || halfH <= 0) return;
            texC = createTexture(halfW, halfH);
            fboC = createFbo(texC);
            cw = halfW;
            ch = halfH;
        }

        // ---------------- Program ----------------
        private boolean initGlPrograms() {
            try {
                int vs = compileShader(GLES20.GL_VERTEX_SHADER, VS);
                if (vs == 0) return false;
                int fsR = compileShader(GLES20.GL_FRAGMENT_SHADER, FS_RENDER);
                int fsB = compileShader(GLES20.GL_FRAGMENT_SHADER, FS_BLUR);
                int fsF = compileShader(GLES20.GL_FRAGMENT_SHADER, FS_FINAL);
                if (fsR == 0 || fsB == 0 || fsF == 0) return false;
                progRender = linkProgram(vs, fsR);
                progBlur   = linkProgram(vs, fsB);
                progFinal  = linkProgram(vs, fsF);
                GLES20.glDeleteShader(vs);
                GLES20.glDeleteShader(fsR);
                GLES20.glDeleteShader(fsB);
                GLES20.glDeleteShader(fsF);
                return progRender != 0 && progBlur != 0 && progFinal != 0;
            } catch (Throwable t) {
                Log.w(TAG, "initGlPrograms failed", t);
                return false;
            }
        }

        private int compileShader(int type, String src) {
            int s = GLES20.glCreateShader(type);
            if (s == 0) return 0;
            GLES20.glShaderSource(s, src);
            GLES20.glCompileShader(s);
            int[] ok = new int[1];
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
            if (ok[0] == 0) {
                Log.e(TAG, "Shader compile failed: " + GLES20.glGetShaderInfoLog(s));
                GLES20.glDeleteShader(s);
                return 0;
            }
            return s;
        }

        private int linkProgram(int vs, int fs) {
            int p = GLES20.glCreateProgram();
            if (p == 0) return 0;
            GLES20.glAttachShader(p, vs);
            GLES20.glAttachShader(p, fs);
            GLES20.glLinkProgram(p);
            int[] ok = new int[1];
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
            if (ok[0] == 0) {
                Log.e(TAG, "Program link failed: " + GLES20.glGetProgramInfoLog(p));
                GLES20.glDeleteProgram(p);
                return 0;
            }
            return p;
        }

        // ---------------- 绘制 ----------------
        private void drawQuad(int aPosLoc) {
            if (aPosLoc < 0) return;
            vertexBuffer.position(0);
            GLES20.glEnableVertexAttribArray(aPosLoc);
            GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 8, vertexBuffer);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(aPosLoc);
        }

        private void makeCurrent() {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext);
            }
        }

        void requestRender() {
            if (!glReady) return;
            if (renderScheduled) return;
            renderScheduled = true;
            glTextureView.postOnAnimation(new Runnable() {
                @Override
                public void run() {
                    renderScheduled = false;
                    renderFrame();
                }
            });
        }

        private void renderFrame() {
            if (!glReady || eglDisplay == EGL14.EGL_NO_DISPLAY) return;
            makeCurrent();
            if (bgTexture == 0 || fboA == 0 || fboB == 0) return;
            ensureTexC();

            int viewW = getWidth();
            int viewH = getHeight();
            if (viewW <= 0 || viewH <= 0) return;
            float scaleX = (float) viewW / fw;

            // ---------- Pass 1 ----------
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboA);
            GLES20.glViewport(0, 0, fw, fh);
            GLES20.glDisable(GLES20.GL_BLEND);
            GLES20.glClearColor(0f, 0f, 0f, 0f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

            GLES20.glUseProgram(progRender);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bgTexture);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(progRender, "uSrc"), 0);
            GLES20.glUniform2f(GLES20.glGetUniformLocation(progRender, "uResolution"), fw, fh);
            GLES20.glUniform2f(GLES20.glGetUniformLocation(progRender, "uViewSize"), viewW, viewH);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progRender, "uCornerRadius"), cornerRadius);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progRender, "uUseSquircle"), useSquircle ? 1f : 0f);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progRender, "uSquircleN"), squircleN);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progRender, "uRefractionSize"), refractionSize);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progRender, "uRefractionWidth"), refractionWidth);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progRender, "uDispersionSize"), dispersionSize);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progRender, "uDispersionWidth"), dispersionWidth);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progRender, "uScaleX"), scaleX);

            GLES20.glUniform1f(GLES20.glGetUniformLocation(progRender, "uLightingEnabled"), lightingEffect ? 1f : 0f);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progRender, "uLightingAlpha"), lightingAlpha);
            GLES20.glUniform3f(GLES20.glGetUniformLocation(progRender, "uLightingColor"),
                    ((lightingColor >> 16) & 0xFF) / 255f,
                    ((lightingColor >> 8) & 0xFF) / 255f,
                    (lightingColor & 0xFF) / 255f);
            float lcx = touchPoint != null ? touchPoint.x / viewW : 0.5f;
            float lcy = touchPoint != null ? touchPoint.y / viewH : 0.5f;
            GLES20.glUniform2f(GLES20.glGetUniformLocation(progRender, "uLightingCenter"), lcx, lcy);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progRender, "uLightingRadius"), lightingWidth);

            drawQuad(GLES20.glGetAttribLocation(progRender, "aPos"));

            // ---------- Pass 2 ----------
            int finalTex;
            if (blurSize > 0f && texC != 0) {
                float sigma = blurSize * 0.5f;
                GLES20.glUseProgram(progBlur);
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
                GLES20.glUniform1i(GLES20.glGetUniformLocation(progBlur, "uSrc"), 0);
                GLES20.glUniform2f(GLES20.glGetUniformLocation(progBlur, "uTexelSize"), 1f / halfW, 1f / halfH);
                GLES20.glUniform1f(GLES20.glGetUniformLocation(progBlur, "uSigma"), sigma);
                int aPosB = GLES20.glGetAttribLocation(progBlur, "aPos");

                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboB);
                GLES20.glViewport(0, 0, halfW, halfH);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texA);
                GLES20.glUniform2f(GLES20.glGetUniformLocation(progBlur, "uBlurDir"), 1f, 0f);
                drawQuad(aPosB);

                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboC);
                GLES20.glViewport(0, 0, halfW, halfH);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texB);
                GLES20.glUniform2f(GLES20.glGetUniformLocation(progBlur, "uBlurDir"), 0f, 1f);
                drawQuad(aPosB);

                finalTex = texC;
            } else {
                finalTex = texA;
            }

            // ---------- Pass 3 ----------
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            GLES20.glViewport(0, 0, glTextureView.getWidth(), glTextureView.getHeight());
            GLES20.glClearColor(0f, 0f, 0f, 0f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);

            GLES20.glUseProgram(progFinal);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, finalTex);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(progFinal, "uSrc"), 0);
            GLES20.glUniform2f(GLES20.glGetUniformLocation(progFinal, "uResolution"), fw, fh);
            GLES20.glUniform2f(GLES20.glGetUniformLocation(progFinal, "uViewSize"), viewW, viewH);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progFinal, "uCornerRadius"), cornerRadius);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progFinal, "uUseSquircle"), useSquircle ? 1f : 0f);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progFinal, "uSquircleN"), squircleN);
            GLES20.glUniform4f(GLES20.glGetUniformLocation(progFinal, "uBgColor"),
                    ((bgColor >> 16) & 0xFF) / 255f,
                    ((bgColor >> 8) & 0xFF) / 255f,
                    (bgColor & 0xFF) / 255f,
                    ((bgColor >> 24) & 0xFF) / 255f);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progFinal, "uFrostedIntensity"), frostedIntensity);
            GLES20.glUniform4f(GLES20.glGetUniformLocation(progFinal, "uEdgeGlowColor"),
                    ((edgeGlowColor >> 16) & 0xFF) / 255f,
                    ((edgeGlowColor >> 8) & 0xFF) / 255f,
                    (edgeGlowColor & 0xFF) / 255f,
                    edgeGlowAlpha);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(progFinal, "uEdgeGlowWidth"), edgeGlowWidth);
            drawQuad(GLES20.glGetAttribLocation(progFinal, "aPos"));

            GLES20.glDisable(GLES20.GL_BLEND);
            EGL14.eglSwapBuffers(eglDisplay, eglSurface);
        }

        private int texC = 0, fboC = 0, cw = 0, ch = 0;

        // ======================================================================
        // Shader 源码
        // ======================================================================

        private static final String VS =
                "attribute vec2 aPos;\n" +
                "varying vec2 vUv;\n" +
                "void main() {\n" +
                "    vUv = aPos * 0.5 + 0.5;\n" +
                "    gl_Position = vec4(aPos, 0.0, 1.0);\n" +
                "}\n";

        private static final String FS_RENDER =
                "precision highp float;\n" +
                "varying vec2 vUv;\n" +
                "uniform sampler2D uSrc;\n" +
                "uniform vec2 uResolution;\n" +
                "uniform vec2 uViewSize;\n" +
                "uniform float uCornerRadius;\n" +
                "uniform float uUseSquircle;\n" +
                "uniform float uSquircleN;\n" +
                "uniform float uRefractionSize;\n" +
                "uniform float uRefractionWidth;\n" +
                "uniform float uDispersionSize;\n" +
                "uniform float uDispersionWidth;\n" +
                "uniform float uScaleX;\n" +
                "uniform float uLightingEnabled;\n" +
                "uniform float uLightingAlpha;\n" +
                "uniform vec3 uLightingColor;\n" +
                "uniform vec2 uLightingCenter;\n" +
                "uniform float uLightingRadius;\n" +
                "\n" +
                "float computeDistance(vec2 p) {\n" +
                "    float r = min(uCornerRadius, min(uViewSize.x, uViewSize.y) * 0.5);\n" +
                "    if (r < 0.5) {\n" +
                "        vec2 d = min(p, uViewSize - p);\n" +
                "        return max(min(d.x, d.y), 0.0);\n" +
                "    }\n" +
                "    vec2 halfSize = uViewSize * 0.5;\n" +
                "    float n = uUseSquircle > 0.5 ? uSquircleN : 2.0;\n" +
                "    vec2 d = abs(p - halfSize) - (halfSize - r);\n" +
                "    vec2 mx = max(d, 0.0);\n" +
                "    float outside;\n" +
                "    if (mx.x > 0.0 && mx.y > 0.0) {\n" +
                "        if (uUseSquircle > 0.5) {\n" +
                "            outside = pow(pow(mx.x, n) + pow(mx.y, n), 1.0 / n);\n" +
                "        } else {\n" +
                "            outside = length(mx);\n" +
                "        }\n" +
                "    } else {\n" +
                "        outside = mx.x + mx.y;\n" +
                "    }\n" +
                "    float inside = min(max(d.x, d.y), 0.0);\n" +
                "    float sdf = outside + inside - r;\n" +
                "    return max(-sdf, 0.0);\n" +
                "}\n" +
                "\n" +
                "float intensityFactor(float distance, float width) {\n" +
                "    if (width <= 0.0) return 0.0;\n" +
                "    if (distance >= width) return 0.0;\n" +
                "    float t = distance / width;\n" +
                "    float u = 1.0 - t;\n" +
                "    return u * u * u;\n" +
                "}\n" +
                "\n" +
                "vec4 sampleWithLighting(vec2 bmpPx) {\n" +
                "    bmpPx = clamp(bmpPx, vec2(0.0), uResolution - 1.0);\n" +
                "    vec2 uv = bmpPx / uResolution;\n" +
                "    vec4 c = texture2D(uSrc, uv);\n" +
                "    if (uLightingEnabled > 0.5 && uLightingAlpha > 0.01) {\n" +
                "        vec2 pc = bmpPx / uResolution;\n" +
                "        vec2 dpx = (pc - uLightingCenter) * uViewSize;\n" +
                "        float dist = length(dpx);\n" +
                "        if (dist < uLightingRadius) {\n" +
                "            float t = dist / uLightingRadius;\n" +
                "            float intensity = pow(1.0 - t, 1.2) * uLightingAlpha;\n" +
                "            if (intensity > 0.0) {\n" +
                "                c.rgb = mix(c.rgb, uLightingColor, intensity);\n" +
                "            }\n" +
                "        }\n" +
                "    }\n" +
                "    return c;\n" +
                "}\n" +
                "\n" +
                "void main() {\n" +
                "    vec2 buv = vec2(vUv.x, 1.0 - vUv.y);\n" +
                "    vec2 controlPx = buv * uViewSize;\n" +
                "    vec2 bitmapPx = buv * uResolution;\n" +
                "    float distance = computeDistance(controlPx);\n" +
                "    float refractI = intensityFactor(distance, uRefractionWidth);\n" +
                "    float dispersI = intensityFactor(distance, uDispersionWidth);\n" +
                "    vec2 centerB = uResolution * 0.5;\n" +
                "    vec2 d = bitmapPx - centerB;\n" +
                "    float len = length(d);\n" +
                "    if (len < 0.1) len = 0.1;\n" +
                "    vec2 nrm = d / len;\n" +
                "    vec2 inDir = -nrm;\n" +
                "\n" +
                "    vec2 sampleB = bitmapPx;\n" +
                "    if (refractI > 0.0) {\n" +
                "        float offset = uRefractionSize * refractI / uScaleX;\n" +
                "        if (abs(offset) > 0.01) {\n" +
                "            sampleB = bitmapPx + inDir * offset;\n" +
                "        }\n" +
                "    }\n" +
                "    vec4 refracted = sampleWithLighting(sampleB);\n" +
                "    vec4 finalColor;\n" +
                "    if (dispersI <= 0.0) {\n" +
                "        finalColor = refracted;\n" +
                "    } else {\n" +
                "        float doff = uDispersionSize * dispersI / uScaleX;\n" +
                "        if (abs(doff) <= 0.01) {\n" +
                "            finalColor = refracted;\n" +
                "        } else {\n" +
                "            vec4 rc = sampleWithLighting(sampleB + vec2(doff, 0.0));\n" +
                "            vec4 gc = sampleWithLighting(sampleB + vec2(doff * 0.4, 0.0));\n" +
                "            vec4 bc = sampleWithLighting(sampleB - vec2(doff * 0.6, 0.0));\n" +
                "            finalColor = vec4(rc.r, gc.g, bc.b, refracted.a);\n" +
                "        }\n" +
                "    }\n" +
                "    gl_FragColor = finalColor;\n" +
                "}\n";

        private static final String FS_BLUR =
                "precision highp float;\n" +
                "varying vec2 vUv;\n" +
                "uniform sampler2D uSrc;\n" +
                "uniform vec2 uTexelSize;\n" +
                "uniform vec2 uBlurDir;\n" +
                "uniform float uSigma;\n" +
                "void main() {\n" +
                "    const int RADIUS = 20;\n" +
                "    const float STEP_N = 10.0;\n" +
                "    float stepLen = uSigma / STEP_N;\n" +
                "    vec2 stepV = uBlurDir * uTexelSize * stepLen;\n" +
                "    vec4 sum = vec4(0.0);\n" +
                "    float wsum = 0.0;\n" +
                "    for (int i = -RADIUS; i <= RADIUS; i++) {\n" +
                "        float fi = float(i);\n" +
                "        float w = exp(-0.5 * fi * fi / (STEP_N * STEP_N));\n" +
                "        sum += texture2D(uSrc, vUv + stepV * fi) * w;\n" +
                "        wsum += w;\n" +
                "    }\n" +
                "    gl_FragColor = sum / wsum;\n" +
                "}\n";

        private static final String FS_FINAL =
                "precision highp float;\n" +
                "varying vec2 vUv;\n" +
                "uniform sampler2D uSrc;\n" +
                "uniform vec2 uResolution;\n" +
                "uniform vec2 uViewSize;\n" +
                "uniform float uCornerRadius;\n" +
                "uniform float uUseSquircle;\n" +
                "uniform float uSquircleN;\n" +
                "uniform vec4 uBgColor;\n" +
                "uniform float uFrostedIntensity;\n" +
                "uniform vec4 uEdgeGlowColor;\n" +
                "uniform float uEdgeGlowWidth;\n" +
                "\n" +
                "float signedDistance(vec2 p) {\n" +
                "    float r = min(uCornerRadius, min(uViewSize.x, uViewSize.y) * 0.5);\n" +
                "    vec2 halfSize = uViewSize * 0.5;\n" +
                "    if (r < 0.5) {\n" +
                "        vec2 d = p;\n" +
                "        vec2 e = uViewSize - p;\n" +
                "        return min(min(d.x, d.y), min(e.x, e.y));\n" +
                "    }\n" +
                "    float n = uUseSquircle > 0.5 ? uSquircleN : 2.0;\n" +
                "    vec2 d = abs(p - halfSize) - (halfSize - r);\n" +
                "    vec2 mx = max(d, 0.0);\n" +
                "    float outside;\n" +
                "    if (mx.x > 0.0 && mx.y > 0.0) {\n" +
                "        if (uUseSquircle > 0.5) {\n" +
                "            outside = pow(pow(mx.x, n) + pow(mx.y, n), 1.0 / n);\n" +
                "        } else {\n" +
                "            outside = length(mx);\n" +
                "        }\n" +
                "    } else {\n" +
                "        outside = mx.x + mx.y;\n" +
                "    }\n" +
                "    float inside = min(max(d.x, d.y), 0.0);\n" +
                "    float sdf = outside + inside - r;\n" +
                "    return -sdf;\n" +
                "}\n" +
                "\n" +
                "float hash(vec2 p) {\n" +
                "    vec3 p3 = fract(vec3(p.xyx) * 0.1031);\n" +
                "    p3 += dot(p3, p3.yzx + 33.33);\n" +
                "    return fract((p3.x + p3.y) * p3.z);\n" +
                "}\n" +
                "\n" +
                "void main() {\n" +
                "    vec2 buv = vec2(vUv.x, 1.0 - vUv.y);\n" +
                "    vec2 controlPx = buv * uViewSize;\n" +
                "    float sdist = signedDistance(controlPx);\n" +
                "    float dist = max(sdist, 0.0);\n" +
                "    vec4 color = texture2D(uSrc, vUv);\n" +
                "\n" +
                "    if (uBgColor.a > 0.0) {\n" +
                "        color.rgb = mix(color.rgb, uBgColor.rgb, uBgColor.a);\n" +
                "    }\n" +
                "\n" +
                "    if (uFrostedIntensity > 0.001) {\n" +
                "        vec2 pix = floor(controlPx);\n" +
                "        float h1 = hash(pix);\n" +
                "        float h2 = hash(floor(pix / 4.0) + 0.5);\n" +
                "        float eff = uFrostedIntensity * 0.4;\n" +
                "        float lf = uFrostedIntensity * 0.15;\n" +
                "        float factor = 1.0 + (h1 - 0.5) * 2.0 * eff + (h2 - 0.5) * 2.0 * lf;\n" +
                "        color.rgb = clamp(color.rgb * factor, 0.0, 1.0);\n" +
                "    }\n" +
                "\n" +
                "    if (uEdgeGlowColor.a > 0.01 && uEdgeGlowWidth > 0.5) {\n" +
                "        float t = 1.0 - smoothstep(0.0, uEdgeGlowWidth * 1.5, dist);\n" +
                "        float alpha = uEdgeGlowColor.a * t;\n" +
                "        color.rgb = mix(color.rgb, uEdgeGlowColor.rgb, alpha);\n" +
                "    }\n" +
                "\n" +
                "    float aa = 0.5;\n" +
                "    float edgeMask = smoothstep(-aa, aa, sdist);\n" +
                "    color.a *= edgeMask;\n" +
                "    color.rgb *= color.a;\n" +
                "\n" +
                "    gl_FragColor = color;\n" +
                "}\n";

    } // ================== GlRenderer 类结束 ==================

} // ================== LiquidGlassView 类结束 ==================