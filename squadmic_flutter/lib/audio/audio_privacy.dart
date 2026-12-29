import 'dart:typed_data';

/// Strict privacy enforcement helper shared across Windows, Android, iOS, and macOS.
///
/// SquadMic processes all voice frames strictly in ephemeral RAM buffers and NEVER
/// writes audio samples, recordings, or diagnostic dumps to disk.
final class EphemeralAudioGuard {
  static const bool savesAudioToDisk = false;
  static const String privacyPolicy =
      'All voice audio stays strictly in volatile RAM and is wiped immediately after use. Zero audio files are saved.';

  /// Overwrites raw PCM samples with zeros after encoding or playback.
  static void wipePcm(Int16List buffer) {
    buffer.fillRange(0, buffer.length, 0);
  }

  /// Overwrites compressed audio packet bytes with zeros after send/decode.
  static void wipeBytes(Uint8List buffer) {
    buffer.fillRange(0, buffer.length, 0);
  }
}

/// Cross-platform audio engine interface.
///
/// Implementations on Android/iOS/Windows/macOS bind OS-native low-latency audio
/// (AEC/NS/AGC + Opus/WebRTC or IMA-ADPCM UDP) strictly in memory.
abstract interface class VoiceAudioEngine {
  Future<void> start(String selfPeerId);
  void setMuted(bool muted);
  void setDeafened(bool deafened);
  void setPeerVolume(String peerId, double volume);
  Future<void> release();
}
