import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

import 'audio/audio_privacy.dart';
import 'core/models.dart';
import 'core/party_protocol.dart';
import 'net/internet_signaling.dart';
import 'net/lan_signaling.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(const SquadMicCrossApp());
}

/// Ultra-light Flutter app shell optimized for Windows, macOS, Android, and iOS.
/// Zero Material bloat, zero sign-in, zero audio disk persistence.
class SquadMicCrossApp extends StatelessWidget {
  const SquadMicCrossApp({super.key});

  @override
  Widget build(BuildContext context) {
    return WidgetsApp(
      color: const Color(0xFF22E58B),
      title: 'SquadMic',
      textStyle: const TextStyle(color: Color(0xFFF2F6FF), fontSize: 14),
      home: const SquadMicHome(),
      debugShowCheckedModeBanner: false,
      pageRouteBuilder: <T>(RouteSettings settings, WidgetBuilder builder) {
        return PageRouteBuilder<T>(
          settings: settings,
          pageBuilder: (context, _, __) => builder(context),
        );
      },
    );
  }
}

class SquadMicHome extends StatefulWidget {
  const SquadMicHome({super.key});

  @override
  State<SquadMicHome> createState() => _SquadMicHomeState();
}

class _SquadMicHomeState extends State<SquadMicHome> implements SignalingListener {
  final TextEditingController _nameCtrl = TextEditingController(text: 'Gamer');
  final TextEditingController _codeCtrl = TextEditingController();
  final TextEditingController _serverCtrl = TextEditingController(text: 'wss://');
  final FocusNode _nameFocus = FocusNode();
  final FocusNode _codeFocus = FocusNode();
  final FocusNode _serverFocus = FocusNode();

  SignalingTransport? _transport;
  LanSignalingClient? _lanScanner;
  ConnectionMode _mode = ConnectionMode.internet;
  ConnectionStatus _status = ConnectionStatus.idle;
  String _partyCode = '';
  String _selfPeerId = '';
  String _hostPeerId = '';
  int _epoch = 0;
  bool _isLocked = false;
  bool _isMuted = false;
  bool _isDeafened = false;
  bool _compactHud = false;
  String? _statusMsg;
  List<PeerMember> _members = const [];
  List<DiscoveredLanParty> _discoveredLan = const [];
  final Map<String, double> _localVolumes = {};

  bool get _isDesktop =>
      !kIsWeb &&
      (defaultTargetPlatform == TargetPlatform.windows ||
          defaultTargetPlatform == TargetPlatform.macOS ||
          defaultTargetPlatform == TargetPlatform.linux);

  bool get _isInParty =>
      _partyCode.isNotEmpty &&
      (_status == ConnectionStatus.connected || _status == ConnectionStatus.migratingHost);

  bool get _isSelfHost => _selfPeerId.isNotEmpty && _selfPeerId == _hostPeerId;

  @override
  void dispose() {
    unawaited(_lanScanner?.close());
    unawaited(_transport?.close());
    _nameCtrl.dispose();
    _codeCtrl.dispose();
    _serverCtrl.dispose();
    _nameFocus.dispose();
    _codeFocus.dispose();
    _serverFocus.dispose();
    super.dispose();
  }

  void _safeSetState(VoidCallback fn) {
    if (!mounted) return;
    setState(fn);
  }

  Future<void> _startLanScanner() async {
    if (_lanScanner != null || _isInParty) return;
    final scanner = LanSignalingClient(listener: this);
    _lanScanner = scanner;
    await scanner.startDiscoveryListener();
  }

  Future<void> _stopLanScanner() async {
    final scanner = _lanScanner;
    _lanScanner = null;
    await scanner?.close();
  }

  void _resetPartyState({ConnectionStatus status = ConnectionStatus.idle, String? message}) {
    _status = status;
    _partyCode = '';
    _selfPeerId = '';
    _hostPeerId = '';
    _epoch = 0;
    _isLocked = false;
    _isMuted = false;
    _isDeafened = false;
    _members = const [];
    _localVolumes.clear();
    _statusMsg = message;
  }

  Future<void> _hostParty() async {
    if (_status == ConnectionStatus.connecting) return;
    await _stopLanScanner();
    await _transport?.close();
    _safeSetState(() {
      _status = ConnectionStatus.connecting;
      _statusMsg = 'Creating party…';
    });
    final transport = _buildTransport();
    _transport = transport;
    try {
      await transport.createParty(_nameCtrl.text);
    } catch (e) {
      if (_transport == transport) {
        _safeSetState(() => _resetPartyState(status: ConnectionStatus.error, message: 'Failed: $e'));
      }
    }
  }

  Future<void> _joinParty({String? codeOverride, String? preferredHostIp}) async {
    if (_status == ConnectionStatus.connecting) return;
    final code = PartyProtocol.normalizeCode(codeOverride ?? _codeCtrl.text);
    if (code.length < 4) {
      _safeSetState(() => _statusMsg = 'Enter a valid 6-character party code.');
      return;
    }
    await _stopLanScanner();
    await _transport?.close();
    _safeSetState(() {
      _status = ConnectionStatus.connecting;
      _statusMsg = 'Joining $code…';
    });
    final transport = _buildTransport();
    _transport = transport;
    try {
      await transport.joinParty(code, _nameCtrl.text, preferredHostIp: preferredHostIp);
    } catch (e) {
      if (_transport == transport) {
        _safeSetState(() => _resetPartyState(status: ConnectionStatus.error, message: 'Failed: $e'));
      }
    }
  }

  SignalingTransport _buildTransport() {
    return _mode == ConnectionMode.lan
        ? LanSignalingClient(listener: this)
        : InternetSignalingClient(serverUrl: _serverCtrl.text, listener: this);
  }

  void _toggleMute() {
    _safeSetState(() => _isMuted = !_isMuted);
    _transport?.updateState(isMuted: _isMuted, isDeafened: _isDeafened, isSpeaking: false);
  }

  void _toggleDeafen() {
    _safeSetState(() => _isDeafened = !_isDeafened);
    _transport?.updateState(isMuted: _isMuted, isDeafened: _isDeafened, isSpeaking: false);
  }

  void _adjustPeerVolume(String peerId, double delta) {
    final next = ((_localVolumes[peerId] ?? 1.0) + delta).clamp(0.0, 2.0);
    _safeSetState(() {
      _localVolumes[peerId] = next;
      _members = _members.map((m) => m.peerId == peerId ? m.copyWith(volume: next) : m).toList();
    });
  }

  Future<void> _copyCode() async {
    if (_partyCode.isEmpty) return;
    await Clipboard.setData(ClipboardData(text: _partyCode));
    _safeSetState(() => _statusMsg = 'Copied party code: $_partyCode');
  }

  Future<void> _leaveParty() async {
    final t = _transport;
    _transport = null;
    await t?.leaveParty();
    _safeSetState(() => _resetPartyState());
    if (_mode == ConnectionMode.lan) unawaited(_startLanScanner());
  }

  @override
  Widget build(BuildContext context) {
    // Cross-platform hotkeys: Ctrl+Shift+M/D (Windows/Linux) AND Cmd+Shift+M/D (macOS)
    return CallbackShortcuts(
      bindings: {
        const SingleActivator(LogicalKeyboardKey.keyM, control: true, shift: true): _toggleMute,
        const SingleActivator(LogicalKeyboardKey.keyD, control: true, shift: true): _toggleDeafen,
        const SingleActivator(LogicalKeyboardKey.keyM, meta: true, shift: true): _toggleMute,
        const SingleActivator(LogicalKeyboardKey.keyD, meta: true, shift: true): _toggleDeafen,
      },
      child: Focus(
        autofocus: true,
        child: Container(
          color: const Color(0xFF0B0F17),
          child: SafeArea(
            child: ListView(
              padding: EdgeInsets.all(_compactHud ? 10 : 18),
              children: [
                _buildHeader(),
                if (_statusMsg != null) ...[
                  const SizedBox(height: 10),
                  Text(
                    _statusMsg!,
                    style: const TextStyle(color: Color(0xFFF5B942), fontSize: 12),
                  ),
                ],
                const SizedBox(height: 14),
                if (_isInParty) _buildPartyView() else _buildLobbyView(),
                const SizedBox(height: 14),
                const Text(
                  EphemeralAudioGuard.privacyPolicy,
                  style: TextStyle(color: Color(0xFF6B7894), fontSize: 10),
                  textAlign: TextAlign.center,
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }

  Widget _buildHeader() {
    return Row(
      children: [
        const Expanded(
          child: Text(
            'SquadMic',
            style: TextStyle(color: Color(0xFFF2F6FF), fontSize: 22, fontWeight: FontWeight.bold),
          ),
        ),
        if (_isDesktop)
          GestureDetector(
            onTap: () => _safeSetState(() => _compactHud = !_compactHud),
            child: _pill(_compactHud ? 'Full UI' : 'Mini HUD', const Color(0xFF1B2333)),
          ),
      ],
    );
  }

  Widget _inputField({
    required String label,
    required TextEditingController controller,
    required FocusNode focusNode,
  }) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Text(
          label,
          style: const TextStyle(color: Color(0xFF8E9AB5), fontSize: 10, fontWeight: FontWeight.bold),
        ),
        const SizedBox(height: 4),
        Container(
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
          decoration: BoxDecoration(
            color: const Color(0xFF141A26),
            borderRadius: BorderRadius.circular(10),
            border: Border.all(color: const Color(0xFF253047)),
          ),
          child: EditableText(
            controller: controller,
            focusNode: focusNode,
            style: const TextStyle(color: Color(0xFFF2F6FF), fontSize: 14),
            cursorColor: const Color(0xFF22E58B),
            backgroundCursorColor: const Color(0xFF1B2333),
          ),
        ),
      ],
    );
  }

  Widget _buildLobbyView() {
    final connecting = _status == ConnectionStatus.connecting;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        _inputField(label: 'DISPLAY NAME (NO ACCOUNT)', controller: _nameCtrl, focusNode: _nameFocus),
        const SizedBox(height: 10),
        Row(
          children: [
            Expanded(
              child: GestureDetector(
                onTap: connecting
                    ? null
                    : () {
                        _safeSetState(() => _mode = ConnectionMode.internet);
                        unawaited(_stopLanScanner());
                      },
                child: _pill(
                  'Internet (WebRTC)',
                  _mode == ConnectionMode.internet ? const Color(0xFF183A2E) : const Color(0xFF1B2333),
                ),
              ),
            ),
            const SizedBox(width: 8),
            Expanded(
              child: GestureDetector(
                onTap: connecting
                    ? null
                    : () {
                        _safeSetState(() => _mode = ConnectionMode.lan);
                        unawaited(_startLanScanner());
                      },
                child: _pill(
                  'Offline LAN',
                  _mode == ConnectionMode.lan ? const Color(0xFF183A2E) : const Color(0xFF1B2333),
                ),
              ),
            ),
          ],
        ),
        if (_mode == ConnectionMode.internet) ...[
          const SizedBox(height: 10),
          _inputField(label: 'SIGNALING SERVER URL (wss://)', controller: _serverCtrl, focusNode: _serverFocus),
        ],
        const SizedBox(height: 12),
        GestureDetector(
          onTap: connecting ? null : _hostParty,
          child: _pill(
            connecting ? 'Connecting…' : 'Host New Party (max 8)',
            const Color(0xFF22E58B),
            textColor: const Color(0xFF08120D),
          ),
        ),
        const SizedBox(height: 12),
        _inputField(label: 'PARTY CODE', controller: _codeCtrl, focusNode: _codeFocus),
        const SizedBox(height: 8),
        GestureDetector(
          onTap: connecting ? null : () => _joinParty(),
          child: _pill('Join by Code', const Color(0xFF4E8DFF)),
        ),
        if (_mode == ConnectionMode.lan && _discoveredLan.isNotEmpty) ...[
          const SizedBox(height: 12),
          const Text(
            'NEARBY LAN PARTIES',
            style: TextStyle(color: Color(0xFF8E9AB5), fontSize: 10, fontWeight: FontWeight.bold),
          ),
          const SizedBox(height: 6),
          for (final p in _discoveredLan)
            Padding(
              padding: const EdgeInsets.only(bottom: 6),
              child: GestureDetector(
                onTap: (p.locked || connecting)
                    ? null
                    : () => _joinParty(codeOverride: p.code, preferredHostIp: p.hostIp),
                child: _pill(
                  '${p.code} • ${p.hostName} (${p.memberCount}/${p.maxPeers})${p.locked ? " [LOCKED]" : ""}',
                  const Color(0xFF141A26),
                ),
              ),
            ),
        ],
      ],
    );
  }

  Widget _buildPartyView() {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        GestureDetector(
          onTap: _copyCode,
          child: _pill('PARTY $_partyCode (${_members.length}/8) • TAP TO COPY', const Color(0xFF141A26)),
        ),
        const SizedBox(height: 10),
        Row(
          children: [
            Expanded(
              child: GestureDetector(
                onTap: _toggleMute,
                child: _pill(_isMuted ? 'Unmute' : 'Mute', _isMuted ? const Color(0xFF3D1C22) : const Color(0xFF1B2333)),
              ),
            ),
            const SizedBox(width: 8),
            Expanded(
              child: GestureDetector(
                onTap: _toggleDeafen,
                child: _pill(
                  _isDeafened ? 'Undeafen' : 'Deafen',
                  _isDeafened ? const Color(0xFF3D1C22) : const Color(0xFF1B2333),
                ),
              ),
            ),
            const SizedBox(width: 8),
            Expanded(
              child: GestureDetector(
                onTap: _leaveParty,
                child: _pill('Leave', const Color(0xFF3D1C22), textColor: const Color(0xFFFF5A5F)),
              ),
            ),
          ],
        ),
        if (_isSelfHost) ...[
          const SizedBox(height: 8),
          GestureDetector(
            onTap: () => _transport?.setPartyLocked(!_isLocked),
            child: _pill(_isLocked ? 'Unlock Party' : 'Lock Party', const Color(0xFF1B2333)),
          ),
        ],
        const SizedBox(height: 10),
        for (final m in _members) _buildMemberCard(m),
      ],
    );
  }

  Widget _buildMemberCard(PeerMember m) {
    final isSelf = m.peerId == _selfPeerId;
    final pct = ((_localVolumes[m.peerId] ?? m.volume) * 100).round();
    final borderColor = m.isSpeaking
        ? const Color(0xFF22E58B)
        : ((m.isMuted || m.isDeafened) ? const Color(0xFFFF5A5F) : const Color(0xFF253047));

    return Container(
      margin: const EdgeInsets.only(bottom: 6),
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
      decoration: BoxDecoration(
        color: const Color(0xFF141A26),
        borderRadius: BorderRadius.circular(10),
        border: Border.all(color: borderColor),
      ),
      child: Row(
        children: [
          Expanded(
            child: Text(
              '${m.isHost ? "HOST " : ""}${m.displayName}${isSelf ? " (You)" : ""}'
              '${m.isDeafened ? " [Deaf]" : (m.isMuted ? " [Muted]" : "")}',
              style: const TextStyle(color: Color(0xFFF2F6FF), fontSize: 13, fontWeight: FontWeight.bold),
            ),
          ),
          if (!isSelf) ...[
            GestureDetector(
              onTap: () => _adjustPeerVolume(m.peerId, -0.2),
              child: _pill('−', const Color(0xFF1B2333)),
            ),
            const SizedBox(width: 4),
            Text('$pct%', style: const TextStyle(color: Color(0xFF8E9AB5), fontSize: 11)),
            const SizedBox(width: 4),
            GestureDetector(
              onTap: () => _adjustPeerVolume(m.peerId, 0.2),
              child: _pill('+', const Color(0xFF1B2333)),
            ),
          ],
          if (_isSelfHost && !isSelf) ...[
            const SizedBox(width: 6),
            GestureDetector(
              onTap: () => _transport?.kickPeer(m.peerId),
              child: _pill('Kick', const Color(0xFF3D1C22), textColor: const Color(0xFFFF5A5F)),
            ),
          ],
        ],
      ),
    );
  }

  Widget _pill(String label, Color bg, {Color textColor = const Color(0xFFF2F6FF)}) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 9),
      decoration: BoxDecoration(color: bg, borderRadius: BorderRadius.circular(10)),
      child: Text(
        label,
        textAlign: TextAlign.center,
        style: TextStyle(color: textColor, fontSize: 12, fontWeight: FontWeight.bold),
      ),
    );
  }

  List<PeerMember> _applyLocalVolumes(List<PeerMember> members) {
    return members.map((m) => m.copyWith(volume: _localVolumes[m.peerId] ?? m.volume)).toList();
  }

  @override
  void onPartyJoined(String selfPeerId, PartySnapshot snapshot) {
    _safeSetState(() {
      _status = ConnectionStatus.connected;
      _selfPeerId = selfPeerId;
      _partyCode = snapshot.code;
      _hostPeerId = snapshot.hostPeerId;
      _epoch = snapshot.epoch;
      _isLocked = snapshot.locked;
      _members = _applyLocalVolumes(snapshot.members);
      _statusMsg = null;
    });
  }

  @override
  void onMemberJoined(PeerMember member, PartySnapshot snapshot) {
    _safeSetState(() {
      _hostPeerId = snapshot.hostPeerId;
      _isLocked = snapshot.locked;
      _members = _applyLocalVolumes(snapshot.members);
      _statusMsg = '${member.displayName} joined';
    });
  }

  @override
  void onMemberLeft(String peerId, String reason, PartySnapshot snapshot) {
    _localVolumes.remove(peerId);
    _safeSetState(() {
      _members = _applyLocalVolumes(snapshot.members);
      _hostPeerId = snapshot.hostPeerId;
      _epoch = snapshot.epoch;
      _isLocked = snapshot.locked;
    });
  }

  @override
  void onMemberUpdated(PeerMember member) {
    _safeSetState(() {
      _members = _members.map((m) {
        if (m.peerId != member.peerId) return m;
        return member.copyWith(volume: _localVolumes[member.peerId] ?? m.volume);
      }).toList();
    });
  }

  @override
  void onHostChanged(String newHostPeerId, String previousHostPeerId, int epoch) {
    if (epoch < _epoch) return;
    _safeSetState(() {
      _status = ConnectionStatus.connected;
      _hostPeerId = newHostPeerId;
      _epoch = epoch;
      _members = _members.map((m) => m.copyWith(isHost: m.peerId == newHostPeerId)).toList();
      _statusMsg = newHostPeerId == _selfPeerId ? 'You are now host' : 'Host migrated';
    });
  }

  @override
  void onHostMigrating(String newHostName) {
    _safeSetState(() {
      _status = ConnectionStatus.migratingHost;
      _statusMsg = 'Host left • switching to $newHostName…';
    });
  }

  @override
  void onPartyLockChanged(bool locked) => _safeSetState(() => _isLocked = locked);

  @override
  void onSignal(String fromPeerId, String signalType, Map<String, dynamic> payload) {}

  @override
  void onKicked(String reason) {
    _transport = null;
    _safeSetState(() => _resetPartyState(status: ConnectionStatus.error, message: reason));
  }

  @override
  void onError(String code, String message) {
    _safeSetState(() {
      if (!_isInParty) {
        _status = ConnectionStatus.error;
      }
      _statusMsg = message;
    });
  }

  @override
  void onDisconnected(String reason) {
    _transport = null;
    _safeSetState(() => _resetPartyState(status: ConnectionStatus.error, message: reason));
  }

  @override
  void onLanPartiesDiscovered(List<DiscoveredLanParty> parties) {
    _safeSetState(() => _discoveredLan = parties);
  }
}
