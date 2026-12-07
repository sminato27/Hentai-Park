# 漫画翻译：第三方许可与声明

本文件列出漫画页翻译（仅 Android，见[开发说明](../DEVELOPMENT.md#漫画页翻译)）用到的第三方代码、模型、运行库与外部服务。项目本身仍为 [AGPL-3.0-only](../../LICENSE)。

目录：[Panelglass](#panelglass代码衍生apache-20) · [下载的模型](#下载的模型) · [PaddleOCR / PP-OCRv5](#paddleocr--pp-ocrv5apache-20) · [Pillow](#pillow预处理算法mit-cmu--hpnd) · [ONNX Runtime](#onnx-runtimemit) · [Google 翻译（第三方服务）](#google-翻译第三方服务) · [未纳入的内容](#未纳入的内容)

## Panelglass（代码衍生，Apache-2.0）

Parts of the Kotlin code in this app are derived from **Panelglass** (https://github.com/smnexstudio/Panelglass), Copyright 2026 smnexstudio, licensed under the **Apache License, Version 2.0**. 源码取自 Panelglass 提交 `cb915b9eb80dd1fb94a92ca731b3526a30859001`。Apache-2.0 全文见 [Apache-2.0.txt](Apache-2.0.txt)（与 Panelglass 仓库根目录的 `LICENSE` 一致，仅将换行统一为 LF）。

### 衍生文件与修改说明

下列文件位于 `android/app/src/main/kotlin/com/hentaipark/hentai_park/comic/core/`。每个文件的头部保留了 Panelglass 的来源、版权与 Apache-2.0 声明，并写明 “Modified by the HentaiPark authors (2026)”。这些文件均为**修改后的衍生版本**，不是 Panelglass 的原文件。

| HentaiPark 文件 | 来源（Panelglass，`core/` 下） | 主要修改 |
| --- | --- | --- |
| `Raster.kt` | `ocr/.../raster/Raster.kt`；`model/.../Geometry.kt` 中的 `GlyphMask` | 页面改为按块读写的 `Raster` 接口；内存栅格改名 `IntRaster`；包名与名称变更；只保留本功能用到的部分 |
| `Geometry.kt` | `model/.../Geometry.kt` 中的 `IntRect`；`model/.../TextNorm.kt` 的字符判断 | 改名 `Box`；去掉序列化；加入 HentaiPark 的区域契约（`Region`、`RegionKind`、`ReadState`、`CropRecognizer`、`TextPainter`） |
| `Ort.kt` | `ocr/.../OrtCpu.kt` | 会话选项（关闭 CPU arena 与内存模式、线程数 min(4, 核数)）；通过 `RunOptions.setTerminate` 支持取消 |
| `Detector.kt` | `ocr/.../ComicTextDetector.kt`；`ocr/.../TextDetector.kt` | 去掉 `android.*`、ML Kit 兜底、第二检测器、Hilt 与协程；模型从已下载文件打开；640×640 输入直接从分块栅格按面积平均得到；可取消 |
| `MangaOcr.kt` | `ocr/.../MangaOcrRecognizer.kt` | 去掉 `android.*`、协程与 Hilt；预处理改为对 Pillow `convert("L")` 与双线性缩放的逐位移植（与 Hugging Face 处理器一致）；会话按需从文件打开；可取消 |
| `RegionClusterer.kt` | `ocr/.../RegionClusterer.kt` | 改用核心自己的行与草稿类型；保留识别置信度与字号；中文行拼接时不加空格（`TextNorm.joinZh`） |
| `ReadingOrder.kt` | `ocr/.../RegionClusterer.kt` 中的 `ReadingOrder` | 泛型化；未移植 `PanelCutter`，只按行排序 |
| `RegionBuilder.kt` | `ocr/.../RegionBuilder.kt`；`ocr/.../RegionClassifier.kt`；`pipeline/.../DetectionStage.kt` 中的 `dropNested`、`mergeSameBalloon` | 核心草稿类型；按块读取栅格；去掉整页 ML Kit 文本行 |
| `Eraser.kt` | `render/.../TextEraser.kt` | 参数改为 `EraseTarget`；作用于 `IntRaster`；加权中位数不分配对象；气泡内空洞只在文字框附近填充 |
| `Fit.kt` | `render/.../BalloonFit.kt`；`render/.../TextFit.kt`；`render/.../RegionRenderer.kt` 中的 `longestRun`、`panelInk` | `TextFit` 通过 `TextPainter` 接口测量，不再用 `StaticLayout`；只保留 `BalloonFit.shape` |
| `Pipeline.kt` | `ocr/.../ComicTextDetector.kt` 的检测流程；`pipeline/.../DetectionStage.kt`；`render/.../RegionRenderer.kt` 的逐区域布局 | 同步、可取消、作用于分块栅格的单一流水线；区域序列化后经 Flutter 通道传递；整页原地擦除与排字（先全部擦除，再布局，再绘制）；无 ML Kit、分格切割、拟声词排字与 LaMa |

`Raster.kt` 的 `Resample` 与 `MangaOcr.kt` 的预处理是对 Pillow 的 `convert("L")` 与双线性缩放（`precompute_coeffs`、`normalize_coeffs_8bpc`）的逐位复现，以便与 manga-ocr 的训练预处理一致。应用不包含 Pillow 的库或源码文件；因这两处复现了 Pillow 的算法，其版权与许可声明见下文 [Pillow](#pillow预处理算法mit-cmu--hpnd)。

### 不是 Panelglass 衍生的文件

`comic/core/` 下的 `Cancel.kt`、`ComicEngine.kt`、`Compose.kt`、`ModelPaths.kt`、`PpOcr.kt`、`RegionCodec.kt`，`comic/android/` 下的全部文件，以及 `lib/comic_translate/` 与相关界面，是 HentaiPark 自己编写的，随项目以 AGPL-3.0-only 发布。其中 `PpOcr.kt`（中文 OCR）是 HentaiPark 对 PaddleOCR 公开的推理步骤（DB 文字检测、框外扩、CTC 贪心解码）的自有实现，不是 PaddleOCR 或 Panelglass 的衍生代码，未复制二者的源码。HentaiPark 没有移植 Panelglass 的 ML Kit、LaMa、PanelCutter、MissedTextDetector、本地 LLM、Studio、Hilt 与 Compose 代码，也没有包含 Panelglass 的字体、PP-OCR 模型或二进制资源。

### Panelglass NOTICE（节选）

Apache-2.0 第 4(d) 条要求保留 NOTICE 中的归属声明。以下为 Panelglass 仓库 `NOTICE` 在上述提交的节选（原文，英文）。与本应用无关的条目（PP-OCR 检测器、字体、Studio 字体、文档示例漫画、归档库、屏蔽列表）未随本应用分发，因此未收录；完整内容见 Panelglass 仓库的 `NOTICE`。

```text
Panelglass
Copyright 2026 smnexstudio

This product is licensed under the Apache License, Version 2.0 (see LICENSE).
That licence covers the Panelglass source code and documentation. The
third-party files below are included in this repository under their own terms
and are NOT covered by it.

-------------------------------------------------------------------------------
Comic text and bubble detector
  core/ocr/src/main/assets/detector-v4-s_int8.onnx
  ogkalu/comic-text-and-bubble-detector (RT-DETR-v2), https://huggingface.co/ogkalu
  Licensed under the Apache License, Version 2.0.

-------------------------------------------------------------------------------
Models downloaded at runtime (not included in this repository) keep their own
licences: manga-ocr (Apache-2.0), LaMa (Carve/LaMa-ONNX, Apache-2.0),
Qwen2.5-1.5B-Instruct (Apache-2.0) and
Gemma 4 E2B (Gemma Terms of Use). Libraries are listed in
gradle/libs.versions.toml and keep their own licences.
```

HentaiPark 只使用其中的检测器与 manga-ocr；LaMa、Qwen 与 Gemma 不使用，也不下载。Panelglass 的 `LICENSES.md` 把 manga-ocr 记为 “by Maciej Budyś (ONNX export by l0wgear): Apache License 2.0”。

## 下载的模型

模型不在仓库和安装包内，分为两个包：基础包（检测器与日文 OCR，下表前四行）和可选的中文识别包（PP-OCRv5，下表后三行）。用户在“漫画翻译”设置或阅读器面板中确认后才从 Hugging Face 下载，保存到 `noBackupFilesDir/comic/models`。每个 URL 固定到 40 位提交，下载与载入前都校验大小和 SHA-256。下列值与 [`lib/comic_translate/model_catalog.dart`](../../lib/comic_translate/model_catalog.dart) 及 `comic/core/ModelPaths.kt` 一致；它们同时与 Hugging Face 的 LFS 元数据、实际下载后的 `Get-FileHash` 结果及 Panelglass 的记录相符。

| 作用 | 仓库与提交 | 文件（应用内保存名） | 字节数 | SHA-256 |
| --- | --- | --- | --- | --- |
| 气泡与文字检测 | `ogkalu/comic-text-and-bubble-detector`，`16e8a622f91fabc6b5b65c96d32d1183f8843546` | `detector-v4-s_int8.onnx`（同名） | 11120765 | `5fe9e4f576e49d4e7e8b0e029d6d3cdc252abd4694113e1cae120e62c931ea79` |
| 日文 OCR 编码器 | `l0wgear/manga-ocr-2025-onnx`，`e8b27bbd3f424fe3877e0bda704d6a920e4f0a33` | `encoder_model.onnx`（`manga-ocr-encoder.onnx`） | 22356885 | `f87668ae0f62d6f032dac6b213e8c0fea84cd15895ac8cab624cc9a2f49d4a27` |
| 日文 OCR 解码器 | 同上 | `decoder_model.onnx`（`manga-ocr-decoder.onnx`） | 118053454 | `6b1fb216d542c4b2a4fa5b9d7ae3522081eb85fb959d2cecd28055af956a8a5e` |
| 日文 OCR 词表 | 同上 | `vocab.txt`（`manga-ocr-vocab.txt`） | 24072 | `344fbb6b8bf18c57839e924e2c9365434697e0227fac00b88bb4899b78aa594d` |
| 中文 OCR 检测（可选包） | `webnn/PP-OCRv5-ONNX`，`006b4419a415072fbb16a1d7d0d8548f789a8fae` | `ch_PP-OCRv5_det.onnx`（`ppocr-v5-det.onnx`） | 4748769 | `d7fe3ea74652890722c0f4d02458b7261d9f5ae6c92904d05707c9eb155c7924` |
| 中文 OCR 识别（可选包） | 同上 | `ch_PP-OCRv5_rec.onnx`（`ppocr-v5-rec.onnx`） | 16517247 | `bf66820f48fa99f779974c4df78e5274a9d8e0458c4137e8c5357e40e2c3faf2` |
| 中文 OCR 字典（可选包） | 同上 | `ch_PP-OCRv5_dict.txt`（`ppocr-v5-dict.txt`） | 74012 | `d1979e9f794c464c0d2e0b70a7fe14dd978e9dc644c0e71f14158cdf8342af1b` |

下载地址形如 `https://huggingface.co/<仓库>/resolve/<提交>/<文件>`；重定向只允许 `huggingface.co`、`*.huggingface.co` 与 `*.hf.co`，仅 HTTPS，不带凭据，最多 5 跳。基础包四个文件合计约 152 MB（151,555,176 字节）；中文包三个文件合计 21,340,028 字节。

### 气泡与文字检测器（Apache-2.0）

- 来源：`ogkalu/comic-text-and-bubble-detector`。模型卡声明 `license: apache-2.0`，描述为在约 1.1 万张漫画、条漫、国漫与西方漫画图像上微调的 RT-DETR-v2 r50vd，类别为 0（气泡）、1（气泡内文字）、2（自由文字）。
- 使用的 `detector-v4-s_int8.onnx` 是同一仓库中发布的 INT8 文件，与 `detector.onnx`、`detector_int8.onnx` 并列。模型卡没有说明量化方式；这是该仓库提供的文件，HentaiPark 没有自行转换。Panelglass 打包的同名文件与此文件的 SHA-256 相同。

### manga-ocr（原项目 Apache-2.0；ONNX 导出仓库未声明许可）

- 原项目：`kha-white/manga-ocr-base`（Maciej Budyś），模型卡声明 `apache-2.0`，训练数据为 **Manga109-s** 与合成数据。`jzhang533/manga-ocr-base-2025`（提交 `1e64d5beb41ee6bee72c200838ddb93ad541482a`）在其基础上继续训练，模型卡声明 `apache-2.0`。
- 实际下载的文件来自 `l0wgear/manga-ocr-2025-onnx`，据其模型卡由 Hugging Face Optimum 从 `jzhang533/manga-ocr-base-2025` 转换。**该仓库的模型卡没有声明许可**（卡片元数据只有 `language`、`tags` 与 `datasets: manga109s`）。HentaiPark 与 Panelglass 一样把它视为上游 Apache-2.0 模型的导出，但这是依据上游许可与转换关系作出的判断，不是该仓库作者的明示授权。
- Manga109-s 是训练数据的来源之一。Manga109 数据集有自己的使用条款；本应用不包含也不分发该数据集，只在运行时使用已训练好的模型。是否适合商业使用，使用者需自行核对 Manga109 的条款。

### PaddleOCR / PP-OCRv5（Apache-2.0）

- 模型：PaddleOCR 的 PP-OCRv5 mobile 文字检测与识别模型及字符字典，作者为 PaddlePaddle / PaddleOCR 团队（https://github.com/PaddlePaddle/PaddleOCR），项目许可为 **Apache License 2.0**。
- 实际下载的文件来自 `webnn/PP-OCRv5-ONNX`（提交 `006b4419a415072fbb16a1d7d0d8548f789a8fae`），这是**第三方对上游模型的 ONNX 转换**，不是 PaddleOCR 官方发布。该仓库在上述提交的模型卡（`README.md`）只有元数据 `license: apache-2.0`，没有其他说明；HentaiPark 把它视为上游 Apache-2.0 模型的转换件。
- 应用只在用户确认后下载这三个文件，不随安装包分发；下载地址、重定向限制与校验方式与上面其他模型相同。
- `comic/core/PpOcr.kt` 是 HentaiPark 自己对 PaddleOCR 公开的推理步骤的实现，不含 PaddleOCR 或 Panelglass 的源码，也不是 Panelglass 的衍生文件。

## Pillow（预处理算法，MIT-CMU / HPND）

`comic/core/Raster.kt`（`Resample`）与 `comic/core/MangaOcr.kt`（预处理）逐位复现了 Pillow 的 `Image.convert("L")` 灰度转换与双线性缩放（`precompute_coeffs`、`normalize_coeffs_8bpc`）。应用不包含 Pillow 的库或源码文件。Pillow 的许可在其 `LICENSE` 中称为 MIT-CMU License（SPDX `MIT-CMU`，早期以 HPND 标注）。以下为 Pillow 13.0.0 发行包 `LICENSE` 中 PIL/Pillow 本身的版权与许可声明（原文，英文）；同一文件后面列出的打包依赖库（brotli、freetype 等）不属于这两处复现，未收录。

```text
The Python Imaging Library (PIL) is

    Copyright © 1997-2011 by Secret Labs AB
    Copyright © 1995-2011 by Fredrik Lundh and contributors

Pillow is the friendly PIL fork. It is

    Copyright © 2010 by Jeffrey 'Alex' Clark and contributors

Like PIL, Pillow is licensed under the open source MIT-CMU License:

By obtaining, using, and/or copying this software and/or its associated
documentation, you agree that you have read, understood, and will comply
with the following terms and conditions:

Permission to use, copy, modify and distribute this software and its
documentation for any purpose and without fee is hereby granted,
provided that the above copyright notice appears in all copies, and that
both that copyright notice and this permission notice appear in supporting
documentation, and that the name of Secret Labs AB or the author not be
used in advertising or publicity pertaining to distribution of the software
without specific, written prior permission.

SECRET LABS AB AND THE AUTHOR DISCLAIMS ALL WARRANTIES WITH REGARD TO THIS
SOFTWARE, INCLUDING ALL IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS.
IN NO EVENT SHALL SECRET LABS AB OR THE AUTHOR BE LIABLE FOR ANY SPECIAL,
INDIRECT OR CONSEQUENTIAL DAMAGES OR ANY DAMAGES WHATSOEVER RESULTING FROM
LOSS OF USE, DATA OR PROFITS, WHETHER IN AN ACTION OF CONTRACT, NEGLIGENCE
OR OTHER TORTIOUS ACTION, ARISING OUT OF OR IN CONNECTION WITH THE USE OR
PERFORMANCE OF THIS SOFTWARE.
```

## ONNX Runtime（MIT）

- 库：`com.microsoft.onnxruntime:onnxruntime-android:1.22.0`（`android/app/build.gradle.kts`），Microsoft。该版本的 Maven POM 声明 “MIT License”（https://opensource.org/licenses/MIT）。
- 用途：在设备上运行检测器与 OCR 模型。`libonnxruntime.so` 与 `libonnxruntime4j_jni.so` 随各 ABI 的 APK 分发。

```text
MIT License

Copyright (c) Microsoft Corporation

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

- 上面的许可原文与版权行 `Copyright (c) Microsoft Corporation` 取自同版本官方发行包 `onnxruntime` 1.22.0（Python wheel）中的 `LICENSE`，逐字一致。`onnxruntime-android-1.22.0.aar` 与 `onnxruntime-1.22.0.jar` 内都没有 `LICENSE` 文件；AAR 自带的头文件（如 `headers/onnxruntime_c_api.h`）写明 `Copyright (c) Microsoft Corporation. All rights reserved. Licensed under the MIT License.`。
- ONNX Runtime 第三方声明：[ONNXRUNTIME_THIRD_PARTY_NOTICES.txt](ONNXRUNTIME_THIRD_PARTY_NOTICES.txt)。它是 `onnxruntime-1.22.0.jar`（构建提交 `GIT_COMMIT_ID` 为 `f217402897f40ebba457e2421bc0a4702771968e`）内 `ThirdPartyNotices.txt` 的完整副本，仅将换行统一为 LF；与同版本 Python wheel 中的同名文件内容相同（SHA-256 一致）。AAR 本身不带这份文件。它是 ONNX Runtime 各平台共用的声明，其中部分组件（如 MKL）不一定进入 Android 构建；为免遗漏，全文收录。应用的“开源许可证”页面登记了这份声明。

## Google 翻译（第三方服务）

漫画翻译的文字翻译复用应用已有的 Google 翻译网页接口（`https://translate.googleapis.com/translate_a/single`，`client=gtx`）。

- **发送到 Google 的只有 OCR 识别出的文字**，作为 GET 请求的查询参数；页面图像、原始文件名、站点与作品信息不发送。
- 因此使用该功能时，识别出的对白会离开设备，Google 可能记录这些请求。这是一个非官方的网页端点，不是带合同与配额的 Cloud Translation API；可用性、配额与条款由 Google 决定，可能随时变化或限流（HTTP 429）。
- 文字识别、擦除与排字都在设备上完成。

## 未纳入的内容

- 没有字体文件：译文使用系统的 `Typeface.SANS_SERIF`。
- 没有 ML Kit、LaMa 或任何本地大语言模型。PP-OCRv5 中文模型不随安装包分发，只在用户同意后下载（见[下载的模型](#下载的模型)）。
- 没有随安装包分发的模型文件；模型只在用户同意后下载。
- Panelglass 文档示例所用的 Pepper&Carrot 漫画（CC BY 4.0）不属于本应用；它只在开发验证中使用，样张保存在被 Git 忽略的 `test/` 下，不进入仓库或发布附件。
