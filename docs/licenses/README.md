# 许可与第三方声明

项目采用 [AGPL-3.0-only](../../LICENSE)。分发构建时应提供对应源码和适用的第三方声明。

- [Telegram 客户端依赖](telegram-dependencies.txt)：生成的 Telegram 源插件使用的依赖及声明。
- [MTProto 核心](mtproto-core.txt)：相关核心代码的许可说明。
- [EhTagTranslation](ehtagtranslation.txt)：标签翻译数据的许可文本。
- [OpenCC](opencc.txt)：汉字转换数据的来源与许可。
- [漫画翻译](COMIC_TRANSLATE.md)：漫画页翻译（仅 Android）的第三方声明：Panelglass 衍生代码（Apache-2.0）、按需下载的检测与 OCR 模型（固定提交与 SHA-256）、Pillow 预处理算法（MIT-CMU / HPND）、ONNX Runtime（MIT）及 Google 翻译服务说明。
- [ONNX Runtime 第三方声明](ONNXRUNTIME_THIRD_PARTY_NOTICES.txt)：`onnxruntime` 1.22.0 自带的 `ThirdPartyNotices.txt`（LF）。
- [Apache-2.0 全文](Apache-2.0.txt)：Panelglass 衍生文件适用的 Apache License 2.0。

[演示素材署名](../media/CREDITS.md)列出界面展示素材和音效的来源。Flutter 依赖声明由构建工具汇总到应用的“开源许可证”页面。`docs/licenses/` 整个目录随安装包打包（`pubspec.yaml` 声明），但页面只显示 `lib/main.dart` 的 `LicenseRegistry` 中登记的条目，新增许可文件须同时在那里登记。源站内容及服务不因客户端许可而获得转载授权。
