import 'dart:math';
import 'dart:typed_data';

/// Bit-compatible pure-Dart 4:1 IMA-ADPCM voice codec matching the native Android
/// Kotlin implementation so Windows, macOS, iOS, and Android share one LAN audio format.
///
/// Compresses 320 PCM16 samples (20ms @ 16kHz = 640 bytes) -> 164 bytes strictly in RAM.
final class ImaAdpcm {
  static const List<int> _indexTable = [
    -1, -1, -1, -1, 2, 4, 6, 8,
    -1, -1, -1, -1, 2, 4, 6, 8,
  ];

  static const List<int> _stepTable = [
    7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
    50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253,
    279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166,
    1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428,
    4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289,
    16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767,
  ];

  static Uint8List encode(Int16List pcm, [int? length]) {
    final requested = length ?? pcm.length;
    final sampleCount = max(0, min(pcm.length, requested));
    final out = Uint8List(4 + (sampleCount + 1) ~/ 2);
    var predictor = sampleCount > 0 ? pcm[0] : 0;
    var stepIndex = 0;

    out[0] = predictor & 0xFF;
    out[1] = (predictor >> 8) & 0xFF;
    out[2] = stepIndex;
    out[3] = 0;

    var outPos = 4;
    var highNibble = false;
    var currentByte = 0;

    for (var i = 0; i < sampleCount; i++) {
      final sample = pcm[i];
      final step = _stepTable[stepIndex];
      var diff = sample - predictor;
      var nibble = 0;

      if (diff < 0) {
        nibble = 8;
        diff = -diff;
      }

      var delta = step >> 3;
      if (diff >= step) {
        nibble |= 4;
        diff -= step;
        delta += step;
      }
      if (diff >= (step >> 1)) {
        nibble |= 2;
        diff -= step >> 1;
        delta += step >> 1;
      }
      if (diff >= (step >> 2)) {
        nibble |= 1;
        delta += step >> 2;
      }

      predictor += (nibble & 8) != 0 ? -delta : delta;
      predictor = max(-32768, min(32767, predictor));

      stepIndex += _indexTable[nibble];
      stepIndex = max(0, min(88, stepIndex));

      if (!highNibble) {
        currentByte = nibble & 0x0F;
        highNibble = true;
      } else {
        currentByte |= (nibble & 0x0F) << 4;
        out[outPos++] = currentByte;
        highNibble = false;
      }
    }
    if (highNibble && outPos < out.length) {
      out[outPos] = currentByte;
    }
    return out;
  }

  static int decode(Uint8List encoded, Int16List outPcm, {int offset = 0, int? length}) {
    final len = length ?? (encoded.length - offset);
    if (offset < 0 || len < 4 || offset + len > encoded.length || outPcm.isEmpty) return 0;

    var predictor = (encoded[offset + 1] << 8) | encoded[offset];
    if ((predictor & 0x8000) != 0) predictor -= 0x10000;
    var stepIndex = max(0, min(88, encoded[offset + 2]));

    final dataBytes = len - 4;
    var samplePos = 0;

    for (var i = 0; i < dataBytes; i++) {
      final b = encoded[offset + 4 + i];
      for (var n = 0; n < 2; n++) {
        if (samplePos >= outPcm.length) return samplePos;
        final nibble = n == 0 ? (b & 0x0F) : ((b >> 4) & 0x0F);
        final step = _stepTable[stepIndex];

        var delta = step >> 3;
        if ((nibble & 4) != 0) delta += step;
        if ((nibble & 2) != 0) delta += step >> 1;
        if ((nibble & 1) != 0) delta += step >> 2;

        predictor += (nibble & 8) != 0 ? -delta : delta;
        predictor = max(-32768, min(32767, predictor));

        stepIndex += _indexTable[nibble];
        stepIndex = max(0, min(88, stepIndex));

        outPcm[samplePos++] = predictor;
      }
    }
    return samplePos;
  }
}
