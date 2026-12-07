import 'package:flutter/foundation.dart';

/// 能力只描述已接入的实现，不以宿主目录存在作为支持依据。
abstract final class PlatformCapabilities {
  static bool get secureScreen =>
      !kIsWeb && defaultTargetPlatform == TargetPlatform.android;

  static bool get volumeKeyPaging =>
      !kIsWeb && defaultTargetPlatform == TargetPlatform.android;

  static bool get screenBrightness => !kIsWeb && _mobile;

  static bool get desktop => false;

  static bool get nativeVideo => !kIsWeb && _mobile;

  static bool get photoLibrary => !kIsWeb && _mobile;

  /// On-device comic page translation (Android main engine). Turns false once the
  /// `hentai_park/comic` channel is found missing.
  static bool get comicTranslation =>
      !kIsWeb &&
      defaultTargetPlatform == TargetPlatform.android &&
      !_comicChannelMissing;

  static bool _comicChannelMissing = false;

  /// Called by the comic service when the channel answers MissingPluginException.
  static void markComicTranslationUnavailable() => _comicChannelMissing = true;

  static bool get _mobile =>
      defaultTargetPlatform == TargetPlatform.android ||
      defaultTargetPlatform == TargetPlatform.iOS;
}
