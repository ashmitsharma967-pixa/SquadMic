import 'dart:async';
import 'dart:convert';
import 'dart:io';

import '../core/models.dart';
import '../core/party_protocol.dart';

/// Cross-platform WebSocket signaling client using dart:io (zero extra dependencies).
/// Works identically on Windows, Android, iOS, macOS, and Linux.
class InternetSignalingClient implements SignalingTransport {
  InternetSignalingClient({
    required this.serverUrl,
    required this.listener,
  });

  final String serverUrl;
  final SignalingListener listener;

  WebSocket? _socket;
  StreamSubscription<dynamic>? _sub;
  Future<void>? _connecting;
  bool _closedByUser = false;
  bool _disconnectedNotified = false;

  Future<bool> _ensureConnected() async {
    if (_socket != null && _socket!.readyState == WebSocket.open) return true;
    final inFlight = _connecting;
    if (inFlight != null) {
      await inFlight;
      return _socket != null && _socket!.readyState == WebSocket.open;
    }

    _closedByUser = false;
    _disconnectedNotified = false;
    final url = _normalizeUrl(serverUrl);
    if (url.isEmpty) {
      listener.onError('INVALID_URL', 'Please enter a valid signaling server URL.');
      _notifyDisconnectedOnce('Invalid server URL');
      return false;
    }
    if (!isTransportUrlSafe(url)) {
      listener.onError('INSECURE_URL', 'Use wss:// for internet servers (ws:// is allowed on local networks only).');
      _notifyDisconnectedOnce('Insecure server URL blocked');
      return false;
    }

    final completer = Completer<void>();
    _connecting = completer.future;
    try {
      final ws = await WebSocket.connect(url).timeout(const Duration(seconds: 10));
      if (_closedByUser) {
        await ws.close();
        return false;
      }
      ws.pingInterval = const Duration(seconds: 15);
      _socket = ws;
      _sub = ws.listen(
        (data) {
          if (data is String) _handleMessage(data);
        },
        onDone: () {
          _sub = null;
          _socket = null;
          if (!_closedByUser) _notifyDisconnectedOnce('Disconnected from server');
        },
        onError: (Object err) {
          _sub = null;
          _socket = null;
          if (!_closedByUser) {
            listener.onError('CONNECTION_FAILED', err.toString());
            _notifyDisconnectedOnce('Connection lost');
          }
        },
      );
      return true;
    } catch (e) {
      if (!_closedByUser) {
        listener.onError('CONNECTION_FAILED', 'Could not reach signaling server: $e');
        _notifyDisconnectedOnce('Connection lost');
      }
      return false;
    } finally {
      _connecting = null;
      if (!completer.isCompleted) completer.complete();
    }
  }

  static bool isTransportUrlSafe(String url) {
    if (url.startsWith('wss://')) return true;
    if (!url.startsWith('ws://')) return false;
    final rest = url.substring(5);
    final host = rest.split('/').first.split('?').first.split(':').first.toLowerCase();
    return host == 'localhost' ||
        host == '127.0.0.1' ||
        host == '10.0.2.2' ||
        PartyProtocol.isRfc1918Ipv4(host);
  }

  void _notifyDisconnectedOnce(String reason) {
    if (_disconnectedNotified) return;
    _disconnectedNotified = true;
    listener.onDisconnected(reason);
  }

  String _normalizeUrl(String raw) {
    final trimmed = raw.trim();
    if (trimmed.isEmpty) return '';
    if (trimmed.startsWith('ws://') || trimmed.startsWith('wss://')) return trimmed;
    if (trimmed.startsWith('https://')) return 'wss://${trimmed.substring(8)}';
    if (trimmed.startsWith('http://')) return 'ws://${trimmed.substring(7)}';
    if (trimmed.startsWith('127.') ||
        trimmed.startsWith('10.') ||
        trimmed.startsWith('192.168.') ||
        trimmed.startsWith('localhost')) {
      return 'ws://$trimmed';
    }
    return 'wss://$trimmed';
  }

  void _send(Map<String, dynamic> payload) {
    final ws = _socket;
    if (ws == null || ws.readyState != WebSocket.open) return;
    try {
      ws.add(jsonEncode(payload));
    } catch (_) {}
  }

  void _handleMessage(String text) {
    final dynamic decoded;
    try {
      decoded = jsonDecode(text);
    } catch (_) {
      return;
    }
    if (decoded is! Map<String, dynamic>) return;
    final type = decoded['type'];
    if (type is! String) return;

    switch (type) {
      case 'party_joined':
        final party = decoded['party'];
        if (party is Map<String, dynamic>) {
          final selfId = decoded['selfPeerId'];
          listener.onPartyJoined(selfId is String ? selfId : '', PartySnapshot.fromJson(party));
        }
      case 'member_joined':
        final m = decoded['member'];
        final p = decoded['party'];
        if (m is Map<String, dynamic> && p is Map<String, dynamic>) {
          listener.onMemberJoined(PeerMember.fromJson(m), PartySnapshot.fromJson(p));
        }
      case 'member_left':
        final p = decoded['party'];
        if (p is Map<String, dynamic>) {
          listener.onMemberLeft(
            decoded['peerId'] is String ? decoded['peerId'] as String : '',
            decoded['reason'] is String ? decoded['reason'] as String : 'left',
            PartySnapshot.fromJson(p),
          );
        }
      case 'member_updated':
        final m = decoded['member'];
        if (m is Map<String, dynamic>) {
          listener.onMemberUpdated(PeerMember.fromJson(m));
        }
      case 'host_changed':
        listener.onHostChanged(
          decoded['newHostPeerId'] is String ? decoded['newHostPeerId'] as String : '',
          decoded['previousHostPeerId'] is String ? decoded['previousHostPeerId'] as String : '',
          decoded['epoch'] is num ? (decoded['epoch'] as num).toInt() : 1,
        );
      case 'party_lock_changed':
        listener.onPartyLockChanged(decoded['locked'] == true);
      case 'signal':
        final payload = decoded['payload'];
        listener.onSignal(
          decoded['fromPeerId'] is String ? decoded['fromPeerId'] as String : '',
          decoded['signalType'] is String ? decoded['signalType'] as String : '',
          payload is Map<String, dynamic> ? payload : const {},
        );
      case 'kicked':
        final reason = decoded['reason'] is String ? decoded['reason'] as String : 'Removed by host';
        _closedByUser = true;
        unawaited(close());
        listener.onKicked(reason);
      case 'error':
        listener.onError(
          decoded['code'] is String ? decoded['code'] as String : 'SERVER_ERROR',
          decoded['message'] is String ? decoded['message'] as String : 'Unknown server error',
        );
    }
  }

  @override
  Future<void> createParty(String displayName) async {
    if (!await _ensureConnected()) return;
    _send({'type': 'create_party', 'displayName': PartyProtocol.sanitizeName(displayName)});
  }

  @override
  Future<void> joinParty(String code, String displayName, {String? preferredHostIp}) async {
    if (!await _ensureConnected()) return;
    _send({
      'type': 'join_party',
      'code': PartyProtocol.normalizeCode(code),
      'displayName': PartyProtocol.sanitizeName(displayName),
    });
  }

  @override
  Future<void> leaveParty() async {
    _closedByUser = true;
    _send({'type': 'leave_party'});
    await close();
  }

  @override
  void updateState({required bool isMuted, required bool isDeafened, required bool isSpeaking}) {
    _send({
      'type': 'state_update',
      'isMuted': isMuted,
      'isDeafened': isDeafened,
      'isSpeaking': isSpeaking,
    });
  }

  @override
  void sendSignal(String targetPeerId, String signalType, Map<String, dynamic> payload) {
    _send({
      'type': 'signal',
      'targetPeerId': targetPeerId,
      'signalType': signalType,
      'payload': payload,
    });
  }

  @override
  void kickPeer(String targetPeerId) {
    _send({'type': 'kick_peer', 'targetPeerId': targetPeerId});
  }

  @override
  void setPartyLocked(bool locked) {
    _send({'type': 'set_lock', 'locked': locked});
  }

  @override
  Future<void> close() async {
    _closedByUser = true;
    final sub = _sub;
    _sub = null;
    await sub?.cancel();
    final ws = _socket;
    _socket = null;
    await ws?.close();
  }
}
