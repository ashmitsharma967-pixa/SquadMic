// Zero-dependency Dart test runner executing SquadMic's cross-platform core
// (Windows, Android, iOS, macOS shared logic) directly with `dart run`.
import 'dart:async';
import 'dart:io';
import 'dart:math';
import 'dart:typed_data';

import '../lib/audio/audio_privacy.dart';
import '../lib/core/ima_adpcm.dart';
import '../lib/core/models.dart';
import '../lib/core/party_protocol.dart';
import '../lib/net/internet_signaling.dart';
import '../lib/net/lan_signaling.dart';

class _Listener extends SignalingListener {
  Completer<PartySnapshot> joined = Completer<PartySnapshot>();
  final hostChanges = <String>[];
  final kicked = Completer<String>();
  final lockChanged = Completer<bool>();
  final errors = <String>[];
  final signals = <Map<String, dynamic>>[];
  String? selfId;

  @override
  void onPartyJoined(String selfPeerId, PartySnapshot snapshot) {
    selfId = selfPeerId;
    if (!joined.isCompleted) joined.complete(snapshot);
  }

  @override
  void onHostChanged(String newHostPeerId, String previousHostPeerId, int epoch) {
    hostChanges.add('$newHostPeerId@$epoch');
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
  void onError(String code, String message) => errors.add(code);
}

void expectTrue(bool cond, String msg) {
  if (!cond) throw StateError('ASSERTION FAILED: $msg');
}

Future<void> waitForCondition(bool Function() cond, String label, {int timeoutMs = 4000}) async {
  final deadline = DateTime.now().millisecondsSinceEpoch + timeoutMs;
  while (DateTime.now().millisecondsSinceEpoch < deadline) {
    if (cond()) return;
    await Future<void>.delayed(const Duration(milliseconds: 40));
  }
  throw StateError('Timed out waiting for: $label');
}

Future<void> main() async {
  print('1) Testing IMA-ADPCM 4:1 codec + bounds checks + RAM buffer wipe...');
  const sampleCount = 320;
  final pcm = Int16List(sampleCount);
  for (var i = 0; i < sampleCount; i++) {
    pcm[i] = (sin(2 * pi * 440 * i / 16000) * 12000).round();
  }
  final encoded = ImaAdpcm.encode(pcm);
  expectTrue(encoded.length == 164, 'Expected 164 bytes encoded, got ${encoded.length}');
  final decoded = Int16List(sampleCount);
  final outCount = ImaAdpcm.decode(encoded, decoded);
  expectTrue(outCount == sampleCount, 'Expected $sampleCount samples decoded');
  expectTrue(ImaAdpcm.decode(encoded, decoded, offset: -1) == 0, 'Negative offset must return 0');
  var errSum = 0.0;
  for (var i = 0; i < sampleCount; i++) {
    errSum += (pcm[i] - decoded[i]).abs();
  }
  expectTrue(errSum / sampleCount < 1500.0, 'ADPCM avg error too high: ${errSum / sampleCount}');
  EphemeralAudioGuard.wipePcm(pcm);
  EphemeralAudioGuard.wipePcm(decoded);
  EphemeralAudioGuard.wipeBytes(encoded);
  expectTrue(pcm.every((v) => v == 0) && encoded.every((v) => v == 0), 'Buffers must be wiped to 0');
  expectTrue(EphemeralAudioGuard.savesAudioToDisk == false, 'savesAudioToDisk must be false');

  print('2) Testing name sanitization, RFC1918 filter, and deterministic host tie-breaker...');
  final cleanName = PartyProtocol.sanitizeName('A\x00\u202eB');
  expectTrue(!cleanName.contains('\x00') && !cleanName.contains('\u202e'), 'Control/BiDi chars must be stripped');
  expectTrue(PartyProtocol.isRfc1918Ipv4('192.168.1.5'), '192.168.1.5 must be RFC1918');
  expectTrue(PartyProtocol.isRfc1918Ipv4('172.20.10.2'), '172.20.10.2 must be RFC1918');
  expectTrue(!PartyProtocol.isRfc1918Ipv4('172.32.0.1'), '172.32.0.1 must NOT be RFC1918');
  final tieWinner = PartyProtocol.electNextHost([
    const PeerMember(peerId: 'bbb', displayName: 'B', joinSeq: 2),
    const PeerMember(peerId: 'aaa', displayName: 'A', joinSeq: 2),
  ]);
  expectTrue(tieWinner?.peerId == 'aaa', 'Tie-breaker must choose lower peerId');

  print('3) Testing live loopback LAN party (8 peers, cap, relay, >=3-peer split-brain check, multi-hop migration, kick, lock)...');
  const port = 45988;
  final clients = <LanSignalingClient>[];
  final listeners = <_Listener>[];
  try {
    final hostL = _Listener();
    final host = LanSignalingClient(listener: hostL, tcpPort: port, enableUdpDiscovery: false);
    clients.add(host);
    listeners.add(hostL);
    await host.createParty('HostOne', hostAddressOverride: '127.0.0.1');
    final created = await hostL.joined.future;
    expectTrue(created.code.length == 6, 'Expected 6-char party code');

    for (var i = 2; i <= 8; i++) {
      final l = _Listener();
      final c = LanSignalingClient(listener: l, tcpPort: port, enableUdpDiscovery: false);
      clients.add(c);
      listeners.add(l);
      await c.joinParty(created.code, 'Player$i', preferredHostIp: '127.0.0.1', preferredHostPort: port);
      final snap = await l.joined.future.timeout(const Duration(seconds: 3));
      expectTrue(snap.members.length == i, 'Expected $i members');
    }

    // Reject #9
    final l9 = _Listener();
    final c9 = LanSignalingClient(listener: l9, tcpPort: port, enableUdpDiscovery: false);
    await c9.joinParty(created.code, 'Extra', preferredHostIp: '127.0.0.1', preferredHostPort: port);
    await Future<void>.delayed(const Duration(milliseconds: 200));
    expectTrue(l9.errors.contains('PARTY_FULL'), '9th peer must be rejected with PARTY_FULL');
    await c9.close();

    // Signal relay
    host.sendSignal(listeners[1].selfId!, 'offer', {'sdp': 'fake-sdp'});
    await waitForCondition(() => listeners[1].signals.isNotEmpty, 'signal relay');

    // Non-host lock & kick blocked
    clients[1].setPartyLocked(true);
    clients[1].kickPeer(listeners[2].selfId!);
    expectTrue(listeners[1].errors.where((e) => e == 'NOT_HOST').length == 2, 'Non-host lock/kick must emit NOT_HOST');

    // Hop 1: Host #1 leaves gracefully -> Peer #2 becomes host AND Peer #3 stays synced to Peer #2 (no split-brain!)
    final id2 = listeners[1].selfId!;
    final id3 = listeners[2].selfId!;
    await host.leaveParty();
    await waitForCondition(() => clients[1].isHost, 'Peer #2 promotes to host');
    await waitForCondition(
      () => listeners[2].hostChanges.any((h) => h.startsWith('$id2@')) && !clients[2].isHost,
      'Peer #3 follows Peer #2 (NO split-brain!)',
    );

    // New host locks party & kicks Peer #8 once Peer #8 finishes rejoining the new host
    clients[1].setPartyLocked(true);
    expectTrue(await listeners[1].lockChanged.future.timeout(const Duration(seconds: 2)), 'New host lock failed');
    await waitForCondition(
      () => listeners[7].hostChanges.any((h) => h.startsWith('$id2@')),
      'Peer #8 finishes reconnecting to Host #2',
    );
    clients[1].kickPeer(listeners[7].selfId!);
    await listeners[7].kicked.future.timeout(const Duration(seconds: 2));

    // Hop 2: Host #2 leaves gracefully -> Peer #3 becomes host!
    await clients[1].leaveParty();
    await waitForCondition(() => clients[2].isHost, 'Peer #3 promotes to host on hop 2');
    expectTrue(clients[2].hostPeerId == id3, 'Peer #3 must be host after hop 2');
  } finally {
    for (final c in clients) {
      await c.close();
    }
  }

  print('4) Testing public ws:// downgrade block & zero-leak audit in Flutter lib/...');
  expectTrue(InternetSignalingClient.isTransportUrlSafe('wss://voice.example.com'), 'wss:// must be allowed');
  expectTrue(InternetSignalingClient.isTransportUrlSafe('ws://localhost:8080'), 'localhost ws:// allowed');
  expectTrue(InternetSignalingClient.isTransportUrlSafe('ws://127.0.0.1:8080'), 'loopback ws:// allowed');
  expectTrue(InternetSignalingClient.isTransportUrlSafe('ws://192.168.1.10:8080'), 'LAN ws:// allowed');
  expectTrue(!InternetSignalingClient.isTransportUrlSafe('ws://voice.example.com:8080'), 'public ws:// MUST be blocked');
  expectTrue(!InternetSignalingClient.isTransportUrlSafe('ws://172.32.0.1:8080'), 'non-RFC1918 ws:// MUST be blocked');

  final libDir = Directory('lib');
  const forbidden = [
    'writeAsBytes', 'writeAsString', 'openWrite', 'createWriteStream',
    'IOSink', 'RandomAccessFile', 'MediaRecorder', 'startAudioRecording',
    'File(', 'print(', '.wav', '.mp3', '.m4a', '.pcm', '.aac', '.opus',
  ];
  for (final e in libDir.listSync(recursive: true)) {
    if (e is! File || !e.path.endsWith('.dart')) continue;
    final src = e.readAsStringSync();
    for (final p in forbidden) {
      expectTrue(!src.contains(p), '${e.path} contains forbidden pattern "$p"');
    }
  }

  print('ALL CROSS-PLATFORM DART, SECURITY, MIGRATION & PRIVACY TESTS PASSED ✅');
  exit(0);
}
