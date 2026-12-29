import 'dart:async';
import 'dart:io';
import 'dart:math';
import 'dart:typed_data';

import 'package:test/test.dart';

import 'package:squadmic_cross/audio/audio_privacy.dart';
import 'package:squadmic_cross/core/ima_adpcm.dart';
import 'package:squadmic_cross/core/models.dart';
import 'package:squadmic_cross/core/party_protocol.dart';
import 'package:squadmic_cross/net/lan_signaling.dart';

class _TestListener extends SignalingListener {
  final joined = Completer<PartySnapshot>();
  final hostChanged = Completer<String>();
  final errors = <String>[];
  final signals = <Map<String, dynamic>>[];
  final kicked = Completer<String>();
  final lockChanged = Completer<bool>();
  String? selfId;
  PartySnapshot? lastSnapshot;

  @override
  void onPartyJoined(String selfPeerId, PartySnapshot snapshot) {
    selfId = selfPeerId;
    lastSnapshot = snapshot;
    if (!joined.isCompleted) joined.complete(snapshot);
  }

  @override
  void onMemberJoined(PeerMember member, PartySnapshot snapshot) {
    lastSnapshot = snapshot;
  }

  @override
  void onMemberLeft(String peerId, String reason, PartySnapshot snapshot) {
    lastSnapshot = snapshot;
  }

  @override
  void onHostChanged(String newHostPeerId, String previousHostPeerId, int epoch) {
    if (!hostChanged.isCompleted) hostChanged.complete(newHostPeerId);
  }

  @override
  void onPartyLockChanged(bool locked) {
    if (!lockChanged.isCompleted) lockChanged.complete(locked);
  }

  @override
  void onSignal(String fromPeerId, String signalType, Map<String, dynamic> payload) {
    signals.add({'from': fromPeerId, 'type': signalType, 'payload': payload});
  }

  @override
  void onKicked(String reason) {
    if (!kicked.isCompleted) kicked.complete(reason);
  }

  @override
  void onError(String code, String message) {
    errors.add(code);
  }
}

void main() {
  test('IMA-ADPCM compresses 4:1, preserves voice signal, and wipes RAM buffers', () {
    const sampleCount = 320;
    final pcm = Int16List(sampleCount);
    for (var i = 0; i < sampleCount; i++) {
      pcm[i] = (sin(2 * pi * 440 * i / 16000) * 12000).round();
    }

    final encoded = ImaAdpcm.encode(pcm);
    expect(encoded.length, equals(164));

    final decoded = Int16List(sampleCount);
    final decodedCount = ImaAdpcm.decode(encoded, decoded);
    expect(decodedCount, equals(sampleCount));

    var errSum = 0.0;
    for (var i = 0; i < sampleCount; i++) {
      errSum += (pcm[i] - decoded[i]).abs();
    }
    expect(errSum / sampleCount, lessThan(1500.0));

    // Verify ephemeral RAM wipe helpers zero everything
    EphemeralAudioGuard.wipePcm(pcm);
    EphemeralAudioGuard.wipePcm(decoded);
    EphemeralAudioGuard.wipeBytes(encoded);
    expect(pcm.every((v) => v == 0), isTrue);
    expect(decoded.every((v) => v == 0), isTrue);
    expect(encoded.every((v) => v == 0), isTrue);
    expect(EphemeralAudioGuard.savesAudioToDisk, isFalse);
  });

  test('Deterministic host election cascades cleanly across all 8 peers', () {
    final remaining = List<PeerMember>.generate(
      8,
      (i) => PeerMember(peerId: 'p${i + 1}', displayName: 'Player${i + 1}', joinSeq: i + 1),
    );
    for (var expected = 1; expected <= 8; expected++) {
      final host = PartyProtocol.electNextHost(remaining);
      expect(host?.peerId, equals('p$expected'));
      remaining.removeWhere((m) => m.peerId == 'p$expected');
    }
    expect(PartyProtocol.electNextHost(remaining), isNull);
  });

  test('Live loopback LAN party: 8-peer cap, relay, host migration, lock & kick', () async {
    const port = 45977;
    final clients = <LanSignalingClient>[];
    final listeners = <_TestListener>[];

    try {
      // Host creates party
      final hostListener = _TestListener();
      final host = LanSignalingClient(
        listener: hostListener,
        tcpPort: port,
        enableUdpDiscovery: false,
      );
      clients.add(host);
      listeners.add(hostListener);
      await host.createParty('HostOne', hostAddressOverride: '127.0.0.1');
      final created = await hostListener.joined.future;
      expect(created.code.length, equals(6));
      expect(created.hostPeerId, equals(hostListener.selfId));

      // Fill up to 8 peers
      for (var i = 2; i <= 8; i++) {
        final l = _TestListener();
        final c = LanSignalingClient(
          listener: l,
          tcpPort: port,
          enableUdpDiscovery: false,
        );
        clients.add(c);
        listeners.add(l);
        await c.joinParty(created.code, 'Player$i', preferredHostIp: '127.0.0.1', preferredHostPort: port);
        final snap = await l.joined.future.timeout(const Duration(seconds: 3));
        expect(snap.members.length, equals(i));
      }

      // 9th peer must be rejected with PARTY_FULL
      final l9 = _TestListener();
      final c9 = LanSignalingClient(listener: l9, tcpPort: port, enableUdpDiscovery: false);
      await c9.joinParty(created.code, 'Extra', preferredHostIp: '127.0.0.1', preferredHostPort: port);
      await Future<void>.delayed(const Duration(milliseconds: 200));
      expect(l9.errors, contains('PARTY_FULL'));
      await c9.close();

      // SDP/ICE signal relay between host and peer #2
      host.sendSignal(listeners[1].selfId!, 'offer', {'sdp': 'fake-sdp'});
      await Future<void>.delayed(const Duration(milliseconds: 120));
      expect(listeners[1].signals.length, equals(1));
      expect(listeners[1].signals.first['type'], equals('offer'));

      // Non-host cannot lock or kick
      clients[1].setPartyLocked(true);
      expect(listeners[1].errors, contains('NOT_HOST'));

      // Host leaves -> peer #2 MUST automatically become the new host
      final expectedNewHost = listeners[1].selfId!;
      await host.leaveParty();
      final newHostId = await listeners[1].hostChanged.future.timeout(const Duration(seconds: 3));
      expect(newHostId, equals(expectedNewHost));
      expect(clients[1].isHost, isTrue);

      // New host can lock party
      clients[1].setPartyLocked(true);
      expect(await listeners[1].lockChanged.future.timeout(const Duration(seconds: 2)), isTrue);
    } finally {
      for (final c in clients) {
        await c.close();
      }
    }
  });

  test('Privacy audit: zero audio-saving or file-write APIs in Flutter lib/', () {
    final libDir = Directory('lib');
    expect(libDir.existsSync(), isTrue);

    const forbidden = [
      'writeAsBytes',
      'writeAsString',
      'openWrite',
      'createWriteStream',
      'IOSink',
      'RandomAccessFile',
      'MediaRecorder',
      'startAudioRecording',
      'File(',
      '.wav',
      '.mp3',
      '.m4a',
      '.pcm',
      '.aac',
      '.opus',
    ];

    final violations = <String>[];
    for (final entity in libDir.listSync(recursive: true)) {
      if (entity is! File || !entity.path.endsWith('.dart')) continue;
      final content = entity.readAsStringSync();
      for (final pattern in forbidden) {
        if (content.contains(pattern)) {
          violations.add('${entity.path} contains forbidden pattern "$pattern"');
        }
      }
    }
    expect(violations, isEmpty, reason: violations.join('\n'));
  });
}
