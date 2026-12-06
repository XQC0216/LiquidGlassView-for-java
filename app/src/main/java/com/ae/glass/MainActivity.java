package com.ae.glass;

import android.graphics.Color;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.ContextThemeWrapper;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.slider.Slider;

public class MainActivity extends AppCompatActivity {

    private LiquidGlassView glassView;

    // ★ 全部改成 Slider 类型（ID 仍沿用 seekBarXxx 保持不变）
    private Slider seekBarWidth, seekBarHeight, seekBarLaHeight;
    private Slider seekBarBlur, seekBarRefractionSize, seekBarRefractionWidth;
    private Slider seekBarDispersionSize, seekBarDispersionWidth, seekBarFrostedIntensity;

    private TextView textWidth, textHeight, textLaHeight;
    private TextView textBlur, textRefractionSize, textRefractionWidth;
    private TextView textDispersionSize, textDispersionWidth, textFrostedIntensity;

    private LinearLayout aeMainLayout;

    private Button btnColorPicker, btnEdgeGlowColor;
    private Slider seekBarEdgeGlowWidth, seekBarEdgeGlowAlpha;
    private TextView textEdgeGlowWidth, textEdgeGlowAlpha;

    private Slider seekBarCornerRadius;
    private TextView textCornerRadius;

    private MaterialSwitch switchSquircle, switchCpuRendering;

    private Slider seekBarSquircleN;
    private TextView textSquircleN;

    private int currentEdgeGlowColor = 0x40FFFFFF;
    private int currentColor = Color.argb(0xAA, 0xFF, 0xFF, 0xFF);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        glassView = findViewById(R.id.glassView);
        aeMainLayout = findViewById(R.id.aeMainLayout);

        seekBarWidth = findViewById(R.id.seekBarWidth);
        seekBarHeight = findViewById(R.id.seekBarHeight);
        textWidth = findViewById(R.id.textWidth);
        textHeight = findViewById(R.id.textHeight);

        textLaHeight = findViewById(R.id.textLaHeight);
        seekBarLaHeight = findViewById(R.id.seekBarLaHeight);

        seekBarBlur = findViewById(R.id.seekBarBlur);
        textBlur = findViewById(R.id.textBlur);
        seekBarFrostedIntensity = findViewById(R.id.seekBarFrostedIntensity);
        textFrostedIntensity = findViewById(R.id.textFrostedIntensity);
        seekBarRefractionSize = findViewById(R.id.seekBarRefractionSize);
        textRefractionSize = findViewById(R.id.textRefractionSize);
        seekBarRefractionWidth = findViewById(R.id.seekBarRefractionWidth);
        textRefractionWidth = findViewById(R.id.textRefractionWidth);
        seekBarDispersionSize = findViewById(R.id.seekBarDispersionSize);
        textDispersionSize = findViewById(R.id.textDispersionSize);
        seekBarDispersionWidth = findViewById(R.id.seekBarDispersionWidth);
        textDispersionWidth = findViewById(R.id.textDispersionWidth);

        btnColorPicker = findViewById(R.id.btnColorPicker);
        btnEdgeGlowColor = findViewById(R.id.btnEdgeGlowColor);

        seekBarEdgeGlowWidth = findViewById(R.id.seekBarEdgeGlowWidth);
        seekBarEdgeGlowAlpha = findViewById(R.id.seekBarEdgeGlowAlpha);
        textEdgeGlowWidth = findViewById(R.id.textEdgeGlowWidth);
        textEdgeGlowAlpha = findViewById(R.id.textEdgeGlowAlpha);

        seekBarCornerRadius = findViewById(R.id.seekBarCornerRadius);
        textCornerRadius = findViewById(R.id.textCornerRadius);
        switchSquircle = findViewById(R.id.switchSquircle);
        seekBarSquircleN = findViewById(R.id.seekBarSquircleN);
        textSquircleN = findViewById(R.id.textSquircleN);
        switchCpuRendering = findViewById(R.id.switchCpuRendering);

        // ============ 初始值（Slider 用 setValue 而非 setProgress） ============
        int initWidthDp = (int) (glassView.getLayoutParams().width
                / getResources().getDisplayMetrics().density);
        int initHeightDp = (int) (glassView.getLayoutParams().height
                / getResources().getDisplayMetrics().density);
        seekBarWidth.setValue(initWidthDp);
        seekBarHeight.setValue(initHeightDp);
        textWidth.setText("宽度: " + initWidthDp + "dp");
        textHeight.setText("高度: " + initHeightDp + "dp");

        seekBarBlur.setValue(10);
        textBlur.setText("模糊强度: 10");

        seekBarFrostedIntensity.setValue(0);
        textFrostedIntensity.setText("噪点: 0");

        seekBarRefractionSize.setValue(18);
        textRefractionSize.setText("折射大小: 18dp");

        seekBarRefractionWidth.setValue(30);
        textRefractionWidth.setText("折射宽度: 30dp");

        seekBarDispersionSize.setValue(2);
        textDispersionSize.setText("色散大小: 2dp");

        seekBarDispersionWidth.setValue(20);
        textDispersionWidth.setText("色散宽度: 20dp");

        float initWidth = 1f;
        float initAlpha = 0.15f;
        seekBarEdgeGlowWidth.setValue(initWidth);
        seekBarEdgeGlowAlpha.setValue(initAlpha * 100);
        textEdgeGlowWidth.setText("边缘光效宽度: " + (int) initWidth + "dp");
        textEdgeGlowAlpha.setText("边缘光效透明度: " + initAlpha);
        glassView.setEdgeGlowWidth(dpToPx(initWidth));
        glassView.setEdgeGlowAlpha(initAlpha);

        int initCornerDp = 60;
        seekBarCornerRadius.setValue(initCornerDp);
        textCornerRadius.setText("圆角半径: " + initCornerDp + "dp");
        glassView.setCornerRadius(dpToPx(initCornerDp));

        switchSquircle.setChecked(true);
        glassView.setUseSquircle(true);

        seekBarSquircleN.setValue(20); // N = 2.0 + 20/10 = 4.0
        textSquircleN.setText("超椭圆指数 N: 4.0");
        glassView.setSquircleN(4.0f);

        switchCpuRendering.setChecked(false);
        glassView.setCpuRendering(false);

        // ============ 监听器 ============

        seekBarWidth.addOnChangeListener((slider, value, fromUser) -> {
            int progress = (int) value;
            textWidth.setText("宽度: " + progress + "dp");
            updateGlassSize(progress, (int) seekBarHeight.getValue());
        });

        seekBarHeight.addOnChangeListener((slider, value, fromUser) -> {
            int progress = (int) value;
            textHeight.setText("高度: " + progress + "dp");
            updateGlassSize((int) seekBarWidth.getValue(), progress);
        });

        seekBarLaHeight.addOnChangeListener((slider, value, fromUser) -> {
            int progress = (int) value;
            textLaHeight.setText("上下位置: " + progress + "dp");
            aeMainLayout.setTranslationY(dpToPx(progress));
        });

        seekBarBlur.addOnChangeListener((slider, value, fromUser) -> {
            int progress = (int) value;
            textBlur.setText("模糊强度: " + progress);
            glassView.setBlurSize(progress);
        });

        seekBarFrostedIntensity.addOnChangeListener((slider, value, fromUser) -> {
            int progress = (int) value;
            textFrostedIntensity.setText("噪点: " + progress / 100f);
            glassView.setFrostedIntensity(progress / 100f);
        });

        seekBarRefractionSize.addOnChangeListener((slider, value, fromUser) -> {
            int progress = (int) value;
            textRefractionSize.setText("折射大小: " + progress + "dp");
            glassView.setRefractionSize(dpToPx(progress));
        });

        seekBarRefractionWidth.addOnChangeListener((slider, value, fromUser) -> {
            int progress = (int) value;
            textRefractionWidth.setText("折射宽度: " + progress + "dp");
            glassView.setRefractionWidth(dpToPx(progress));
        });

        seekBarDispersionSize.addOnChangeListener((slider, value, fromUser) -> {
            int progress = (int) value;
            textDispersionSize.setText("色散大小: " + progress + "dp");
            glassView.setDispersionSize(dpToPx(progress));
        });

        seekBarDispersionWidth.addOnChangeListener((slider, value, fromUser) -> {
            int progress = (int) value;
            textDispersionWidth.setText("色散宽度: " + progress + "dp");
            glassView.setDispersionWidth(dpToPx(progress));
        });

        seekBarCornerRadius.addOnChangeListener((slider, value, fromUser) -> {
            int progress = (int) value;
            textCornerRadius.setText("圆角半径: " + progress + "dp");
            glassView.setCornerRadius(dpToPx(progress));
        });

        switchSquircle.setOnCheckedChangeListener(
                (buttonView, isChecked) -> glassView.setUseSquircle(isChecked));

        seekBarSquircleN.addOnChangeListener((slider, value, fromUser) -> {
            int progress = (int) value;
            float n = 2.0f + progress / 10f;
            textSquircleN.setText(String.format("超椭圆指数 N: %.1f", n));
            glassView.setSquircleN(n);
        });

        switchCpuRendering.setOnCheckedChangeListener(
                (buttonView, isChecked) -> glassView.setCpuRendering(isChecked));

        seekBarEdgeGlowWidth.addOnChangeListener((slider, value, fromUser) -> {
            int progress = (int) value;
            textEdgeGlowWidth.setText("边缘光效宽度: " + progress + "dp");
            glassView.setEdgeGlowWidth(dpToPx(progress));
        });

        seekBarEdgeGlowAlpha.addOnChangeListener((slider, value, fromUser) -> {
            int progress = (int) value;
            float alpha = progress / 100f;
            textEdgeGlowAlpha.setText("边缘光效透明度: " + alpha);
            glassView.setEdgeGlowAlpha(alpha);
        });

        btnColorPicker.setOnClickListener(v -> showColorPickerDialog(false));
        btnEdgeGlowColor.setOnClickListener(v -> showColorPickerDialog(true));
    }

    private void updateGlassSize(int widthDp, int heightDp) {
        int widthPx = dpToPx(widthDp);
        int heightPx = dpToPx(heightDp);
        ViewGroup.LayoutParams params = glassView.getLayoutParams();
        params.width = widthPx;
        params.height = heightPx;
        glassView.setLayoutParams(params);
        glassView.refreshRefraction();
    }

    private int dpToPx(int dp) {
        return (int) (dp * getResources().getDisplayMetrics().density);
    }

    private int dpToPx(float dp) {
        return (int) (dp * getResources().getDisplayMetrics().density);
    }

    /** 颜色选择对话框：RGB+A 滑块也改用 Slider */
    private void showColorPickerDialog(boolean forEdgeGlow) {
        int initColor = forEdgeGlow ? currentEdgeGlowColor : glassView.getBgColor();
        if (initColor == 0) initColor = forEdgeGlow ? 0x40FFFFFF : 0xAAFFFFFF;

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(50, 30, 50, 30);

        final View previewView = new View(this);
        previewView.setLayoutParams(
                new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 120));
        previewView.setBackgroundColor(initColor);
        layout.addView(previewView);

        // ★ 用 Slider 替换 SeekBar，注意设置顺序：from → to → step → value
        Slider sliderR = buildColorSlider(Color.red(initColor));
        Slider sliderG = buildColorSlider(Color.green(initColor));
        Slider sliderB = buildColorSlider(Color.blue(initColor));
        Slider sliderA = buildColorSlider(Color.alpha(initColor));

        TextView textR = new TextView(this);
        TextView textG = new TextView(this);
        TextView textB = new TextView(this);
        TextView textA = new TextView(this);
        textR.setText("R: " + Color.red(initColor));
        textG.setText("G: " + Color.green(initColor));
        textB.setText("B: " + Color.blue(initColor));
        textA.setText("Alpha: " + Color.alpha(initColor));

        Runnable update = () -> {
            int r = (int) sliderR.getValue();
            int g = (int) sliderG.getValue();
            int b = (int) sliderB.getValue();
            int a = (int) sliderA.getValue();
            int color = Color.argb(a, r, g, b);
            previewView.setBackgroundColor(color);
            textR.setText("R: " + r);
            textG.setText("G: " + g);
            textB.setText("B: " + b);
            textA.setText("Alpha: " + a);
            if (forEdgeGlow) currentEdgeGlowColor = color;
            else currentColor = color;
        };

        Slider.OnChangeListener onChange =
                (slider, value, fromUser) -> update.run();
        sliderR.addOnChangeListener(onChange);
        sliderG.addOnChangeListener(onChange);
        sliderB.addOnChangeListener(onChange);
        sliderA.addOnChangeListener(onChange);

        layout.addView(textR);
        layout.addView(sliderR);
        layout.addView(textG);
        layout.addView(sliderG);
        layout.addView(textB);
        layout.addView(sliderB);
        layout.addView(textA);
        layout.addView(sliderA);

        new MaterialAlertDialogBuilder(this)
                .setTitle(forEdgeGlow ? "选择边缘光效颜色" : "选择背景颜色")
                .setView(layout)
                .setPositiveButton("确定", (dialog, which) -> {
                    int finalColor = forEdgeGlow ? currentEdgeGlowColor : currentColor;
                    if (forEdgeGlow) {
                        glassView.setEdgeGlowColor(finalColor);
                    } else {
                        glassView.setBgColor(finalColor);
                        if (!glassView.isRealTime()) glassView.refreshRefraction();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 构建 0–255 的整数颜色 Slider，带整数气泡 */
    private Slider buildColorSlider(int initial) {
    // ★ 用 ContextThemeWrapper 把 Activity 主题套上 ThemeOverlay.App.Slider
    ContextThemeWrapper themedContext =
            new ContextThemeWrapper(this, R.style.ThemeOverlay_App_Slider);

    // ★ 用 themedContext 构造 Slider → 自动使用 Widget.App.Slider 样式
    Slider slider = new Slider(themedContext);
    slider.setValueFrom(0f);
    slider.setValueTo(255f);
    slider.setStepSize(1f);
    slider.setValue(initial);
    slider.setLabelFormatter(value -> String.valueOf((int) value));
    return slider;
}
}