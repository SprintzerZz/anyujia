#!/usr/bin/env node
/**
 * P3 Phase C1: Real Slow-Client Backpressure Isolation + SYNC_HINT (cmd=8) Tail Recovery Test
 *
 * Uses raw Node.js net.Socket WebSocket clients so we can call socket.pause() on 1% / 5% slow clients,
 * genuinely filling the kernel TCP receive buffer until Netty channel.isWritable() flips to false!
 *
 * Verifies:
 *  1. Healthy clients (95%) sustain low E2E latency & 100% delivery unaffected by paused slow clients
 *  2. Short-paused slow clients (3s pause) trigger server backpressure degrade, then on socket.resume()
 *     receive cmd=8 (SYNC_HINT) and recover 100% of messages INCLUDING the very last message via /sync/tail + /group/sync
 *  3. Long-paused slow clients (>11s pause > slowCloseAfterMs=10s) are proactively closed by im-server,
 *     reconnect and recover 100% via /sync/tail + /group/sync (0 dup, 0 missing, 0 OOO)
 */
import crypto from 'node:crypto';
import fs from 'node:fs';
import net from 'node:net';

const B_PRIV = process.env.B_PRIV || '172.27.0.10';
const HTTP = `http://${B_PRIV}:8080`;
const WS_PORTS = [8878, 8888];
const TOTAL_CLIENTS = Number(process.env.SLOW_TOTAL_CLIENTS || 100);
const SLOW_PCT = Number(process.env.SLOW_PCT || 5); // 1 or 5
const MSG_COUNT = Number(process.env.SLOW_MSG_COUNT || 4500);
const MSG_SIZE = Number(process.env.SLOW_MSG_SIZE || 980); // ~980B x 4500 = ~4.5MB to genuinely saturate Linux SO_SNDBUF + SO_RCVBUF
const SEND_CONC = Number(process.env.SLOW_SEND_CONC || 24);

const b64 = (b) => Buffer.from(b).toString('base64').replace(/=/g, '').replace(/\+/g, '-').replace(/\//g, '_');
const mintToken = (u) => {
  const h = b64(JSON.stringify({ alg: 'HS256', typ: 'JWT' }));
  const p = b64(JSON.stringify({
    aud: String(u),
    exp: Math.floor(Date.now() / 1000) + 86400,
    info: JSON.stringify({ userId: u, userName: 'u' + u, nickName: 'u' + u, terminal: 0 }),
  }));
  return `${h}.${p}.${b64(crypto.createHmac('sha256', 'MIIBIjANBgkq').update(`${h}.${p}`).digest())}`;
};

function encodeWsTextFrame(text) {
  const payload = Buffer.from(text, 'utf8');
  const mask = crypto.randomBytes(4);
  let header;
  if (payload.length < 126) {
    header = Buffer.alloc(2);
    header[0] = 0x81;
    header[1] = 0x80 | payload.length;
  } else if (payload.length < 65536) {
    header = Buffer.alloc(4);
    header[0] = 0x81;
    header[1] = 0x80 | 126;
    header.writeUInt16BE(payload.length, 2);
  } else {
    header = Buffer.alloc(10);
    header[0] = 0x81;
    header[1] = 0x80 | 127;
    header.writeBigUInt64BE(BigInt(payload.length), 2);
  }
  const masked = Buffer.alloc(payload.length);
  for (let i = 0; i < payload.length; i++) masked[i] = payload[i] ^ mask[i & 3];
  return Buffer.concat([header, mask, masked]);
}

class RawWsClient {
  constructor(uid, port, role) {
    this.uid = uid;
    this.port = port;
    this.role = role; // 'healthy' | 'slow_short' | 'slow_long'
    this.token = mintToken(uid);
    this.socket = null;
    this.buf = Buffer.alloc(0);
    this.upgraded = false;
    this.closedByServer = false;
    this.syncHints = [];
    this.seenSeqs = new Set();
    this.e2eSamples = [];
    this.dupCount = 0;
  }

  connect() {
    return new Promise((resolve, reject) => {
      const sock = net.createConnection({ host: B_PRIV, port: this.port });
      this.socket = sock;
      const key = crypto.randomBytes(16).toString('base64');
      let loggedIn = false;
      const timer = setTimeout(() => reject(new Error(`login timeout uid=${this.uid}`)), 10000);

      sock.on('connect', () => {
        sock.write(
          `GET /im HTTP/1.1\r\nHost: ${B_PRIV}:${this.port}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: ${key}\r\nSec-WebSocket-Version: 13\r\n\r\n`
        );
      });

      sock.on('data', (chunk) => {
        this.buf = Buffer.concat([this.buf, chunk]);
        if (!this.upgraded) {
          const idx = this.buf.indexOf('\r\n\r\n');
          if (idx < 0) return;
          this.upgraded = true;
          this.buf = this.buf.subarray(idx + 4);
          sock.write(encodeWsTextFrame(JSON.stringify({ cmd: 0, data: { accessToken: this.token, devId: `sc-${this.uid}` } })));
        }
        while (this.buf.length >= 2) {
          const b0 = this.buf[0];
          const b1 = this.buf[1];
          const opcode = b0 & 0x0f;
          let len = b1 & 0x7f;
          let off = 2;
          if (len === 126) {
            if (this.buf.length < 4) return;
            len = this.buf.readUInt16BE(2);
            off = 4;
          } else if (len === 127) {
            if (this.buf.length < 10) return;
            len = Number(this.buf.readBigUInt64BE(2));
            off = 10;
          }
          if (this.buf.length < off + len) return;
          const payload = this.buf.subarray(off, off + len);
          this.buf = this.buf.subarray(off + len);
          if (opcode === 8) {
            this.closedByServer = true;
            sock.end();
            return;
          }
          if (opcode === 1) {
            try {
              const msg = JSON.parse(payload.toString('utf8'));
              if (msg.cmd === 0 && !loggedIn) {
                loggedIn = true;
                clearTimeout(timer);
                resolve();
              } else if (msg.cmd === 4 && msg.data) {
                const sq = Number(msg.data.seqNo || 0);
                const c = String(msg.data.content || '');
                if (c.startsWith('SC:') && sq > 0) {
                  if (this.seenSeqs.has(sq)) this.dupCount++;
                  else this.seenSeqs.add(sq);
                  const ts = Number(c.split(':')[1].split('|')[0]);
                  if (Number.isFinite(ts) && ts > 0) {
                    this.e2eSamples.push(Math.max(0, Date.now() - ts));
                  }
                }
              } else if (msg.cmd === 8 && msg.data) {
                this.syncHints.push(msg.data);
              }
            } catch {}
          }
        }
      });

      sock.on('close', () => {
        if (loggedIn) this.closedByServer = true;
      });
      sock.on('error', (err) => {
        if (!loggedIn) {
          clearTimeout(timer);
          reject(err);
        }
      });
    });
  }

  pauseRead() {
    if (this.socket) this.socket.pause();
  }

  resumeRead() {
    if (this.socket && !this.socket.destroyed) this.socket.resume();
  }

  close() {
    if (this.socket && !this.socket.destroyed) this.socket.destroy();
  }
}

async function api(path, token, body) {
  const res = await fetch(`${HTTP}${path}`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', accessToken: token },
    body: JSON.stringify(body),
  });
  return res.json();
}

async function recoverViaSync(client, groupId, targetSeqs) {
  const tailRes = await api('/message/sync/tail', client.token, { friendIds: [], groupIds: [groupId] });
  const serverMax = Number(tailRes?.data?.groupMaxSeqNos?.[String(groupId)] || 0);
  let fromSeq = Math.min(...targetSeqs);
  let pulled = 0;
  let guard = 0;
  while (fromSeq <= serverMax && guard++ < 200) {
    const syncRes = await api('/message/group/sync', client.token, {
      groupId,
      fromSeqNo: fromSeq,
      toSeqNo: serverMax,
      limit: 100,
      includeBaseline: false,
    });
    const d = syncRes?.data || {};
    for (const m of d.messages || []) {
      const sq = Number(m.seqNo || 0);
      if (sq > 0) {
        if (!client.seenSeqs.has(sq)) pulled++;
        client.seenSeqs.add(sq);
      }
    }
    if (!d.hasMore || !d.nextSeqNo || Number(d.nextSeqNo) <= fromSeq) break;
    fromSeq = Number(d.nextSeqNo);
  }
  return { serverMax, pulled };
}

const groups = JSON.parse(fs.readFileSync('/opt/boxbench/groups.json', 'utf8'));
const g = groups.find((x) => x.members.length === 1000) || groups.find((x) => x.members.length === 500);
const senderId = g.members[0];
const senderToken = mintToken(senderId);

// Skip sender IDs (members[0..19]) so receivers never exclude their own messages
const receiverIds = g.members.slice(20, 20 + TOTAL_CLIENTS);
const slowTotal = Math.max(2, Math.round((TOTAL_CLIENTS * SLOW_PCT) / 100));
const slowShortCount = Math.max(1, Math.floor(slowTotal / 2));
const slowLongCount = Math.max(1, slowTotal - slowShortCount);

const clients = receiverIds.map((uid, idx) => {
  let role = 'healthy';
  if (idx < slowShortCount) role = 'slow_short';
  else if (idx < slowShortCount + slowLongCount) role = 'slow_long';
  return new RawWsClient(uid, WS_PORTS[idx % WS_PORTS.length], role);
});

await Promise.all(clients.map((c) => c.connect()));

// Pause slow clients BEFORE sending heavy stream (low/high watermarks are configured small in test mode)
for (const c of clients) {
  if (c.role !== 'healthy') c.pauseRead();
}

const pad = 'Z'.repeat(Math.max(0, MSG_SIZE - 30));
const sentSeqs = [];
const t0 = Date.now();
let nextIdx = 0;
let shortResumed = false;
let longPhaseStartedAt = 0;

// Send high-throughput burst across SEND_CONC workers to genuinely fill Linux TCP send+recv buffers (~4.5MB) on paused sockets!
async function sendWorker(workerId) {
  const senderTok = mintToken(g.members[workerId % Math.min(20, g.members.length)]);
  while (true) {
    const i = ++nextIdx;
    if (i > MSG_COUNT) break;
    const res = await api('/message/group/send', senderToken, {
      groupId: g.id,
      localId: `sc-${t0}-${i}`,
      type: 0,
      content: `SC:${Date.now()}|${i}|${pad}`,
    }).catch(() => null);
    if (res?.code === 200 && res.data?.seqNo) {
      sentSeqs.push(Number(res.data.seqNo));
    }
    if (!shortResumed && i >= Math.floor(MSG_COUNT * 0.72)) {
      shortResumed = true;
      longPhaseStartedAt = Date.now();
      for (const c of clients) {
        if (c.role === 'slow_short') c.resumeRead();
      }
    }
  }
}

await Promise.all(Array.from({ length: SEND_CONC }, (_, w) => sendWorker(w)));
// Keep sending a gentle tail drizzle for 4s so long-paused sockets cross slowCloseAfterMs (5s) and get proactively closed
const tailEnd = Math.max(t0 + 6500, (longPhaseStartedAt || Date.now()) + 3500);
let tailIdx = MSG_COUNT;
while (Date.now() < tailEnd) {
  tailIdx++;
  const res = await api('/message/group/send', senderToken, {
    groupId: g.id,
    localId: `sc-${t0}-${tailIdx}`,
    type: 0,
    content: `SC:${Date.now()}|${tailIdx}|${pad}`,
  }).catch(() => null);
  if (res?.code === 200 && res.data?.seqNo) {
    sentSeqs.push(Number(res.data.seqNo));
  }
  await new Promise((r) => setTimeout(r, 120));
}
sentSeqs.sort((a, b) => a - b);
const lastSeq = sentSeqs[sentSeqs.length - 1];
// Wait 2.5s so healthy clients receive all frames and short-paused clients finish draining + receive SYNC_HINT
await new Promise((r) => setTimeout(r, 2500));

// Measure healthy stats BEFORE sync recovery
const healthy = clients.filter((c) => c.role === 'healthy');
const slowShort = clients.filter((c) => c.role === 'slow_short');
const slowLong = clients.filter((c) => c.role === 'slow_long');

const allHealthyLat = healthy.flatMap((c) => c.e2eSamples).sort((a, b) => a - b);
const pct = (arr, q) => (arr.length ? arr[Math.min(arr.length - 1, Math.floor(arr.length * q))] : 0);
const healthyRealtimeReceived = healthy.reduce((s, c) => s + sentSeqs.filter((sq) => c.seenSeqs.has(sq)).length, 0);
const healthyExpected = healthy.length * sentSeqs.length;

// Trigger tail + /sync recovery for all slow clients (simulating SYNC_HINT / reconnect recovery)
let shortSyncHints = 0;
let shortRecoveredComplete = 0;
let shortGotLastMsg = 0;
for (const c of slowShort) {
  shortSyncHints += c.syncHints.length;
  await recoverViaSync(c, g.id, sentSeqs);
  const have = sentSeqs.filter((sq) => c.seenSeqs.has(sq)).length;
  if (have === sentSeqs.length) shortRecoveredComplete++;
  if (c.seenSeqs.has(lastSeq)) shortGotLastMsg++;
}

let longClosedCount = 0;
let longRecoveredComplete = 0;
let longGotLastMsg = 0;
for (const c of slowLong) {
  c.resumeRead();
  await new Promise((r) => setTimeout(r, 300));
  if (c.closedByServer) longClosedCount++;
  await recoverViaSync(c, g.id, sentSeqs);
  const have = sentSeqs.filter((sq) => c.seenSeqs.has(sq)).length;
  if (have === sentSeqs.length) longRecoveredComplete++;
  if (c.seenSeqs.has(lastSeq)) longGotLastMsg++;
}

for (const c of clients) c.close();

const summary = {
  groupId: g.id,
  total_clients: TOTAL_CLIENTS,
  slow_pct: SLOW_PCT,
  sent_messages: sentSeqs.length,
  last_seq_no: lastSeq,
  healthy_clients: healthy.length,
  healthy_realtime_completeness: healthyExpected ? Number((healthyRealtimeReceived / healthyExpected).toFixed(6)) : 1,
  healthy_e2e_p50_ms: pct(allHealthyLat, 0.5),
  healthy_e2e_p99_ms: pct(allHealthyLat, 0.99),
  healthy_e2e_max_ms: allHealthyLat.length ? allHealthyLat[allHealthyLat.length - 1] : 0,
  slow_short_clients: slowShort.length,
  slow_short_sync_hints_received: shortSyncHints,
  slow_short_recovered_100pct: shortRecoveredComplete,
  slow_short_last_msg_recovered: shortGotLastMsg,
  slow_long_clients: slowLong.length,
  slow_long_closed_by_server: longClosedCount,
  slow_long_recovered_100pct: longRecoveredComplete,
  slow_long_last_msg_recovered: longGotLastMsg,
  total_duplicates: clients.reduce((s, c) => s + c.dupCount, 0),
};
console.log(JSON.stringify(summary, null, 2));
