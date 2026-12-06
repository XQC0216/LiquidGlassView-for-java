# LiquidGlassView

一个用于 Android 的「液态玻璃」效果控件，支持 **动态 CPU / GPU 渲染切换**，可在实时预览中调节模糊、折射、色散、边缘光效、超椭圆圆角等参数。

- GPU 路径：OpenGL ES + EGL14，4 个 Shader Pass 完成光效叠加、折射色散、高斯模糊与 SDF 圆角裁剪
- CPU 路径：RenderScript 高斯模糊 + 逐像素折射/色散/噪点，作为 GL 不可用时的回退方案
- 附带 Demo：用 Material Slider 实时调参，MaterialSwitch 切换渲染模式与圆角形状

---

## ✨ 已实现功能

- **背景模糊**：可调模糊强度（0–25），GPU 采用半分辨率双向高斯模糊，CPU 采用 RenderScript
- **折射**：按 SDF 边缘距离计算折射强度，模拟玻璃边缘的透镜弯折
- **色散**：RGB 三通道分离采样，产生彩色边缘
- **边缘光效**：内描边式发光，可调颜色、宽度、透明度
- **磨砂噪点**：高频 + 低频混合噪点，模拟磨砂玻璃质感
- **超椭圆圆角（Squircle）**：支持自定义超椭圆指数 N（2.0–8.0），也可切换为普通贝塞尔圆角
- **触摸光效**：手指按下时产生径向光晕，带淡入淡出动画
- **拖拽弹性**：拖动时带阻尼位移与方向性拉伸，松手回弹
- **渲染模式切换**：运行时可在 GPU 与 CPU 之间切换，GL 初始化失败自动回退 CPU

---

## 🔧 集成

### 1. 引入控件

将 `LiquidGlassView.java` 放入你的包路径下（默认 `com.ae.glass`），并在 `res/values/attrs.xml` 中声明自定义属性：

```xml
<declare-styleable name="LiquidGlassView">
    <attr name="cornerRadius" format="dimension" />
    <attr name="blurSize" format="float" />
    <attr name="bgColor" format="color" />
    <attr name="refractionSize" format="dimension" />
    <attr name="refractionWidth" format="dimension" />
    <attr name="dispersionSize" format="dimension" />
    <attr name="dispersionWidth" format="dimension" />
    <attr name="realTime" format="boolean" />
    <attr name="drag" format="boolean" />
    <attr name="lightingEffect" format="boolean" />
    <attr name="lightingColor" format="color" />
    <attr name="lightingWidth" format="dimension" />
    <attr name="frostedIntensity" format="float" />
    <attr name="edgeGlowColor" format="color" />
    <attr name="edgeGlowWidth" format="dimension" />
    <attr name="edgeGlowAlpha" format="float" />
    <attr name="useSquircle" format="boolean" />
    <attr name="squircleN" format="float" />
    <attr name="cpuRendering" format="boolean" />
</declare-styleable>
```

### 2. XML 中使用

```xml
<com.ae.glass.LiquidGlassView
    android:id="@+id/glassView"
    android:layout_width="200dp"
    android:layout_height="200dp"
    app:cornerRadius="60dp"
    app:blurSize="10"
    app:bgColor="#AAFFFFFF"
    app:refractionSize="18dp"
    app:refractionWidth="30dp"
    app:dispersionSize="2dp"
    app:dispersionWidth="20dp"
    app:edgeGlowWidth="1dp"
    app:edgeGlowAlpha="0.15"
    app:useSquircle="true"
    app:squircleN="4.0"
    app:cpuRendering="false" />
```

### 3. 代码中调用

```java
LiquidGlassView glass = findViewById(R.id.glassView);
glass.setBlurSize(10f);
glass.setCornerRadius(dpToPx(60));
glass.setUseSquircle(true);
glass.setSquircleN(4.0f);
glass.setCpuRendering(false);   // false = 优先 GPU，true = 强制 CPU
glass.refreshRefraction();      // 背景变化后手动刷新
```

---

## ⚙️ 属性说明

| 属性 | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `cornerRadius` | dimension | 24dp | 圆角半径，自动限制不超过短边一半 |
| `blurSize` | float | 20 | 模糊强度，范围 0–25，0 表示不模糊 |
| `bgColor` | color | `#80FFFFFF` | 玻璃色调叠加色，Alpha 决定叠加强度 |
| `refractionSize` | dimension | 8dp | 折射偏移量 |
| `refractionWidth` | dimension | `cornerRadius * 2` | 折射影响区域宽度 |
| `dispersionSize` | dimension | 6dp | 色散偏移量 |
| `dispersionWidth` | dimension | `cornerRadius * 1.5` | 色散影响区域宽度 |
| `realTime` | boolean | false | 是否定时刷新背景（间隔 10ms） |
| `drag` | boolean | false | 是否启用拖拽弹性 |
| `lightingEffect` | boolean | false | 是否启用触摸光效 |
| `lightingColor` | color | `#FFFFFFFF` | 触摸光效颜色 |
| `lightingWidth` | dimension | 60dp | 触摸光效半径 |
| `frostedIntensity` | float | 0 | 磨砂噪点强度，0–1 |
| `edgeGlowColor` | color | `#CCFFFFFF` | 边缘光效颜色 |
| `edgeGlowWidth` | dimension | 2dp | 边缘光效宽度 |
| `edgeGlowAlpha` | float | 0.6 | 边缘光效透明度 |
| `useSquircle` | boolean | true | 是否使用超椭圆圆角 |
| `squircleN` | float | 4.0 | 超椭圆指数，范围 2.0–8.0 |
| `cpuRendering` | boolean | false | true=强制 CPU，false=优先 GPU |

---

## 🧩 公开 API

| 方法 | 说明 |
|---|---|
| `setCpuRendering(boolean)` | 动态切换 GPU / CPU 渲染，GL 失败自动回退 CPU |
| `isCpuRendering()` | 当前是否为 CPU 渲染 |
| `setCornerRadius(float)` | 设置圆角半径（px） |
| `setBlurSize(float)` | 设置模糊强度（0–25） |
| `setBgColor(int)` | 设置玻璃色调叠加色 |
| `setRefractionSize(float)` / `setRefractionWidth(float)` | 设置折射偏移与范围 |
| `setDispersionSize(float)` / `setDispersionWidth(float)` | 设置色散偏移与范围 |
| `setFrostedIntensity(float)` | 设置磨砂噪点强度（0–1） |
| `setEdgeGlowColor(int)` / `setEdgeGlowWidth(float)` / `setEdgeGlowAlpha(float)` | 设置边缘光效 |
| `setUseSquircle(boolean)` / `isUseSquircle()` | 切换/查询圆角形状 |
| `setSquircleN(float)` / `getSquircleN()` | 设置/查询超椭圆指数 |
| `setRealTime(boolean)` / `isRealTime()` | 开关定时刷新 |
| `setDrag(boolean)` | 开关拖拽弹性 |
| `setLightingEffect(boolean)` / `setLightingColor(int)` / `setLightingWidth(float)` | 设置触摸光效 |
| `refreshRefraction()` | 重新捕获背景并重算效果 |

---

## 🖥️ 渲染原理

### GPU 路径（优先）

1. **背景捕获**：将 rootView 绘制到 Bitmap，隐藏自身及上层兄弟视图避免自遮挡
2. **上传纹理**：`bgTexture`
3. **Pass 1（`FS_RENDER`）**：从原纹理采样，叠加触摸光效、按 SDF 边缘距离做折射与 RGB 色散，输出到全分辨率 FBO A
4. **Pass 2/3（`FS_BLUR`）**：在**半分辨率** FBO B/C 间做水平 + 垂直双向高斯模糊
5. **Pass 4（`FS_FINAL`）**：叠加色调、磨砂噪点、边缘光效，用 SDF 做圆角遮罩与抗锯齿，输出到屏幕

### CPU 路径（回退）

1. 同样的背景捕获
2. 逐像素计算 SDF 边缘距离，做折射与色散（支持双线性采样）
3. RenderScript `ScriptIntrinsicBlur` 做高斯模糊
4. 色调叠加、噪点、边缘光效
5. 最终 Bitmap 在 `onDraw` 中绘制，并用 `Path` 裁剪圆角

> GPU 路径在 API 18+ 尝试初始化 EGL14；任何阶段失败都会自动回退到 CPU，不需要手动处理。

---

## 📱 Demo 说明

`MainActivity` 提供了一个完整的调参面板：

- **尺寸**：宽度、高度、上下位置
- **模糊与噪点**：`blurSize`、`frostedIntensity`
- **折射 / 色散**：大小与宽度
- **圆角**：半径、Squircle 开关、超椭圆指数 N
- **边缘光效**：颜色、宽度、透明度
- **玻璃色调**：颜色选择对话框（RGB + Alpha 四个 Slider）
- **渲染模式**：`MaterialSwitch` 实时切换 GPU / CPU

---

## ⚠️ 注意事项

- **RenderScript 已废弃**：CPU 路径依赖 `RenderScript`，在 Android 12（API 31）起被标记为 deprecated，但仍可使用。后续可考虑迁移到 `RenderEffect` 或纯 Java 模糊实现。
- **CPU 路径性能**：逐像素折射/色散在较大尺寸下开销明显，建议 CPU 模式下调小尺寸或降低 `realTime` 刷新频率。
- **背景捕获限制**：`captureBackground()` 依赖 `getRootView().draw()`，暂时无法捕获 SurfaceView、TextureView 等独立渲染层的内容，实时玻璃使用定时器更新玻璃，可按情况选择实时玻璃或静态玻璃。
- **GL 回退**：部分设备或模拟器上 EGL14 初始化可能失败，控件会自动切换到 CPU，不影响功能。
- **语言规范性**：源码java文件已写明注释，参数或方法可按需调整。

---

## 📄 License

本项目基于 [Apache License 2.0](LICENSE) 开源。
