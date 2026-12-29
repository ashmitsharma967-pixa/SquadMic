import 'dart:math';
import 'models.dart';

final class PartyProtocol {
  static const String _codeAlphabet = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';
  static final Random _rng = Random.secure();
  static final RegExp _controlAndBidi = RegExp(
    r'[\u0000-\u001F\u007F-\u009F\u200B-\u200F\u202A-\u202E\u2066-\u2069]+',
  );

  static String generatePartyCode([int length = 6]) {
    final buf = StringBuffer();
    for (var i = 0; i < length; i++) {
      buf.write(_codeAlphabet[_rng.nextInt(_codeAlphabet.length)]);
    }
    return buf.toString();
  }

  static String generatePeerId() {
    final bytes = List<int>.generate(8, (_) => _rng.nextInt(256));
    return bytes.map((b) => b.toRadixString(16).padLeft(2, '0')).join();
  }

  static String normalizeCode(String raw) {
    final clean = raw.toUpperCase().replaceAll(RegExp(r'[^A-Z0-9]'), '');
    return clean.length > 6 ? clean.substring(0, 6) : clean;
  }

  static String sanitizeName(String raw) {
    final clean = raw
        .replaceAll(_controlAndBidi, ' ')
        .replaceAll(RegExp(r'\s+'), ' ')
        .trim();
    if (clean.isEmpty) return 'Player';
    // Truncate by Unicode runes so emoji surrogate pairs are never split
    return String.fromCharCodes(clean.runes.take(20));
  }

  static bool isRfc1918Ipv4(String ip) {
    final parts = ip.split('.');
    if (parts.length != 4) return false;
    final o0 = int.tryParse(parts[0]);
    final o1 = int.tryParse(parts[1]);
    final o2 = int.tryParse(parts[2]);
    final o3 = int.tryParse(parts[3]);
    if (o0 == null || o1 == null || o2 == null || o3 == null) return false;
    if (o0 < 0 || o0 > 255 || o1 < 0 || o1 > 255 || o2 < 0 || o2 > 255 || o3 < 0 || o3 > 255) {
      return false;
    }
    return o0 == 10 || (o0 == 192 && o1 == 168) || (o0 == 172 && o1 >= 16 && o1 <= 31);
  }

  static String stripIpv4MappedPrefix(String? ip) {
    final raw = (ip ?? '').trim();
    return raw.toLowerCase().startsWith('::ffff:') ? raw.substring(7) : raw;
  }

  /// Deterministic host election shared across server, Android Kotlin, and Flutter (all OSes):
  /// lowest (joinSeq, peerId) among surviving peers is ALWAYS elected the next host.
  static PeerMember? electNextHost(Iterable<PeerMember> members, {String? excludePeerId}) {
    PeerMember? winner;
    for (final m in members) {
      if (excludePeerId != null && m.peerId == excludePeerId) continue;
      if (winner == null ||
          m.joinSeq < winner.joinSeq ||
          (m.joinSeq == winner.joinSeq && m.peerId.compareTo(winner.peerId) < 0)) {
        winner = m;
      }
    }
    return winner;
  }
}

abstract interface class SignalingTransport {
  Future<void> createParty(String displayName);
  Future<void> joinParty(String code, String displayName, {String? preferredHostIp});
  Future<void> leaveParty();
  void updateState({required bool isMuted, required bool isDeafened, required bool isSpeaking});
  void sendSignal(String targetPeerId, String signalType, Map<String, dynamic> payload);
  void kickPeer(String targetPeerId);
  void setPartyLocked(bool locked);
  Future<void> close();
}

abstract class SignalingListener {
  void onPartyJoined(String selfPeerId, PartySnapshot snapshot) {}
  void onMemberJoined(PeerMember member, PartySnapshot snapshot) {}
  void onMemberLeft(String peerId, String reason, PartySnapshot snapshot) {}
  void onMemberUpdated(PeerMember member) {}
  void onHostChanged(String newHostPeerId, String previousHostPeerId, int epoch) {}
  void onHostMigrating(String newHostName) {}
  void onPartyLockChanged(bool locked) {}
  void onSignal(String fromPeerId, String signalType, Map<String, dynamic> payload) {}
  void onKicked(String reason) {}
  void onError(String code, String message) {}
  void onDisconnected(String reason) {}
  void onLanPartiesDiscovered(List<DiscoveredLanParty> parties) {}
}
