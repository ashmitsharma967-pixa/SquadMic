'use strict';

const assert = require('assert');
const WebSocket = require('ws');
const { createServer, MAX_PEERS_PER_PARTY } = require('./server');

function connectClient(port) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(`ws://127.0.0.1:${port}`);
    const queue = [];
    const waiters = [];

    ws.on('message', (data) => {
      const parsed = JSON.parse(data.toString('utf8'));
      const idx = waiters.findIndex((w) => w.predicate(parsed));
      if (idx !== -1) {
        const waiter = waiters.splice(idx, 1)[0];
        clearTimeout(waiter.timer);
        waiter.resolve(parsed);
      } else {
        queue.push(parsed);
      }
    });

    ws.once('open', () => {
      resolve({
        ws,
        send(obj) {
          ws.send(JSON.stringify(obj));
        },
        waitFor(predicate, label = 'message', timeoutMs = 2000) {
          const existingIdx = queue.findIndex(predicate);
          if (existingIdx !== -1) {
            return Promise.resolve(queue.splice(existingIdx, 1)[0]);
          }
          return new Promise((res, rej) => {
            const timer = setTimeout(() => {
              const i = waiters.findIndex((w) => w.timer === timer);
              if (i !== -1) waiters.splice(i, 1);
              rej(new Error(`Timed out waiting for ${label}`));
            }, timeoutMs);
            waiters.push({ predicate, resolve: res, timer });
          });
        },
        close() {
          return new Promise((res) => {
            if (ws.readyState === WebSocket.CLOSED) return res();
            ws.once('close', res);
            ws.close();
          });
        },
      });
    });

    ws.once('error', reject);
  });
}

async function runTests() {
  const { server, parties } = createServer();
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const { port } = server.address();
  const clients = [];

  try {
    console.log('1) Create party & verify host');
    const c1 = await connectClient(port);
    clients.push(c1);
    c1.send({ type: 'create_party', displayName: 'Alpha' });
    const joined1 = await c1.waitFor((m) => m.type === 'party_joined', 'c1 joined');
    const code = joined1.party.code;
    assert.strictEqual(code.length, 6);
    assert.strictEqual(joined1.party.hostPeerId, joined1.selfPeerId);
    assert.strictEqual(joined1.party.members.length, 1);

    console.log(`2) Fill party to ${MAX_PEERS_PER_PARTY} peers & reject #9`);
    for (let i = 2; i <= MAX_PEERS_PER_PARTY; i++) {
      const c = await connectClient(port);
      clients.push(c);
      c.send({ type: 'join_party', code, displayName: `Player${i}` });
      const j = await c.waitFor((m) => m.type === 'party_joined', `c${i} joined`);
      assert.strictEqual(j.party.members.length, i);
      c._peerId = j.selfPeerId;
    }
    const c9 = await connectClient(port);
    c9.send({ type: 'join_party', code, displayName: 'Extra' });
    const fullErr = await c9.waitFor((m) => m.type === 'error', 'party full');
    assert.strictEqual(fullErr.code, 'PARTY_FULL');
    await c9.close();

    console.log('3) Verify SDP/ICE signal relay');
    const targetPeerId = clients[1]._peerId;
    c1.send({
      type: 'signal',
      targetPeerId,
      signalType: 'offer',
      payload: { sdp: 'v=0 fake-sdp' },
    });
    const relayed = await clients[1].waitFor((m) => m.type === 'signal', 'relayed signal');
    assert.strictEqual(relayed.fromPeerId, joined1.selfPeerId);
    assert.strictEqual(relayed.signalType, 'offer');
    assert.strictEqual(relayed.payload.sdp, 'v=0 fake-sdp');

    console.log('4) Verify non-host cannot lock or kick');
    clients[1].send({ type: 'set_lock', locked: true });
    const notHostErr = await clients[1].waitFor((m) => m.type === 'error', 'not host error');
    assert.strictEqual(notHostErr.code, 'NOT_HOST');

    console.log('5) Verify automatic host migration when host leaves');
    const expectedNewHostId = clients[1]._peerId;
    const hostChangedPromise = clients[2].waitFor((m) => m.type === 'host_changed', 'host_changed');
    await c1.close();
    const hostChanged = await hostChangedPromise;
    assert.strictEqual(hostChanged.newHostPeerId, expectedNewHostId);
    assert.strictEqual(hostChanged.previousHostPeerId, joined1.selfPeerId);
    assert.strictEqual(hostChanged.epoch, 2);

    console.log('6) Verify new host can lock party & kick a player');
    const lockedPromise = clients[2].waitFor((m) => m.type === 'party_lock_changed', 'lock changed');
    clients[1].send({ type: 'set_lock', locked: true });
    const lockedMsg = await lockedPromise;
    assert.strictEqual(lockedMsg.locked, true);

    const kickedTarget = clients[7];
    const kickedPromise = kickedTarget.waitFor((m) => m.type === 'kicked', 'kicked');
    clients[1].send({ type: 'kick_peer', targetPeerId: kickedTarget._peerId });
    await kickedPromise;

    console.log('7) Verify multi-hop host migration (host #2 leaves -> #3 becomes host)');
    const expectedThirdHostId = clients[2]._peerId;
    const hop2Promise = clients[3].waitFor(
      (m) => m.type === 'host_changed' && m.epoch === 3,
      'host_changed hop 2'
    );
    await clients[1].close();
    const hop2 = await hop2Promise;
    assert.strictEqual(hop2.newHostPeerId, expectedThirdHostId);
    assert.strictEqual(hop2.epoch, 3);

    console.log('8) Verify server rejects non-JSON/raw audio payloads & saves zero files');
    clients[2].ws.send(Buffer.from([0x53, 0x51, 0x4d, 0x56, 0x00, 0x01]));
    const badJsonErr = await clients[2].waitFor((m) => m.type === 'error', 'BAD_JSON error');
    assert.strictEqual(badJsonErr.code, 'BAD_JSON');

    const fs = require('fs');
    const serverSrc = fs.readFileSync(require.resolve('./server'), 'utf8');
    for (const forbidden of ['require(\'fs\')', 'require("fs")', 'createWriteStream', 'writeFile', 'appendFile', '.wav', '.mp3', '.pcm']) {
      assert.strictEqual(serverSrc.includes(forbidden), false, `server.js must not contain ${forbidden}`);
    }

    console.log('9) Verify room cleanup when all leave');
    for (let i = 2; i < clients.length; i++) {
      await clients[i].close();
    }
    await new Promise((r) => setTimeout(r, 100));
    assert.strictEqual(parties.size, 0);

    console.log('10) Verify String() crash vectors do not kill server');
    const attacker = await connectClient(port);
    clients.push(attacker);
    for (const badMsg of [
      { type: 'create_party', displayName: { toString: 'x' } },
      { type: 'join_party', code: { toString: 1 }, displayName: { valueOf: 2 } },
      { type: 'kick_peer', targetPeerId: { toString: 'y' } },
      { type: 'signal', targetPeerId: { toString: 'z' }, signalType: { toString: 'w' }, payload: {} },
    ]) {
      attacker.send(badMsg);
    }
    await attacker.waitFor((m) => m.type === 'party_joined', 'step 10 safe create');
    attacker.send({ type: 'ping' });
    await attacker.waitFor((m) => m.type === 'pong', 'server alive after crash vectors');

    console.log('11) Verify binary JSON frame rejected & strict boolean set_lock');
    attacker.ws.send(Buffer.from('{"type":"ping"}'));
    const binErr = await attacker.waitFor((m) => m.type === 'error' && m.code === 'BAD_JSON', 'binary rejected');
    assert.strictEqual(binErr.code, 'BAD_JSON');

    console.log('12) Verify sole member self-rejoin keeps host & avoids zombie room');
    attacker.send({ type: 'create_party', displayName: 'A\x00\x1b[31m\u202eB' });
    const soloJoined = await attacker.waitFor((m) => m.type === 'party_joined', 'solo created');
    assert.strictEqual(soloJoined.party.members[0].displayName.includes('\x00'), false);
    assert.strictEqual(soloJoined.party.members[0].displayName.includes('\u202e'), false);
    attacker.send({ type: 'join_party', code: soloJoined.party.code, displayName: 'Same' });
    const soloAgain = await attacker.waitFor((m) => m.type === 'party_joined', 'solo rejoin');
    assert.strictEqual(soloAgain.party.hostPeerId, soloAgain.selfPeerId);
    assert.strictEqual(parties.has(soloJoined.party.code), true);
    attacker.send({ type: 'set_lock', locked: 'false' });
    const badLockErr = await attacker.waitFor((m) => m.type === 'error' && m.code === 'BAD_MESSAGE', 'strict bool');
    assert.strictEqual(badLockErr.code, 'BAD_MESSAGE');
    attacker.send({ type: 'create_party', displayName: '1234567890123456789🔥' });
    const emojiJoined = await attacker.waitFor((m) => m.type === 'party_joined', 'emoji truncation');
    assert.strictEqual(/[\uD800-\uDBFF]$/.test(emojiJoined.party.members[0].displayName), false);
    await attacker.close();

    console.log('13) Verify /health?check=1 hides live counts & sets security headers');
    const http = require('http');
    const healthRes = await new Promise((resolve, reject) => {
      http.get(`http://127.0.0.1:${port}/health?check=1`, (res) => {
        let body = '';
        res.on('data', (c) => (body += c));
        res.on('end', () => resolve({ headers: res.headers, body }));
      }).on('error', reject);
    });
    assert.strictEqual(healthRes.headers['x-content-type-options'], 'nosniff');
    assert.strictEqual(healthRes.headers['x-frame-options'], 'DENY');
    assert.strictEqual(healthRes.headers['referrer-policy'], 'no-referrer');
    assert.strictEqual(healthRes.headers['cache-control'], 'no-store');
    const healthJson = JSON.parse(healthRes.body);
    assert.strictEqual(healthJson.status, 'ok');
    assert.strictEqual(healthJson.parties, undefined);
    assert.strictEqual(healthJson.peers, undefined);

    console.log('14) Verify strict signal payload schema validation & kick cooldown');
    const hostA = await connectClient(port);
    const peerB = await connectClient(port);
    clients.push(hostA, peerB);
    hostA.send({ type: 'create_party', displayName: 'HostA' });
    const aJoined = await hostA.waitFor((m) => m.type === 'party_joined', 'hostA created');
    peerB.send({ type: 'join_party', code: aJoined.party.code, displayName: 'PeerB' });
    const bJoined = await peerB.waitFor((m) => m.type === 'party_joined', 'peerB joined');
    hostA.send({ type: 'signal', targetPeerId: bJoined.selfPeerId, signalType: 'fake', payload: { sdp: 'x' } });
    const badSig1 = await hostA.waitFor((m) => m.type === 'error' && m.code === 'BAD_SIGNAL', 'bad signalType');
    assert.strictEqual(badSig1.code, 'BAD_SIGNAL');
    hostA.send({ type: 'signal', targetPeerId: bJoined.selfPeerId, signalType: 'offer', payload: { notSdp: 1 } });
    const badSig2 = await hostA.waitFor((m) => m.type === 'error' && m.code === 'BAD_SIGNAL', 'bad payload');
    assert.strictEqual(badSig2.code, 'BAD_SIGNAL');
    hostA.send({ type: 'kick_peer', targetPeerId: bJoined.selfPeerId });
    await peerB.waitFor((m) => m.type === 'kicked', 'peerB kicked');
    const peerB2 = await connectClient(port);
    clients.push(peerB2);
    peerB2.send({ type: 'join_party', code: aJoined.party.code, displayName: 'PeerB2' });
    const coolErr = await peerB2.waitFor((m) => m.type === 'error', 'kick cooldown');
    assert.strictEqual(coolErr.code, 'KICK_COOLDOWN');

    console.log('15) Verify failed-join brute-force rate limit');
    for (let i = 0; i < 16; i++) {
      peerB2.send({ type: 'join_party', code: 'ZZZZZZ', displayName: 'Guess' });
    }
    const rlErr = await peerB2.waitFor((m) => m.type === 'error' && m.code === 'RATE_LIMITED', 'rate limited');
    assert.strictEqual(rlErr.code, 'RATE_LIMITED');

    await hostA.close();
    await peerB.close();
    await peerB2.close();
    await new Promise((r) => setTimeout(r, 100));
    assert.strictEqual(parties.size, 0);

    console.log('ALL SIGNALING SERVER & SECURITY REGRESSION TESTS PASSED ✅');
  } finally {
    await Promise.all(clients.map((c) => c.close().catch(() => {})));
    await new Promise((r) => server.close(r));
  }
}

runTests().catch((err) => {
  console.error(err);
  process.exit(1);
});
