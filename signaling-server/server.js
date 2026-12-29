'use strict';

/**
 * SquadMic Signaling Server
 * -------------------------
 * - Ephemeral in-memory parties identified by 6-char codes (no sign-in, no DB, zero file I/O)
 * - Max 8 peers per party
 * - Deterministic host migration: lowest (joinSeq, peerId) among live peers is always host
 * - Host controls: kick_peer, set_lock (strictly enforced server-side against current host)
 * - WebRTC SDP/ICE relay: validates signalType & payload shape, never relays audio or self-signals
 * - Hardened against malformed JSON/objects, DoS room/connection floods, & kicked-peer races
 */

const http = require('http');
const https = require('https');
const crypto = require('crypto');
const { WebSocketServer } = require('ws');

const PORT = parseInt(process.env.PORT || '8080', 10);
const MAX_PEERS_PER_PARTY = 8;
const MAX_PARTIES = parseInt(process.env.MAX_PARTIES || '10000', 10);
const MAX_CONNECTIONS = parseInt(process.env.MAX_CONNECTIONS || '20000', 10);
const MAX_CONNECTIONS_PER_IP = parseInt(process.env.MAX_CONNECTIONS_PER_IP || '64', 10);
const MAX_MESSAGES_PER_WINDOW = 120;
const RATE_WINDOW_MS = 10000;
const MAX_FAILED_JOINS_PER_MIN = 15;
const FAILED_JOIN_WINDOW_MS = 60000;
const KICK_COOLDOWN_MS = 60000;
const MAX_BUFFERED_BYTES = 256 * 1024;
const CODE_ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789'; // 32 chars -> divides 256 evenly (no bias)
const CODE_LENGTH = 6;
const HEARTBEAT_INTERVAL_MS = 15000;
const ALLOWED_SIGNAL_TYPES = new Set(['offer', 'answer', 'ice']);
const MAX_SDP_BYTES = 32 * 1024;
const MAX_ICE_BYTES = 2048;

const SECURITY_HEADERS = {
  'X-Content-Type-Options': 'nosniff',
  'X-Frame-Options': 'DENY',
  'Referrer-Policy': 'no-referrer',
  'Cache-Control': 'no-store',
  'Permissions-Policy': 'microphone=(), camera=(), geolocation=()',
};

function validateSignalPayload(signalType, payload) {
  if (!isPlainObject(payload)) return false;
  if (signalType === 'offer' || signalType === 'answer') {
    return typeof payload.sdp === 'string' && payload.sdp.length > 0 && payload.sdp.length <= MAX_SDP_BYTES;
  }
  if (signalType === 'ice') {
    if (typeof payload.candidate !== 'string' || payload.candidate.length === 0 || payload.candidate.length > MAX_ICE_BYTES) {
      return false;
    }
    if (payload.sdpMid !== undefined && (typeof payload.sdpMid !== 'string' || payload.sdpMid.length > 64)) {
      return false;
    }
    if (payload.sdpMLineIndex !== undefined && (typeof payload.sdpMLineIndex !== 'number' || !Number.isFinite(payload.sdpMLineIndex))) {
      return false;
    }
    return true;
  }
  return false;
}

/**
 * @typedef {Object} PeerEntry
 * @property {string} peerId
 * @property {string} displayName
 * @property {number} joinSeq
 * @property {boolean} isMuted
 * @property {boolean} isDeafened
 * @property {boolean} isSpeaking
 * @property {string} ipHash
 * @property {import('ws').WebSocket} ws
 */

/**
 * @typedef {Object} Party
 * @property {string} code
 * @property {boolean} locked
 * @property {number} nextSeq
 * @property {number} epoch
 * @property {string} hostPeerId
 * @property {Map<string, PeerEntry>} peers
 * @property {Map<string, number>} kickedUntil
 */

function asString(raw) {
  return typeof raw === 'string' ? raw : '';
}

function sanitizeName(raw) {
  const str = asString(raw)
    // Strip ASCII/C1 control chars, ANSI escape sequences, zero-width & BiDi overrides
    .replace(/[\u0000-\u001F\u007F-\u009F\u200B-\u200F\u202A-\u202E\u2066-\u2069]+/g, ' ')
    .replace(/\s+/g, ' ')
    .trim();
  const sliced = Array.from(str).slice(0, 20).join('');
  return sliced.length > 0 ? sliced : 'Player';
}

function normalizeCode(raw) {
  return asString(raw).toUpperCase().replace(/[^A-Z0-9]/g, '').slice(0, CODE_LENGTH);
}

function generatePeerId() {
  return crypto.randomBytes(8).toString('hex');
}

function isPlainObject(val) {
  return val !== null && typeof val === 'object' && !Array.isArray(val);
}

function safeSend(ws, payload) {
  if (!ws || ws.readyState !== ws.OPEN) return;
  if (ws.bufferedAmount > MAX_BUFFERED_BYTES) {
    ws.terminate();
    return;
  }
  try {
    ws.send(JSON.stringify(payload), () => {});
  } catch {
    // Ignore transient send errors on closing sockets
  }
}

function broadcast(party, payload, excludePeerId = null) {
  const msg = JSON.stringify(payload);
  for (const [id, peer] of party.peers) {
    if (id === excludePeerId) continue;
    if (!peer.ws || peer.ws.readyState !== peer.ws.OPEN) continue;
    if (peer.ws.bufferedAmount > MAX_BUFFERED_BYTES) {
      peer.ws.terminate();
      continue;
    }
    try {
      peer.ws.send(msg, () => {});
    } catch {
      // Ignore send error
    }
  }
}

function serializeMember(peer, hostPeerId) {
  return {
    peerId: peer.peerId,
    displayName: peer.displayName,
    joinSeq: peer.joinSeq,
    isHost: peer.peerId === hostPeerId,
    isMuted: peer.isMuted,
    isDeafened: peer.isDeafened,
    isSpeaking: peer.isSpeaking,
  };
}

function serializeParty(party) {
  const members = Array.from(party.peers.values())
    .sort((a, b) => a.joinSeq - b.joinSeq || a.peerId.localeCompare(b.peerId))
    .map((p) => serializeMember(p, party.hostPeerId));
  return {
    code: party.code,
    locked: party.locked,
    hostPeerId: party.hostPeerId,
    epoch: party.epoch,
    maxPeers: MAX_PEERS_PER_PARTY,
    members,
  };
}

function electNextHost(party) {
  let oldest = null;
  for (const peer of party.peers.values()) {
    if (
      !oldest ||
      peer.joinSeq < oldest.joinSeq ||
      (peer.joinSeq === oldest.joinSeq && peer.peerId.localeCompare(oldest.peerId) < 0)
    ) {
      oldest = peer;
    }
  }
  return oldest ? oldest.peerId : null;
}

function createServer(tlsOptions = null) {
  /** @type {Map<string, Party>} - per-instance so multiple servers stay isolated */
  const parties = new Map();
  /** @type {Map<string, number>} */
  const connectionsPerIp = new Map();
  /** @type {Map<string, { count: number, resetAt: number }>} */
  const failedJoins = new Map();
  // Ephemeral random salt in RAM only so kick cooldowns never store raw IPs
  const ephemeralSalt = crypto.randomBytes(32);

  function hashIp(ip) {
    return crypto.createHmac('sha256', ephemeralSalt).update(ip).digest('hex').slice(0, 32);
  }

  function isJoinRateLimited(ipHash) {
    const rec = failedJoins.get(ipHash);
    if (!rec) return false;
    if (Date.now() >= rec.resetAt) {
      failedJoins.delete(ipHash);
      return false;
    }
    return rec.count >= MAX_FAILED_JOINS_PER_MIN;
  }

  function recordFailedJoin(ipHash) {
    const now = Date.now();
    const rec = failedJoins.get(ipHash);
    if (!rec || now >= rec.resetAt) {
      if (failedJoins.size > 10000) failedJoins.clear();
      failedJoins.set(ipHash, { count: 1, resetAt: now + FAILED_JOIN_WINDOW_MS });
    } else {
      rec.count += 1;
    }
  }

  function generatePartyCode() {
    if (parties.size >= MAX_PARTIES) return null;
    for (let attempt = 0; attempt < 50; attempt++) {
      const bytes = crypto.randomBytes(CODE_LENGTH);
      let code = '';
      for (let i = 0; i < CODE_LENGTH; i++) {
        code += CODE_ALPHABET[bytes[i] % CODE_ALPHABET.length];
      }
      if (!parties.has(code)) return code;
    }
    return null;
  }

  function removePeerFromParty(party, peerId, reason = 'left') {
    const peer = party.peers.get(peerId);
    if (!peer) return;

    const wasHost = party.hostPeerId === peerId;
    party.peers.delete(peerId);

    if (party.peers.size === 0) {
      party.kickedUntil.clear();
      parties.delete(party.code);
      return;
    }

    let newHostPeerId = party.hostPeerId;
    if (wasHost) {
      newHostPeerId = electNextHost(party);
      party.hostPeerId = newHostPeerId;
      party.epoch += 1;
    }

    broadcast(party, {
      type: 'member_left',
      peerId,
      reason,
      party: serializeParty(party),
    });

    if (wasHost && newHostPeerId) {
      broadcast(party, {
        type: 'host_changed',
        newHostPeerId,
        previousHostPeerId: peerId,
        epoch: party.epoch,
      });
    }
  }

  const requestHandler = (req, res) => {
    const pathname = (req.url || '/').split('?')[0];
    if (pathname === '/health') {
      res.writeHead(200, { ...SECURITY_HEADERS, 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ status: 'ok', maxPeersPerParty: MAX_PEERS_PER_PARTY }));
      return;
    }
    res.writeHead(200, { ...SECURITY_HEADERS, 'Content-Type': 'text/plain' });
    res.end('SquadMic signaling server is running.\n');
  };

  const server = tlsOptions
    ? https.createServer(tlsOptions, requestHandler)
    : http.createServer(requestHandler);
  server.headersTimeout = 15000;
  server.requestTimeout = 15000;
  server.on('error', () => {});

  const wss = new WebSocketServer({ server, maxPayload: 64 * 1024 });
  wss.on('error', () => {});

  wss.on('connection', (ws, req) => {
    const clientIp = (req.socket && req.socket.remoteAddress) || 'unknown';
    const ipHash = hashIp(clientIp);
    const currentIpCount = connectionsPerIp.get(clientIp) || 0;
    if (wss.clients.size > MAX_CONNECTIONS || currentIpCount >= MAX_CONNECTIONS_PER_IP) {
      ws.close(1013, 'Server busy');
      return;
    }
    connectionsPerIp.set(clientIp, currentIpCount + 1);

    /** @type {{ party: Party | null, peerId: string | null }} */
    const session = { party: null, peerId: null };
    ws.isAlive = true;
    let rateCount = 0;
    let rateResetAt = Date.now() + RATE_WINDOW_MS;
    let cleaned = false;

    const cleanupSession = () => {
      if (cleaned) return;
      cleaned = true;
      const c = connectionsPerIp.get(clientIp) || 1;
      if (c <= 1) connectionsPerIp.delete(clientIp);
      else connectionsPerIp.set(clientIp, c - 1);
      if (session.party && session.peerId) {
        removePeerFromParty(session.party, session.peerId, 'disconnected');
        session.party = null;
        session.peerId = null;
      }
    };

    ws.on('pong', () => {
      ws.isAlive = true;
    });

    ws.on('message', (raw, isBinary) => {
      if (isBinary) {
        safeSend(ws, { type: 'error', code: 'BAD_JSON', message: 'Binary audio frames are not accepted by signaling server.' });
        return;
      }

      const now = Date.now();
      if (now >= rateResetAt) {
        rateCount = 0;
        rateResetAt = now + RATE_WINDOW_MS;
      }
      if (++rateCount > MAX_MESSAGES_PER_WINDOW) {
        safeSend(ws, { type: 'error', code: 'RATE_LIMITED', message: 'Too many requests.' });
        return;
      }

      let msg;
      try {
        msg = JSON.parse(raw.toString('utf8'));
      } catch {
        safeSend(ws, { type: 'error', code: 'BAD_JSON', message: 'Invalid JSON payload' });
        return;
      }

      if (!isPlainObject(msg) || typeof msg.type !== 'string') {
        safeSend(ws, { type: 'error', code: 'BAD_MESSAGE', message: 'Missing message type' });
        return;
      }

      try {
        switch (msg.type) {
          case 'create_party': {
            if (session.party && session.peerId) {
              removePeerFromParty(session.party, session.peerId, 'left');
              session.party = null;
              session.peerId = null;
            }

            const code = generatePartyCode();
            if (!code) {
              safeSend(ws, { type: 'error', code: 'SERVER_BUSY', message: 'Server is at party capacity.' });
              return;
            }
            const peerId = generatePeerId();
            const entry = {
              peerId,
              displayName: sanitizeName(msg.displayName),
              joinSeq: 1,
              isMuted: false,
              isDeafened: false,
              isSpeaking: false,
              ipHash,
              ws,
            };

            const party = {
              code,
              locked: false,
              nextSeq: 2,
              epoch: 1,
              hostPeerId: peerId,
              peers: new Map([[peerId, entry]]),
              kickedUntil: new Map(),
            };
            parties.set(code, party);
            session.party = party;
            session.peerId = peerId;

            safeSend(ws, {
              type: 'party_joined',
              selfPeerId: peerId,
              party: serializeParty(party),
            });
            break;
          }

          case 'join_party': {
            if (isJoinRateLimited(ipHash)) {
              safeSend(ws, { type: 'error', code: 'RATE_LIMITED', message: 'Too many failed join attempts. Try again in a minute.' });
              return;
            }
            const code = normalizeCode(msg.code);
            // If caller is already in this exact party, return current snapshot instead of creating a zombie room
            if (session.party && session.party.code === code && session.party.peers.has(session.peerId)) {
              safeSend(ws, {
                type: 'party_joined',
                selfPeerId: session.peerId,
                party: serializeParty(session.party),
              });
              return;
            }

            const targetParty = parties.get(code);
            if (!targetParty) {
              recordFailedJoin(ipHash);
              safeSend(ws, { type: 'error', code: 'PARTY_NOT_FOUND', message: 'Party code not found.' });
              return;
            }
            const bannedUntil = targetParty.kickedUntil.get(ipHash) || 0;
            if (bannedUntil > Date.now()) {
              recordFailedJoin(ipHash);
              safeSend(ws, { type: 'error', code: 'KICK_COOLDOWN', message: 'Please wait before rejoining this party.' });
              return;
            }
            if (targetParty.locked) {
              recordFailedJoin(ipHash);
              safeSend(ws, { type: 'error', code: 'PARTY_LOCKED', message: 'Party is locked by the host.' });
              return;
            }
            if (targetParty.peers.size >= MAX_PEERS_PER_PARTY) {
              recordFailedJoin(ipHash);
              safeSend(ws, { type: 'error', code: 'PARTY_FULL', message: 'Party is full (max 8 players).' });
              return;
            }

            if (session.party && session.peerId) {
              removePeerFromParty(session.party, session.peerId, 'left');
              session.party = null;
              session.peerId = null;
            }

            // Re-fetch in case leaving our previous party changed state
            const party = parties.get(code);
            if (!party) {
              safeSend(ws, { type: 'error', code: 'PARTY_NOT_FOUND', message: 'Party code not found.' });
              return;
            }

            const peerId = generatePeerId();
            const entry = {
              peerId,
              displayName: sanitizeName(msg.displayName),
              joinSeq: party.nextSeq++,
              isMuted: false,
              isDeafened: false,
              isSpeaking: false,
              ipHash,
              ws,
            };

            party.peers.set(peerId, entry);
            session.party = party;
            session.peerId = peerId;

            safeSend(ws, {
              type: 'party_joined',
              selfPeerId: peerId,
              party: serializeParty(party),
            });

            broadcast(
              party,
              {
                type: 'member_joined',
                member: serializeMember(entry, party.hostPeerId),
                party: serializeParty(party),
              },
              peerId
            );
            break;
          }

          case 'leave_party': {
            if (session.party && session.peerId) {
              removePeerFromParty(session.party, session.peerId, 'left');
              session.party = null;
              session.peerId = null;
            }
            safeSend(ws, { type: 'left_party' });
            break;
          }

          case 'state_update': {
            const { party, peerId } = session;
            if (!party || !peerId) return;
            const peer = party.peers.get(peerId);
            if (!peer) return;

            if (typeof msg.isMuted === 'boolean') peer.isMuted = msg.isMuted;
            if (typeof msg.isDeafened === 'boolean') peer.isDeafened = msg.isDeafened;
            if (typeof msg.isSpeaking === 'boolean') peer.isSpeaking = msg.isSpeaking;
            if (typeof msg.displayName === 'string' && msg.displayName.trim().length > 0) {
              peer.displayName = sanitizeName(msg.displayName);
            }

            broadcast(party, {
              type: 'member_updated',
              member: serializeMember(peer, party.hostPeerId),
            });
            break;
          }

          case 'kick_peer': {
            const { party, peerId } = session;
            if (!party || !peerId || !party.peers.has(peerId)) return;
            if (party.hostPeerId !== peerId) {
              safeSend(ws, { type: 'error', code: 'NOT_HOST', message: 'Only the host can kick players.' });
              return;
            }
            const targetId = asString(msg.targetPeerId);
            if (!targetId || targetId === peerId) return;
            const target = party.peers.get(targetId);
            if (!target) return;

            // Ephemeral salted hash cooldown so kicked peers cannot immediately spam-rejoin
            if (target.ipHash) {
              party.kickedUntil.set(target.ipHash, Date.now() + KICK_COOLDOWN_MS);
            }
            safeSend(target.ws, {
              type: 'kicked',
              reason: 'You were removed by the host.',
            });
            removePeerFromParty(party, targetId, 'kicked');
            if (target.ws && target.ws.readyState === target.ws.OPEN) {
              target.ws.close(4001, 'Kicked by host');
            }
            break;
          }

          case 'set_lock': {
            const { party, peerId } = session;
            if (!party || !peerId || !party.peers.has(peerId)) return;
            if (party.hostPeerId !== peerId) {
              safeSend(ws, { type: 'error', code: 'NOT_HOST', message: 'Only the host can lock/unlock the party.' });
              return;
            }
            if (typeof msg.locked !== 'boolean') {
              safeSend(ws, { type: 'error', code: 'BAD_MESSAGE', message: 'locked must be a boolean.' });
              return;
            }
            party.locked = msg.locked;
            broadcast(party, {
              type: 'party_lock_changed',
              locked: party.locked,
            });
            break;
          }

          case 'signal': {
            const { party, peerId } = session;
            if (!party || !peerId || !party.peers.has(peerId)) return;
            const targetId = asString(msg.targetPeerId);
            if (!targetId || targetId === peerId) return;
            const signalType = asString(msg.signalType);
            if (!ALLOWED_SIGNAL_TYPES.has(signalType) || !validateSignalPayload(signalType, msg.payload)) {
              safeSend(ws, { type: 'error', code: 'BAD_SIGNAL', message: 'Invalid signal message.' });
              return;
            }
            const target = party.peers.get(targetId);
            if (!target) return;

            safeSend(target.ws, {
              type: 'signal',
              fromPeerId: peerId,
              signalType,
              payload: msg.payload,
            });
            break;
          }

          case 'ping': {
            safeSend(ws, { type: 'pong', ts: Date.now() });
            break;
          }

          default:
            safeSend(ws, { type: 'error', code: 'UNKNOWN_TYPE', message: `Unknown message type: ${msg.type}` });
        }
      } catch {
        safeSend(ws, { type: 'error', code: 'INTERNAL_ERROR', message: 'Failed to process message.' });
      }
    });

    ws.on('close', cleanupSession);
    ws.on('error', cleanupSession);
  });

  const heartbeat = setInterval(() => {
    for (const ws of wss.clients) {
      if (ws.isAlive === false) {
        ws.terminate();
        continue;
      }
      ws.isAlive = false;
      ws.ping();
    }
  }, HEARTBEAT_INTERVAL_MS);
  if (typeof heartbeat.unref === 'function') heartbeat.unref();

  wss.on('close', () => clearInterval(heartbeat));
  server.on('close', () => {
    clearInterval(heartbeat);
    wss.close();
  });

  return { server, wss, parties };
}

if (require.main === module) {
  let tlsOptions = null;
  if (process.env.TLS_CERT && process.env.TLS_KEY) {
    // Only loaded when operator explicitly supplies TLS cert paths for native WSS
    const tlsFs = require('node:fs');
    tlsOptions = {
      cert: tlsFs.readFileSync(process.env.TLS_CERT),
      key: tlsFs.readFileSync(process.env.TLS_KEY),
    };
  }
  const { server } = createServer(tlsOptions);
  const scheme = tlsOptions ? 'wss' : 'ws';
  server.listen(PORT, '0.0.0.0', () => {
    console.log(`SquadMic signaling server listening on ${scheme}://0.0.0.0:${PORT}`);
  });
}

module.exports = { createServer, MAX_PEERS_PER_PARTY };
