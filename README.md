# HdrBridge

**A tiny Android viewer that shows what an HDR still image actually contains — base pixels, gain map, and the composed result — plus a luminance histogram that knows the difference between relative and absolute encoding.**

一个用来「看穿」HDR 照片的小工具：同时展示 **Base 像素**、**增益图（gain map）** 和 **合成后的 uHDR**。

这里使用了Adobe增益图（gain map）的概念，参考

<https://helpx.adobe.com/cn/camera-raw/desktop/hdr-and-advanced-output/gain-map.html>

---

它会展示完整的HDR图片。如果是JPEG格式，支持单独抽出Base和Gainmap并查看，并展示图片的SDR/HDR直方图；如果是HDR原生编码格式的avif文件，可以按nit展示亮度值直方图。直方图上会展示显示器的容量（支持的最高亮度比率）。

鉴于某些设备（比如你米平板）的相册屏蔽了HDR，无法正常展示HDR图片，这就是一个极佳的轻量化的完整HDR图片查看器。

## 功能

- 三种视图：**Base** / **增益图** / **完整 uHDR**（无增益图时「完整 uHDR」置灰，因为它和 Base 逐像素相同）
- 直方图nit/SDR-HDR，附带显示器容量条：超出「显示器声明峰值」的部分标红
- 信息行：分辨率、色彩空间、Ultra HDR ✓、增益图尺寸与像素格式、PQ/HLG + 原色 + 位深、Base 峰值 nit、EXIF 摘要
- 支持打开方式 / 分享入口（`在HdrBridge查看`），支持自由窗口和缩放平移。对小米平板做了特别优化（无极窗口）。

## 支持格式

| 格式 | 支持情况 |
|---|---|
| Ultra HDR JPEG | 支持解析Gainmap，系统没挂载时手写 MPF 回退解析（也兼容非标准的 `MPF\0` 布局） |
| AVIF（PQ / HLG base） | 支持。纯 Java 解析 ISOBMFF 容器，读 `colr/nclx` 的 CICP，自动重标被平台丢掉传输函数的 bitmap |
| PNG / WebP 等 | 按普通图片显示，直方图 SDR 模式（未测试） |
| JPEG XL | 受限于Android，它不具备JXL解码器，因此暂不支持 |

---

## 核心概念：为什么直方图有两套轴

这是整个 App 里最值得解释的设计。关键前提只有一句：

> **传输函数（transfer characteristics）不是 SDR/HDR 开关，它只规定「码值 → 光」的曲线。**

### 1. PQ（SMPTE ST 2084）：码值是绝对亮度

`0` 码 → 0 nit，`1.0` → 10000 nit，映射固定、**与设备无关**。所以 PQ 图像不存在「SDR 那一半」和「HDR 那一半」，直方图用的是**均匀 log₂ 亮度轴**（-14…+6 EV 相对 203 nit，即 0.0124 – 13000 nit），网格按十进制 nit 标注（0.1 / 1 / 10 / 100 / 1k），没有 SDR/HDR 标签，也没有 203 nit 白色分界线。

### 2. HLG（BT.2100）：码值相对系统峰值

HLG = OETF + OOTF，`亮度 = 系统峰值 × u^1.2`。文件里**没有元数据**说明峰值是多少，只能采用 BT.2100 的约定 **1000 nit**。因此同一个码值在不同假定下亮度可以差好几倍（`samples/hlg_4000nit_system.avif` 就是用来演示这个的）。App 的 info 行会写「按 BT.2100 1000 nit 解释」。

### 3. 增益图（ISO 21496-1 / Ultra HDR）：相对增益

增益图是「低容量 rendition」到「高容量 rendition」的每像素对数增益，合成公式：

```
uHDR = (base + ε_sdr) · 2^( mix(log2 rmin, log2 rmax, g^γ) ) − ε_hdr
```

- `rmin` / `rmax` 可以小于 1（此时增益图是**压暗**，即 HDR base + 负增益还原 SDR），也可以大于 1（常见 Ultra HDR 惯例：base 是容量 1× 那一版，增益图往上提亮）；
- 文件名里的 `base_hdr` / `base_sdr` 只说明 **base 的传输函数**，不决定谁是更亮的那一版。

### 两套直方图轴

| base 类型 | 轴的语义 | 画法 |
|---|---|---|
| SDR base + 增益图（Ultra HDR JPEG 等） | 相对亮度（203 nit 白点为 1×） | Adobe log 轴，**SDR** / **HDR** 两段 + 203 nit 分界线 + 2×/4×/8× 虚线 + 黄/红容量条 |
| PQ / HLG base（绝对编码 AVIF） | 绝对亮度 nit | 均匀 log₂ nit 轴 + 十进制网格，不画 SDR/HDR 概念，容量条只保留超容量的红段 |

两种轴下的 bin 都是分段线性装箱（`splat`），所以均匀分布输入会得到平坦的直方图。

## 样本文件

`samples/` 里是四个 1024×256、不到 400 字节的 AVIF，四个竖向色带的亮度依次递增，用来在真机上核对直方图读数：

| 文件 | 编码 | 码值 | 亮度（按对应解释） |
|---|---|---|---|
| `pq_bands_10_50_100_500.avif` | PQ / BT.2020 | 76 / 112 / 130 / 173 | 10 / 50 / 100 / 500 nit |
| `hlg_bands_10_50_100_500.avif` | HLG / BT.2020 | 65 / 127 / 161 / 228 | 10 / 50 / 100 / 500 nit（按 1000 nit 系统） |
| `hlg_bands_100_300_600_1000.avif` | HLG / BT.2020 | 161 / 207 / 235 / 255 | 100 / 300 / 600 / 1000 nit |
| `hlg_4000nit_system.avif` | HLG / BT.2020 | 147 / 200 / 228 / 255 | 只有假定 4000 nit 系统峰值才对得上；按 BT.2100 1000 nit 读会暗 4 倍 |

`samples/generate.py` 可重新生成这些文件（需要带 AVIF 支持的 Pillow）。它通过就地改写 `colr/nclx` 里的 CICP 字节把普通 8-bit AVIF 变成 PQ/HLG 声明——这说明传输函数只是一个声明，码值本身不变。

## 构建

要求：

- JDK 11+（`JAVA_HOME` 或 PATH 上有 `javac`）
- Android SDK，带 `platforms/android-34`（或更新）和 build-tools ≥ 34
- Windows PowerShell（Linux/macOS 可按下面步骤手动敲等价命令）

```powershell
git clone <repo>
cd HdrBridge
.\build.ps1        # 输出 build\HdrBridge.apk
adb install -r build\HdrBridge.apk
```

`build.ps1` 会自动查找 SDK（`ANDROID_HOME` → `ANDROID_SDK_ROOT` → `%LOCALAPPDATA%\Android\Sdk`）和最新 build-tools / platform。首次构建会生成 `debug.keystore` 用于签名。

手动构建的 8 步就是脚本里写的：`javac` 编译 → `aapt2 compile` / `aapt2 link` → `d8` dex → 把 `classes.dex` 塞进 APK → `zipalign` → `apksigner sign`。

## 代码结构

```
src/com/hdrbridge/
  MainActivity.java       主界面：加载、三视图切换、直方图数据、信息行
  HistogramView.java      直方图绘制，两套轴（AXIS_EV / AXIS_LOG_NIT）
  RegionImageView.java    超大幅图的区域视图（增益图叠层）
  ZoomHandler.java        缩放 / 平移 / 双击
  ZoomGesture.java        手势回调（D8 不支持本项目里的内部类）
  ViewEntryActivity.java  「打开方式 / 分享」入口转发
  core/Hdr.java           传输函数：PQ、HLG（1000 nit 名义峰值）、sRGB → 线性 LUT
  core/Avif.java          纯 Java ISOBMFF 解析（pitm/iinf/iprp/iref/tmap/ispe/pixi/av1C/colr/auxC）
  core/Jpeg.java          JPEG 段解析与序列化
  core/Jxl.java           JPEG XL 识别（含 jhgm 增益图检测，仅提示）
```

无 Android 类型依赖的只有 `core/` 里的类，可以离线单元测试。

## 已知限制

- **AVIF SDR base + 增益图**：部分样本 Android 平台自己解不出来（`BitmapFactory` 返回 null，`ImageDecoder` 报 `getPixels failed with error invalid input`），这是平台侧限制，Pillow 等桌面解码器能正常解。
- **JPEG XL**：只识别不解码，见上。
- **uHDR 直方图**按满增益（显示容量取最大）计算，屏幕上 Skia 会按实际显示器容量 tone map，所以直方图分布比肉眼看到的更极端。
- **HLG 峰值**：没有元数据，按 BT.2100 1000 nit 解释；真实设备若为 4000 nit 系统，读数会偏小。
- **容量条位置**来自 `ColorSpace.getDesiredMaxLuminance()`，很多设备报的是声明值（如 1000 nit）而不是真实面板峰值，所以容量条通常偏乐观。
- 只测过 Android 17 设备（Android 12+ 应可运行，HDR 窗口需 Android 14+）。

## License

[MIT + NO CLAUDE License (MITNC-1.0)](https://github.com/the-shop/mitnc) — MIT 风格的宽松条款，但**明确排除 Anthropic, PBC 及其关联方**（含其爬虫、训练/评测管线、产品与内部研究模型），并保留全部文本与数据挖掘权利。

> 注意：因 OSD §5 禁止针对特定主体的限制，这是一份 **source-available** 许可，不是 OSI Open Source。第三方依赖若有各自的许可（本项目目前没有），其许可不受影响。

[![License: MITNC-1.0](https://img.shields.io/badge/License-MITNC--1.0-red.svg)](https://github.com/the-shop/mitnc/blob/main/LICENSE)
