enum ConnectionMode { internet, lan }

enum ConnectionStatus {
  idle,
  connecting,
  connected,
  migratingHost,
  reconnecting,
  error,
}

class PeerMember {
  const PeerMember({
    required this.peerId,
    required this.displayName,
    required this.joinSeq,
    this.isHost = false,
    this.isMuted = false,
    this.isDeafened = false,
    this.isSpeaking = false,
    this.hostAddress,
    this.volume = 1.0,
  });

  final String peerId;
  final String displayName;
  final int joinSeq;
  final bool isHost;
  final bool isMuted;
  final bool isDeafened;
  final bool isSpeaking;
  final String? hostAddress;
  final double volume;

  PeerMember copyWith({
    bool? isHost,
    bool? isMuted,
    bool? isDeafened,
    bool? isSpeaking,
    String? hostAddress,
    double? volume,
  }) {
    return PeerMember(
      peerId: peerId,
      displayName: displayName,
      joinSeq: joinSeq,
      isHost: isHost ?? this.isHost,
      isMuted: isMuted ?? this.isMuted,
      isDeafened: isDeafened ?? this.isDeafened,
      isSpeaking: isSpeaking ?? this.isSpeaking,
      hostAddress: hostAddress ?? this.hostAddress,
      volume: volume ?? this.volume,
    );
  }

  Map<String, dynamic> toJson(String hostPeerId) => {
        'peerId': peerId,
        'displayName': displayName,
        'joinSeq': joinSeq,
        'isHost': peerId == hostPeerId,
        'isMuted': isMuted,
        'isDeafened': isDeafened,
        'isSpeaking': isSpeaking,
        if (hostAddress != null) 'hostAddress': hostAddress,
      };

  factory PeerMember.fromJson(Map<String, dynamic> json) {
    final addr = json['hostAddress'] as String?;
    return PeerMember(
      peerId: (json['peerId'] ?? '') as String,
      displayName: (json['displayName'] ?? 'Player') as String,
      joinSeq: (json['joinSeq'] as num?)?.toInt() ?? 0,
      isHost: (json['isHost'] as bool?) ?? false,
      isMuted: (json['isMuted'] as bool?) ?? false,
      isDeafened: (json['isDeafened'] as bool?) ?? false,
      isSpeaking: (json['isSpeaking'] as bool?) ?? false,
      hostAddress: (addr != null && addr.isNotEmpty) ? addr : null,
    );
  }
}

class DiscoveredLanParty {
  const DiscoveredLanParty({
    required this.code,
    required this.hostName,
    required this.hostIp,
    required this.tcpPort,
    required this.memberCount,
    required this.maxPeers,
    required this.locked,
    required this.epoch,
    required this.lastSeenMs,
  });

  final String code;
  final String hostName;
  final String hostIp;
  final int tcpPort;
  final int memberCount;
  final int maxPeers;
  final bool locked;
  final int epoch;
  final int lastSeenMs;
}

class PartySnapshot {
  const PartySnapshot({
    required this.code,
    required this.locked,
    required this.hostPeerId,
    required this.epoch,
    required this.maxPeers,
    required this.members,
  });

  final String code;
  final bool locked;
  final String hostPeerId;
  final int epoch;
  final int maxPeers;
  final List<PeerMember> members;

  Map<String, dynamic> toJson() => {
        'code': code,
        'locked': locked,
        'hostPeerId': hostPeerId,
        'epoch': epoch,
        'maxPeers': maxPeers,
        'members': members.map((m) => m.toJson(hostPeerId)).toList(),
      };

  factory PartySnapshot.fromJson(Map<String, dynamic> json) {
    final rawMembers = (json['members'] as List<dynamic>?) ?? const [];
    final members = rawMembers
        .whereType<Map<String, dynamic>>()
        .map(PeerMember.fromJson)
        .toList()
      ..sort((a, b) => a.joinSeq.compareTo(b.joinSeq));
    return PartySnapshot(
      code: (json['code'] ?? '') as String,
      locked: (json['locked'] as bool?) ?? false,
      hostPeerId: (json['hostPeerId'] ?? '') as String,
      epoch: (json['epoch'] as num?)?.toInt() ?? 1,
      maxPeers: (json['maxPeers'] as num?)?.toInt() ?? PartyConstants.maxPeers,
      members: members,
    );
  }
}

final class PartyConstants {
  static const int maxPeers = 8;
  static const int lanTcpPort = 45890;
  static const int lanDiscoveryPort = 45891;
  static const int lanAudioPort = 45892;
  static const String lanBeaconMagic = 'SQUADMIC_LAN_V1';
}
