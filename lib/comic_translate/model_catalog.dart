/// One pinned model file. URLs always use a 40-hex commit, never a branch.
class ComicModelFile {
  const ComicModelFile({
    required this.id,
    required this.repo,
    required this.commit,
    required this.remotePath,
    required this.fileName,
    required this.size,
    required this.sha256,
  });

  /// Stable id, also used in native `NOT_READY` `details.missing`.
  final String id;
  final String repo;
  final String commit;
  final String remotePath;

  /// Name inside the models directory (`noBackupFilesDir/comic/models`).
  final String fileName;
  final int size;
  final String sha256;

  Uri get url =>
      Uri.parse('https://huggingface.co/$repo/resolve/$commit/$remotePath');
}

/// Files of the Japanese pipeline (detector + manga-ocr). Sizes and SHA-256 were
/// checked by downloading each file and against the Hugging Face LFS metadata.
abstract final class ComicModelCatalog {
  static const detectorCommit = '16e8a622f91fabc6b5b65c96d32d1183f8843546';
  static const mangaOcrCommit = 'e8b27bbd3f424fe3877e0bda704d6a920e4f0a33';

  static const detector = ComicModelFile(
    id: 'detector',
    repo: 'ogkalu/comic-text-and-bubble-detector',
    commit: detectorCommit,
    remotePath: 'detector-v4-s_int8.onnx',
    fileName: 'detector-v4-s_int8.onnx',
    size: 11120765,
    sha256: '5fe9e4f576e49d4e7e8b0e029d6d3cdc252abd4694113e1cae120e62c931ea79',
  );

  static const ocrEncoder = ComicModelFile(
    id: 'ocr_ja_encoder',
    repo: 'l0wgear/manga-ocr-2025-onnx',
    commit: mangaOcrCommit,
    remotePath: 'encoder_model.onnx',
    fileName: 'manga-ocr-encoder.onnx',
    size: 22356885,
    sha256: 'f87668ae0f62d6f032dac6b213e8c0fea84cd15895ac8cab624cc9a2f49d4a27',
  );

  static const ocrDecoder = ComicModelFile(
    id: 'ocr_ja_decoder',
    repo: 'l0wgear/manga-ocr-2025-onnx',
    commit: mangaOcrCommit,
    remotePath: 'decoder_model.onnx',
    fileName: 'manga-ocr-decoder.onnx',
    size: 118053454,
    sha256: '6b1fb216d542c4b2a4fa5b9d7ae3522081eb85fb959d2cecd28055af956a8a5e',
  );

  static const ocrVocab = ComicModelFile(
    id: 'ocr_ja_vocab',
    repo: 'l0wgear/manga-ocr-2025-onnx',
    commit: mangaOcrCommit,
    remotePath: 'vocab.txt',
    fileName: 'manga-ocr-vocab.txt',
    size: 24072,
    sha256: '344fbb6b8bf18c57839e924e2c9365434697e0227fac00b88bb4899b78aa594d',
  );

  static const files = [detector, ocrEncoder, ocrDecoder, ocrVocab];

  static int get totalBytes => files.fold(0, (sum, f) => sum + f.size);
}
