import 'dart:async';
import 'dart:convert';
import 'dart:io';

import '../core/models.dart';
import '../core/party_protocol.dart';

/// Cross-platform zero-server Offline LAN / Hotspot signaling hub with deterministic host migration.
///
/// Hardened against all QA findings:
/// - Graceful host leave with >=3 peers: tracks `_connectedHostPeerId` per socket and reconnects
///   directly to `newHostPeerId` on `host_changed` (no split-brain removal of the NEW host!).
/// - Bounded retry/backoff loop on migration + clean `_migrating` reset (no permanent deadlock!).
/// - `close()` sets `_closedByUser = true` & closes client sockets in parallel with timeout.
/// - Safe JSON parsing, `allowMalformed: true`, 64 KB max line cap, `peerId`/`joinSeq` validation.
/// - Immediate initial UDP beacon + reused broadcast socket + short discovery wait on `joinParty`.
class LanSignalingClient implements SignalingTransport {
  LanSignalingClient({
    required this.listener,
    this.tcpPort = PartyConstants.lanTcpPort,
    this.discoveryPort = PartyConstants.lanDiscoveryPort,
    this.enableUdpDiscovery = true,
  });

  final SignalingListener listener;
  final int tcpPort;
  final int discoveryPort;
  final bool enableUdpDiscovery;

  static const int _maxTcpConnections = 16;
  static const int _maxDiscoveredParties = 32;
  static const int _maxLineBytes = 64 * 1024;
  static const int _maxJoinSeq = 9007199254740000;

  String _selfPeerId = '';
  String _selfDisplayName = 'Player';
  int _selfJoinSeq = 1;
  bool _selfMuted = false;
  bool _selfDeafened = false;
  bool _selfSpeaking = false;

  String _partyCode = '';
  String _hostPeerId = '';
  String _connectedHostPeerId = '';
  int _activeTcpPort = PartyConstants.lanTcpPort;
  bool _partyLocked = false;
  int _epoch = 1;
  bool _isHostRole = false;
  bool _inParty = false;
  bool _closedByUser = false;
  bool _migrating = false;

  int _nextSeq = 2;
  final Map<String, PeerMember> _members = {};
  final Map<String, Socket> _clientSockets = {};
  final Map<String, DiscoveredLanParty> _discovered = {};

  ServerSocket? _serverSocket;
  Socket? _hostSocket;
  RawDatagramSocket? _discoverySocket;
  RawDatagramSocket? _beaconSocket;
  Timer? _beaconTimer;
  Timer? _pruneTimer;

  int? get boundTcpPort => _serverSocket?.port;
  String get selfPeerId => _selfPeerId;
  String get partyCode => _partyCode;
  String get hostPeerId => _hostPeerId;
  bool get isHost => _isHostRole;

  Future<void> startDiscoveryListener() async {
    if (!enableUdpDiscovery || _discoverySocket != null) return;
    try {
      final sock = await RawDatagramSocket.bind(
        InternetAddress.anyIPv4,
        discoveryPort,
        reuseAddress: true,
      );
      sock.broadcastEnabled = true;
      _discoverySocket = sock;
      sock.listen(
        (event) {
          if (event != RawSocketEvent.read) return;
          final dg = sock.receive();
          if (dg == null) return;
          final raw = utf8.decode(dg.data, allowMalformed: true);
          final dynamic decoded;
          try {
            decoded = jsonDecode(raw);
          } catch (_) {
            return;
          }
          if (decoded is! Map<String, dynamic>) return;
          if (decoded['magic'] != PartyConstants.lanBeaconMagic) return;
          final rawCode = decoded['code'];
          if (rawCode is! String) return;
          final code = PartyProtocol.normalizeCode(rawCode);
          if (code.isEmpty) return;
          if (!_discovered.containsKey(code) && _discovered.length >= _maxDiscoveredParties) return;

          final senderIp = PartyProtocol.stripIpv4MappedPrefix(dg.address.address);
          final advertisedIp = PartyProtocol.stripIpv4MappedPrefix(
            decoded['hostIp'] is String ? decoded['hostIp'] as String : '',
          );
          final safeIp = PartyProtocol.isRfc1918Ipv4(senderIp)
              ? senderIp
              : (PartyProtocol.isRfc1918Ipv4(advertisedIp) ? advertisedIp : senderIp);
          if (safeIp.isEmpty) return;

          final rawPort = decoded['tcpPort'] is num ? (decoded['tcpPort'] as num).toInt() : tcpPort;
          final safePort = (rawPort >= 1024 && rawPort <= 65535) ? rawPort : tcpPort;
          final count = decoded['memberCount'] is num ? (decoded['memberCount'] as num).toInt() : 1;
          final epoch = decoded['epoch'] is num ? (decoded['epoch'] as num).toInt() : 1;

          final party = DiscoveredLanParty(
            code: code,
            hostName: PartyProtocol.sanitizeName(
              decoded['hostName'] is String ? decoded['hostName'] as String : 'Host',
            ),
            hostIp: safeIp,
            tcpPort: safePort,
            memberCount: count.clamp(1, PartyConstants.maxPeers),
            maxPeers: PartyConstants.maxPeers,
            locked: decoded['locked'] == true,
            epoch: epoch < 1 ? 1 : epoch,
            lastSeenMs: DateTime.now().millisecondsSinceEpoch,
          );
          final existing = _discovered[code];
          if (existing == null || party.epoch >= existing.epoch) {
            _discovered[code] = party;
            final sorted = _discovered.values.toList()..sort((a, b) => a.code.compareTo(b.code));
            listener.onLanPartiesDiscovered(sorted);
          }
        },
        onError: (_) {},
      );

      _pruneTimer?.cancel();
      _pruneTimer = Timer.periodic(const Duration(seconds: 2), (_) {
        final now = DateTime.now().millisecondsSinceEpoch;
        final before = _discovered.length;
        _discovered.removeWhere((_, p) => now - p.lastSeenMs > 5000);
        if (_discovered.length != before) {
          final sorted = _discovered.values.toList()..sort((a, b) => a.code.compareTo(b.code));
          listener.onLanPartiesDiscovered(sorted);
        }
      });
    } catch (_) {
      // LAN broadcast may be restricted in some sandboxed environments.
    }
  }

  @override
  Future<void> createParty(String displayName, {String? hostAddressOverride}) async {
    _closedByUser = false;
    _migrating = false;
    _selfDisplayName = PartyProtocol.sanitizeName(displayName);
    _selfPeerId = PartyProtocol.generatePeerId();
    _selfJoinSeq = 1;
    _nextSeq = 2;
    _partyCode = PartyProtocol.generatePartyCode();
    _activeTcpPort = tcpPort;
    _partyLocked = false;
    _epoch = 1;
    _hostPeerId = _selfPeerId;
    _connectedHostPeerId = _selfPeerId;
    _isHostRole = true;
    _inParty = true;

    final localIp = hostAddressOverride ?? await _getLocalIpv4() ?? '127.0.0.1';
    _members
      ..clear()
      ..[_selfPeerId] = PeerMember(
        peerId: _selfPeerId,
        displayName: _selfDisplayName,
        joinSeq: _selfJoinSeq,
        isHost: true,
        isMuted: _selfMuted,
        isDeafened: _selfDeafened,
        isSpeaking: _selfSpeaking,
        hostAddress: localIp,
      );

    try {
      await _startHostServer();
      await _startHostBeacon();
      listener.onPartyJoined(_selfPeerId, _buildSnapshot());
    } catch (e) {
      _isHostRole = false;
      _inParty = false;
      listener.onError('SERVER_BIND_FAILED', 'Could not start LAN party hub: $e');
    }
  }

  @override
  Future<void> joinParty(
    String code,
    String displayName, {
    String? preferredHostIp,
    int? preferredHostPort,
  }) async {
    _closedByUser = false;
    _migrating = false;
    _selfDisplayName = PartyProtocol.sanitizeName(displayName);
    _selfPeerId = PartyProtocol.generatePeerId();
    _partyCode = PartyProtocol.normalizeCode(code);
    _isHostRole = false;

    String? targetIp = preferredHostIp;
    int targetPort = preferredHostPort ?? _discovered[_partyCode]?.tcpPort ?? tcpPort;

    if (targetIp == null || targetIp.isEmpty) {
      await startDiscoveryListener();
      for (var i = 0; i < 8; i++) {
        if (_closedByUser) return;
        final found = _discovered[_partyCode];
        if (found != null) {
          targetIp = found.hostIp;
          targetPort = preferredHostPort ?? found.tcpPort;
          break;
        }
        await Future<void>.delayed(const Duration(milliseconds: 350));
      }
    }

    if (targetIp == null || targetIp.isEmpty) {
      listener.onError(
        'PARTY_NOT_FOUND',
        'No LAN party found for code $_partyCode. Ensure devices share the same Wi-Fi/hotspot.',
      );
      return;
    }

    _activeTcpPort = targetPort;
    await _connectToHost(targetIp, targetPort, isRejoin: false);
  }

  @override
  Future<void> leaveParty() async {
    _closedByUser = true;
    _inParty = false;
    if (_isHostRole) {
      final nextHost = PartyProtocol.electNextHost(_members.values, excludePeerId: _selfPeerId);
      if (nextHost != null) {
        _members.remove(_selfPeerId);
        _hostPeerId = nextHost.peerId;
        _epoch += 1;
        _broadcastFromHost({
          'type': 'member_left',
          'peerId': _selfPeerId,
          'reason': 'host_left',
          'party': _buildSnapshot().toJson(),
        });
        _broadcastFromHost({
          'type': 'host_changed',
          'newHostPeerId': nextHost.peerId,
          'previousHostPeerId': _selfPeerId,
          'epoch': _epoch,
        });
      }
    } else {
      final hs = _hostSocket;
      if (hs != null) {
        _sendJson(hs, {'type': 'leave_party'});
        await hs.flush().catchError((_) {});
      }
    }
    await close();
  }

  @override
  void updateState({required bool isMuted, required bool isDeafened, required bool isSpeaking}) {
    _selfMuted = isMuted;
    _selfDeafened = isDeafened;
    _selfSpeaking = isSpeaking;
    if (!_inParty) return;

    if (_isHostRole) {
      final cur = _members[_selfPeerId];
      if (cur == null) return;
      final updated = cur.copyWith(isMuted: isMuted, isDeafened: isDeafened, isSpeaking: isSpeaking);
      _members[_selfPeerId] = updated;
      _broadcastFromHost({
        'type': 'member_updated',
        'member': updated.toJson(_hostPeerId),
      });
      listener.onMemberUpdated(updated);
    } else {
      _sendToHost({
        'type': 'state_update',
        'isMuted': isMuted,
        'isDeafened': isDeafened,
        'isSpeaking': isSpeaking,
      });
    }
  }

  @override
  void sendSignal(String targetPeerId, String signalType, Map<String, dynamic> payload) {
    if (!_inParty || targetPeerId == _selfPeerId) return;
    if (_isHostRole) {
      _sendJson(_clientSockets[targetPeerId], {
        'type': 'signal',
        'fromPeerId': _selfPeerId,
        'signalType': signalType,
        'payload': payload,
      });
    } else {
      _sendToHost({
        'type': 'signal',
        'targetPeerId': targetPeerId,
        'signalType': signalType,
        'payload': payload,
      });
    }
  }

  @override
  void kickPeer(String targetPeerId) {
    if (!_isHostRole) {
      listener.onError('NOT_HOST', 'Only the host can kick players.');
      return;
    }
    if (targetPeerId == _selfPeerId) return;
    final sock = _clientSockets.remove(targetPeerId);
    if (sock == null) return;
    _sendJson(sock, {'type': 'kicked', 'reason': 'You were removed by the host.'});
    unawaited(sock.flush().catchError((_) {}).whenComplete(() => sock.close().catchError((_) {})));
    _removeMemberAsHost(targetPeerId, 'kicked');
  }

  @override
  void setPartyLocked(bool locked) {
    if (!_isHostRole) {
      listener.onError('NOT_HOST', 'Only the host can lock/unlock the party.');
      return;
    }
    _partyLocked = locked;
    _broadcastFromHost({'type': 'party_lock_changed', 'locked': locked});
    listener.onPartyLockChanged(locked);
  }

  @override
  Future<void> close() async {
    _closedByUser = true;
    _inParty = false;
    _beaconTimer?.cancel();
    _beaconTimer = null;
    _pruneTimer?.cancel();
    _pruneTimer = null;
    _beaconSocket?.close();
    _beaconSocket = null;
    _discoverySocket?.close();
    _discoverySocket = null;
    final clientList = _clientSockets.values.toList();
    _clientSockets.clear();
    await Future.wait(clientList.map((s) => s.close().timeout(const Duration(milliseconds: 400)).catchError((_) {})));
    final hs = _hostSocket;
    _hostSocket = null;
    await hs?.close().catchError((_) {});
    final ss = _serverSocket;
    _serverSocket = null;
    await ss?.close().catchError((_) => ss);
  }

  // ---------------------------------------------------------------------------
  // Host TCP hub
  // ---------------------------------------------------------------------------

  Future<void> _startHostServer() async {
    await _serverSocket?.close();
    final ss = await ServerSocket.bind(InternetAddress.anyIPv4, _activeTcpPort);
    _serverSocket = ss;
    ss.listen(_handleIncomingClient, onError: (_) {});
  }

  Stream<String> _boundedLines(Socket socket) async* {
    final buf = <int>[];
    await for (final chunk in socket) {
      for (final b in chunk) {
        if (b == 10) {
          yield utf8.decode(buf, allowMalformed: true);
          buf.clear();
        } else if (b != 13) {
          if (buf.length >= _maxLineBytes) {
            throw const FormatException('Line exceeded max size');
          }
          buf.add(b);
        }
      }
    }
    if (buf.isNotEmpty) {
      yield utf8.decode(buf, allowMalformed: true);
    }
  }

  void _handleIncomingClient(Socket socket) {
    if (_clientSockets.length >= _maxTcpConnections) {
      socket.close();
      return;
    }
    socket.setOption(SocketOption.tcpNoDelay, true);
    final remoteIp = PartyProtocol.stripIpv4MappedPrefix(socket.remoteAddress.address);
    String? attachedPeerId;

    _boundedLines(socket).listen(
      (line) {
        final dynamic decoded;
        try {
          decoded = jsonDecode(line);
        } catch (_) {
          return;
        }
        if (decoded is! Map<String, dynamic>) return;
        final type = decoded['type'];
        if (type is! String) return;

        switch (type) {
          case 'join_party':
            if (attachedPeerId != null) {
              _sendJson(socket, {'type': 'error', 'code': 'ALREADY_JOINED', 'message': 'Already joined.'});
              return;
            }
            final reqCode = PartyProtocol.normalizeCode(decoded['code'] is String ? decoded['code'] as String : '');
            if (reqCode != _partyCode) {
              _sendJson(socket, {'type': 'error', 'code': 'PARTY_NOT_FOUND', 'message': 'Wrong LAN code.'});
              socket.close();
              return;
            }
            if (_partyLocked) {
              _sendJson(socket, {'type': 'error', 'code': 'PARTY_LOCKED', 'message': 'Party is locked by host.'});
              socket.close();
              return;
            }
            if (_members.length >= PartyConstants.maxPeers) {
              _sendJson(socket, {'type': 'error', 'code': 'PARTY_FULL', 'message': 'Party is full (max 8 players).'});
              socket.close();
              return;
            }
            var peerId = decoded['peerId'] is String ? (decoded['peerId'] as String).trim() : '';
            if (peerId.isEmpty || peerId == _selfPeerId || _members.containsKey(peerId) || peerId.length > 32) {
              peerId = PartyProtocol.generatePeerId();
            }
            final member = PeerMember(
              peerId: peerId,
              displayName: PartyProtocol.sanitizeName(
                decoded['displayName'] is String ? decoded['displayName'] as String : 'Player',
              ),
              joinSeq: _nextSeq++,
              isHost: false,
              isMuted: decoded['isMuted'] == true,
              isDeafened: decoded['isDeafened'] == true,
              hostAddress: remoteIp,
            );
            attachedPeerId = peerId;
            _members[peerId] = member;
            _clientSockets[peerId] = socket;

            final snap = _buildSnapshot();
            _sendJson(socket, {
              'type': 'party_joined',
              'selfPeerId': peerId,
              'party': snap.toJson(),
            });
            _broadcastFromHost({
              'type': 'member_joined',
              'member': member.toJson(_hostPeerId),
              'party': snap.toJson(),
            }, excludePeerId: peerId);
            listener.onMemberJoined(member, snap);

          case 'rejoin_after_migration':
            if (attachedPeerId != null) return;
            final reqCode = PartyProtocol.normalizeCode(decoded['code'] is String ? decoded['code'] as String : '');
            if (reqCode != _partyCode) {
              _sendJson(socket, {'type': 'error', 'code': 'PARTY_NOT_FOUND', 'message': 'Party code mismatch.'});
              socket.close();
              return;
            }
            final peerId = decoded['peerId'] is String ? (decoded['peerId'] as String).trim() : '';
            if (peerId.isEmpty || peerId == _selfPeerId || peerId.length > 32) return;
            if (!_members.containsKey(peerId) && _members.length >= PartyConstants.maxPeers) {
              _sendJson(socket, {'type': 'error', 'code': 'PARTY_FULL', 'message': 'Party is full (max 8 players).'});
              socket.close();
              return;
            }
            final existing = _members[peerId];
            final reqSeq = decoded['joinSeq'] is num ? (decoded['joinSeq'] as num).toInt() : 0;
            final safeSeq = existing != null
                ? existing.joinSeq
                : (reqSeq >= 2 && reqSeq <= _maxJoinSeq ? reqSeq : _nextSeq++);
            if (safeSeq >= _nextSeq && safeSeq <= _maxJoinSeq) _nextSeq = safeSeq + 1;

            final prevSock = _clientSockets.remove(peerId);
            if (prevSock != null && prevSock != socket) prevSock.close();

            attachedPeerId = peerId;
            _clientSockets[peerId] = socket;
            final member = PeerMember(
              peerId: peerId,
              displayName: PartyProtocol.sanitizeName(
                decoded['displayName'] is String ? decoded['displayName'] as String : 'Player',
              ),
              joinSeq: safeSeq,
              isHost: false,
              isMuted: decoded['isMuted'] == true,
              isDeafened: decoded['isDeafened'] == true,
              hostAddress: remoteIp,
            );
            _members[peerId] = member;
            final snap = _buildSnapshot();
            _sendJson(socket, {
              'type': 'party_joined',
              'selfPeerId': peerId,
              'party': snap.toJson(),
            });
            _broadcastFromHost({
              'type': 'member_joined',
              'member': member.toJson(_hostPeerId),
              'party': snap.toJson(),
            }, excludePeerId: peerId);
            listener.onMemberJoined(member, snap);

          case 'leave_party':
            final id = attachedPeerId;
            if (id != null && _clientSockets[id] == socket) {
              _clientSockets.remove(id);
              _removeMemberAsHost(id, 'left');
            }
            socket.close();

          case 'state_update':
            final id = attachedPeerId;
            if (id == null) return;
            final existing = _members[id];
            if (existing == null) return;
            final updated = existing.copyWith(
              isMuted: decoded['isMuted'] is bool ? decoded['isMuted'] as bool : existing.isMuted,
              isDeafened: decoded['isDeafened'] is bool ? decoded['isDeafened'] as bool : existing.isDeafened,
              isSpeaking: decoded['isSpeaking'] is bool ? decoded['isSpeaking'] as bool : existing.isSpeaking,
            );
            _members[id] = updated;
            _broadcastFromHost({'type': 'member_updated', 'member': updated.toJson(_hostPeerId)});
            listener.onMemberUpdated(updated);

          case 'signal':
            final fromId = attachedPeerId;
            if (fromId == null) return;
            final targetId = decoded['targetPeerId'] is String ? decoded['targetPeerId'] as String : '';
            if (targetId.isEmpty || targetId == fromId) return;
            final sigType = decoded['signalType'] is String ? decoded['signalType'] as String : '';
            if (sigType != 'offer' && sigType != 'answer' && sigType != 'ice') return;
            final rawPayload = decoded['payload'];
            if (rawPayload is! Map<String, dynamic>) return;
            if (targetId == _selfPeerId) {
              listener.onSignal(fromId, sigType, rawPayload);
            } else {
              _sendJson(_clientSockets[targetId], {
                'type': 'signal',
                'fromPeerId': fromId,
                'signalType': sigType,
                'payload': rawPayload,
              });
            }

          case 'ping':
            _sendJson(socket, {'type': 'pong'});
        }
      },
      onDone: () {
        final id = attachedPeerId;
        if (id != null && _clientSockets[id] == socket) {
          _clientSockets.remove(id);
          _removeMemberAsHost(id, 'disconnected');
        }
      },
      onError: (_) {
        final id = attachedPeerId;
        if (id != null && _clientSockets[id] == socket) {
          _clientSockets.remove(id);
          _removeMemberAsHost(id, 'disconnected');
        }
        socket.close();
      },
    );
  }

  void _removeMemberAsHost(String peerId, String reason) {
    if (_members.remove(peerId) == null) return;
    final snap = _buildSnapshot();
    _broadcastFromHost({
      'type': 'member_left',
      'peerId': peerId,
      'reason': reason,
      'party': snap.toJson(),
    });
    listener.onMemberLeft(peerId, reason, snap);
  }

  void _broadcastFromHost(Map<String, dynamic> payload, {String? excludePeerId}) {
    final encoded = '${jsonEncode(payload)}\n';
    for (final entry in _clientSockets.entries) {
      if (entry.key == excludePeerId) continue;
      try {
        entry.value.write(encoded);
      } catch (_) {}
    }
  }

  // ---------------------------------------------------------------------------
  // Client connection & deterministic host migration
  // ---------------------------------------------------------------------------

  Future<bool> _connectToHost(String hostIp, int port, {required bool isRejoin}) async {
    Socket? socket;
    final joinedCompleter = Completer<bool>();
    try {
      final s = await Socket.connect(hostIp, port, timeout: const Duration(seconds: 3));
      s.setOption(SocketOption.tcpNoDelay, true);
      socket = s;
      _hostSocket = s;

      _sendJson(s, {
        'type': isRejoin ? 'rejoin_after_migration' : 'join_party',
        'code': _partyCode,
        'peerId': _selfPeerId,
        'displayName': _selfDisplayName,
        'joinSeq': _selfJoinSeq,
        'isMuted': _selfMuted,
        'isDeafened': _selfDeafened,
      });

      _boundedLines(s).listen(
        (line) {
          final wasJoined = _handleHostMessage(line, s);
          if (wasJoined && !joinedCompleter.isCompleted) joinedCompleter.complete(true);
        },
        onDone: () {
          if (!joinedCompleter.isCompleted) joinedCompleter.complete(false);
          if (_hostSocket == s) {
            _hostSocket = null;
            if (!_closedByUser && _inParty && !_isHostRole) {
              unawaited(_initiateHostMigration(
                _connectedHostPeerId.isNotEmpty ? _connectedHostPeerId : _hostPeerId,
              ));
            }
          }
        },
        onError: (_) {
          if (!joinedCompleter.isCompleted) joinedCompleter.complete(false);
          if (_hostSocket == s) {
            _hostSocket = null;
            if (!_closedByUser && _inParty && !_isHostRole) {
              unawaited(_initiateHostMigration(
                _connectedHostPeerId.isNotEmpty ? _connectedHostPeerId : _hostPeerId,
              ));
            }
          }
        },
      );
      if (isRejoin) {
        return await joinedCompleter.future.timeout(
          const Duration(seconds: 3),
          onTimeout: () => false,
        );
      }
      return true;
    } catch (_) {
      if (_hostSocket == socket) _hostSocket = null;
      if (!isRejoin && !_closedByUser && !_inParty) {
        listener.onError('CONNECTION_FAILED', 'Could not connect to LAN host at $hostIp:$port');
      }
      return false;
    }
  }

  bool _handleHostMessage(String line, Socket sourceSocket) {
    final dynamic decoded;
    try {
      decoded = jsonDecode(line);
    } catch (_) {
      return false;
    }
    if (decoded is! Map<String, dynamic>) return false;
    final type = decoded['type'];
    if (type is! String) return false;

    switch (type) {
      case 'party_joined':
        final p = decoded['party'];
        if (p is! Map<String, dynamic>) return false;
        final snap = PartySnapshot.fromJson(p);
        _selfPeerId = decoded['selfPeerId'] is String ? decoded['selfPeerId'] as String : _selfPeerId;
        _applySnapshot(snap);
        _connectedHostPeerId = snap.hostPeerId;
        _inParty = true;
        _migrating = false;
        _selfJoinSeq = _members[_selfPeerId]?.joinSeq ?? _selfJoinSeq;
        listener.onPartyJoined(_selfPeerId, snap);
        return true;
      case 'member_joined':
        final m = decoded['member'];
        final p = decoded['party'];
        if (m is! Map<String, dynamic> || p is! Map<String, dynamic>) return false;
        final snap = PartySnapshot.fromJson(p);
        _applySnapshot(snap);
        listener.onMemberJoined(PeerMember.fromJson(m), snap);
      case 'member_left':
        final p = decoded['party'];
        if (p is! Map<String, dynamic>) return false;
        final snap = PartySnapshot.fromJson(p);
        _applySnapshot(snap);
        listener.onMemberLeft(
          decoded['peerId'] is String ? decoded['peerId'] as String : '',
          decoded['reason'] is String ? decoded['reason'] as String : 'left',
          snap,
        );
      case 'member_updated':
        final m = decoded['member'];
        if (m is! Map<String, dynamic>) return false;
        final member = PeerMember.fromJson(m);
        _members[member.peerId] = member;
        listener.onMemberUpdated(member);
      case 'host_changed':
        final newHost = decoded['newHostPeerId'] is String ? decoded['newHostPeerId'] as String : '';
        final prevHost = decoded['previousHostPeerId'] is String ? decoded['previousHostPeerId'] as String : '';
        final newEpoch = decoded['epoch'] is num ? (decoded['epoch'] as num).toInt() : (_epoch + 1);
        if (newHost == _selfPeerId) {
          unawaited(_promoteSelfToHost(prevHost, newEpoch));
        } else {
          // Detach old host socket explicitly so its EOF cannot trigger a false split-brain election!
          final candidate = _members[newHost];
          if (_hostSocket == sourceSocket) {
            _hostSocket = null;
            sourceSocket.close();
          }
          if (candidate != null && !_closedByUser) {
            unawaited(_reconnectToElectedHost(candidate, prevHost, newEpoch));
          }
        }
      case 'party_lock_changed':
        _partyLocked = decoded['locked'] == true;
        listener.onPartyLockChanged(_partyLocked);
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
        _inParty = false;
        sourceSocket.close();
        listener.onKicked(reason);
      case 'error':
        listener.onError(
          decoded['code'] is String ? decoded['code'] as String : 'LAN_ERROR',
          decoded['message'] is String ? decoded['message'] as String : 'LAN party error',
        );
    }
    return false;
  }

  Future<void> _initiateHostMigration(String deadHost) async {
    if (_migrating || _closedByUser) return;
    _migrating = true;

    try {
      _members.remove(deadHost);
      final candidate = PartyProtocol.electNextHost(_members.values, excludePeerId: deadHost);
      if (candidate == null) {
        _inParty = false;
        listener.onDisconnected('Host left and no peers remain.');
        return;
      }

      listener.onHostMigrating(candidate.displayName);
      final nextEpoch = _epoch + 1;

      if (candidate.peerId == _selfPeerId) {
        await _promoteSelfToHost(deadHost, nextEpoch);
      } else {
        await _reconnectToElectedHost(candidate, deadHost, nextEpoch);
      }
    } finally {
      _migrating = false;
    }
  }

  Future<void> _reconnectToElectedHost(PeerMember candidate, String prevHost, int nextEpoch) async {
    const delays = [250, 400, 600, 800, 1000];
    for (final delayMs in delays) {
      if (_closedByUser || _isHostRole) return;
      await Future<void>.delayed(Duration(milliseconds: delayMs));
      if (_closedByUser || _isHostRole) return;
      final hostIp = candidate.hostAddress ?? _discovered[_partyCode]?.hostIp;
      if (hostIp == null) continue;
      final ok = await _connectToHost(hostIp, _activeTcpPort, isRejoin: true);
      if (ok) {
        _hostPeerId = candidate.peerId;
        _epoch = nextEpoch;
        listener.onHostChanged(candidate.peerId, prevHost, nextEpoch);
        return;
      }
    }
    if (!_closedByUser && !_isHostRole) {
      _inParty = false;
      listener.onDisconnected('Could not reconnect to new host ${candidate.displayName}.');
    }
  }

  Future<void> _promoteSelfToHost(String previousHostId, int newEpoch) async {
    if (_isHostRole) return;
    _isHostRole = true;
    _hostPeerId = _selfPeerId;
    _connectedHostPeerId = _selfPeerId;
    _epoch = newEpoch;
    final cur = _members[_selfPeerId];
    if (cur != null) {
      final ip = await _getLocalIpv4() ?? cur.hostAddress ?? '127.0.0.1';
      _members[_selfPeerId] = cur.copyWith(isHost: true, hostAddress: ip);
    }
    var maxSeq = _selfJoinSeq;
    for (final m in _members.values) {
      if (m.joinSeq > maxSeq) maxSeq = m.joinSeq;
    }
    _nextSeq = maxSeq + 1;
    final oldSock = _hostSocket;
    _hostSocket = null;
    await oldSock?.close().catchError((_) {});
    try {
      await _startHostServer();
      await _startHostBeacon();
      listener.onHostChanged(_selfPeerId, previousHostId, newEpoch);
    } catch (e) {
      listener.onError('SERVER_BIND_FAILED', 'Failed to take over as LAN host: $e');
    }
  }

  Future<void> _startHostBeacon() async {
    if (!enableUdpDiscovery) return;
    _beaconTimer?.cancel();
    _beaconSocket?.close();
    try {
      final sock = await RawDatagramSocket.bind(InternetAddress.anyIPv4, 0);
      sock.broadcastEnabled = true;
      _beaconSocket = sock;

      Future<void> emit() async {
        if (!_isHostRole || !_inParty || _closedByUser) return;
        final localIp = await _getLocalIpv4() ?? '127.0.0.1';
        final packet = utf8.encode(jsonEncode({
          'magic': PartyConstants.lanBeaconMagic,
          'code': _partyCode,
          'hostName': _selfDisplayName,
          'hostIp': localIp,
          'tcpPort': boundTcpPort ?? _activeTcpPort,
          'memberCount': _members.length,
          'maxPeers': PartyConstants.maxPeers,
          'locked': _partyLocked,
          'epoch': _epoch,
        }));
        try {
          sock.send(packet, InternetAddress('255.255.255.255'), discoveryPort);
        } catch (_) {}
      }

      // Send one beacon immediately instead of waiting 1200ms
      await emit();
      _beaconTimer = Timer.periodic(const Duration(milliseconds: 1200), (_) => unawaited(emit()));
    } catch (_) {}
  }

  void _sendToHost(Map<String, dynamic> payload) => _sendJson(_hostSocket, payload);

  void _sendJson(Socket? socket, Map<String, dynamic> payload) {
    if (socket == null) return;
    try {
      socket.write('${jsonEncode(payload)}\n');
    } catch (_) {}
  }

  void _applySnapshot(PartySnapshot snapshot) {
    _partyCode = snapshot.code;
    _partyLocked = snapshot.locked;
    _hostPeerId = snapshot.hostPeerId;
    _epoch = snapshot.epoch;
    _members
      ..clear()
      ..addEntries(snapshot.members.map((m) => MapEntry(m.peerId, m)));
  }

  PartySnapshot _buildSnapshot() {
    final list = _members.values
        .map((m) => m.copyWith(isHost: m.peerId == _hostPeerId))
        .toList()
      ..sort((a, b) => a.joinSeq != b.joinSeq
          ? a.joinSeq.compareTo(b.joinSeq)
          : a.peerId.compareTo(b.peerId));
    return PartySnapshot(
      code: _partyCode,
      locked: _partyLocked,
      hostPeerId: _hostPeerId,
      epoch: _epoch,
      maxPeers: PartyConstants.maxPeers,
      members: list,
    );
  }

  Future<String?> _getLocalIpv4() async {
    try {
      String? fallback;
      final interfaces = await NetworkInterface.list(type: InternetAddressType.IPv4);
      for (final iface in interfaces) {
        final name = iface.name.toLowerCase();
        if (name.startsWith('docker') || name.startsWith('veth') || name.startsWith('tun') ||
            name.startsWith('rmnet') || name.startsWith('lo') || name.startsWith('virbr')) {
          continue;
        }
        final preferred = name.startsWith('wlan') || name.startsWith('ap') || name.startsWith('en') || name.startsWith('eth');
        for (final addr in iface.addresses) {
          if (addr.isLoopback) continue;
          if (!PartyProtocol.isRfc1918Ipv4(addr.address)) continue;
          if (preferred) return addr.address;
          fallback ??= addr.address;
        }
      }
      return fallback;
    } catch (_) {}
    return null;
  }
}
