#!/usr/bin/env node
/**
 * Box-IM Topic 2: Message Ordering & Reliability Benchmark Suite (Scenarios S1 - S10)
 * Strictly reuses the REAL client MessageReorderCoordinator from im-uniapp/common/messageReorder.js
 * (identical semantics to im-web/src/utils/messageReorder.ts).
 *
 * Usage:
 *   node ordering_bench.mjs --scenario s1 --gid 101 --senders 50 --count 10000 --delay-max 200 --delay-ratio 0.3 --out /opt/boxbench/results/t2_s1.json
 *   node ordering_bench.mjs --scenario s2|s3|s4|s5|s6|s7|s8|s9|s10 ...
 */
import crypto from 'node:crypto';
import fs from 'node:fs';
import { performance } from 'node:perf_hooks';
import { MessageReorderCoordinator, dedupeAndSortMessages } from '/opt/boxbench/ordering/messageReorder.js';

const HTTP_BASE = process.env.HTTP_BASE || 'http://172.27.0.12:8080';
const WS_URLS = (process.env.WS_URLS || 'ws://172.27.0.12:8878/im,ws://172.27.0.12:8888/im').split(',');
const JWT_SECRET = process.env.JWT_SECRET || 'MIIBIjANBgkq';
const GROUPS_FILE = process.env.GROUPS_FILE || '/opt/boxbench/groups.json';

function parseArgs() {
  const args = {};
  const argv = process.argv.slice(2);
  for (let i = 0; i < argv.length; i++) {
    if (argv[i].startsWith('--')) {
      const k = argv[i].slice(2);
      const next = argv[i + 1];
      if (!next || next.startsWith('--')) {
        args[k] = true;
      } else {
        args[k] = next;
        i++;
      }
    }
  }
  return args;
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function b64url(buf) {
  return Buffer.from(buf).toString('base64').replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
}

const tokenCache = new Map();
function mintToken(uid) {
  if (tokenCache.has(uid)) return tokenCache.get(uid);
  const info = JSON.stringify({ userId: uid, terminal: 0, userName: `u${uid}`, nickName: `u${uid}` });
  const hdr = b64url(JSON.stringify({ alg: 'HS256', typ: 'JWT' }));
  const pl = b64url(JSON.stringify({ aud: String(uid), info, exp: Math.floor(Date.now() / 1000) + 86400 }));
  const sig = b64url(crypto.createHmac('sha256', JWT_SECRET).update(`${hdr}.${pl}`).digest());
  const tok = `${hdr}.${pl}.${sig}`;
  tokenCache.set(uid, tok);
  return tok;
}

function stats(arr) {
  if (!arr || arr.length === 0) {
    return { count: 0, avg_ms: 0, p50_ms: 0, p95_ms: 0, p99_ms: 0, max_ms: 0 };
  }
  const sorted = Float64Array.from(arr).sort();
  const n = sorted.length;
  let sum = 0;
  for (let i = 0; i < n; i++) sum += sorted[i];
  const q = (p) => sorted[Math.min(n - 1, Math.floor(p * (n - 1)))];
  return {
    count: n,
    avg_ms: +(sum / n).toFixed(3),
    p50_ms: +q(0.5).toFixed(3),
    p95_ms: +q(0.95).toFixed(3),
    p99_ms: +q(0.99).toFixed(3),
    max_ms: +sorted[n - 1].toFixed(3),
  };
}

let reqSeq = 0;
async function api(method, path, uid, body, timeoutMs = 15000) {
  const headers = { 'Content-Type': 'application/json' };
  if (uid != null) headers.accessToken = mintToken(uid);
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), timeoutMs);
  const t0 = performance.now();
  try {
    const res = await fetch(`${HTTP_BASE}${path}`, {
      method,
      headers,
      body: body !== undefined ? JSON.stringify(body) : undefined,
      signal: ctrl.signal,
    });
    const text = await res.text();
    let json = null;
    try { json = JSON.parse(text); } catch {}
    return {
      status: res.status,
      ms: performance.now() - t0,
      upstream: res.headers.get('x-upstream') || '',
      json,
      text,
      timedOut: false,
    };
  } catch (e) {
    return {
      status: 0,
      ms: performance.now() - t0,
      upstream: '',
      json: null,
      text: String(e),
      timedOut: e.name === 'AbortError',
      error: e,
    };
  } finally {
    clearTimeout(timer);
  }
}

// Broadcast fault config / metrics across BOTH im-platform instances!
async function faultPost(subpath, body) {
  const [r1, r2] = await Promise.all([
    api('POST', `/bench-p1/bench/fault${subpath}`, null, body),
    api('POST', `/bench-p2/bench/fault${subpath}`, null, body),
  ]);
  return { p1: r1.json?.data, p2: r2.json?.data };
}

async function faultMetrics(buckets = false) {
  const qs = buckets ? '?buckets=true' : '';
  const [r1, r2] = await Promise.all([
    api('GET', `/bench-p1/bench/fault/metrics${qs}`, null),
    api('GET', `/bench-p2/bench/fault/metrics${qs}`, null),
  ]);
  const d1 = r1.json?.data || {};
  const d2 = r2.json?.data || {};
  const sumKeys = [
    'syncRequestsTotal', 'syncRequestsAccepted', 'syncRequestsRateLimited',
    'syncFlushPendingCalls', 'syncDbQueries', 'tailCheckCalls',
    'groupBatchFlushes', 'groupBatchRows', 'privateBatchFlushes', 'privateBatchRows',
  ];
  const agg = {};
  for (const k of sumKeys) agg[k] = Number(d1[k] || 0) + Number(d2[k] || 0);
  if (buckets) {
    const merged = {};
    for (const src of [d1.syncRequest10msBuckets || {}, d2.syncRequest10msBuckets || {}]) {
      for (const [k, v] of Object.entries(src)) {
        merged[k] = (merged[k] || 0) + Number(v || 0);
      }
    }
    agg.syncRequest10msBuckets = merged;
  }
  return { agg, p1: d1, p2: d2 };
}

function loadGroup(gid) {
  const all = JSON.parse(fs.readFileSync(GROUPS_FILE, 'utf8'));
  const g = all.find((x) => Number(x.id) === Number(gid));
  if (!g) throw new Error(`Group ${gid} not found in ${GROUPS_FILE}`);
  return g;
}

class RealOrderClient {
  constructor(uid, wsUrl, coordinatorOpts = {}) {
    this.uid = uid;
    this.wsUrl = wsUrl;
    this.ws = null;
    this.convs = new Map();
    this.rawArrivals = new Map(); // convKey -> [{seqNo, id, ts, content}]
    this.committed = new Map(); // convKey -> [{seqNo, id, commitAt, source}]
    this.arrivalTs = new Map(); // `${convKey}:${seqNo}` -> ts
    this.reorderWaitMs = [];
    this.e2eCommitMs = [];
    this.maxBufferLen = 0;
    this.bufferLenSamples = [];
    this.duplicateCallbacks = 0;
    this.localMatches = 0;
    this.syncCalls = 0;
    this.syncErrors = 0;
    this.syncRateLimited = 0;
    this.syncLatencies = [];
    this.syncCallTimestamps = [];
    this.onWsMessageHook = null; // optional (frame, client) => boolean (return false to drop/delay)
    this.fetchSyncOverride = null;
    this.closed = false;
    this.hbTimer = null;

    this.coord = new MessageReorderCoordinator(
      {
        getConversation: (k) => this.convs.get(k),
        isPrivateConv: (c) => c.type === 'PRIVATE',
        isGroupConv: (c) => c.type === 'GROUP',
        onMatchLocalSending: async (k, msg) => {
          const conv = this.convs.get(k);
          if (conv && conv.pendingLocal && msg.localId && conv.pendingLocal.has(msg.localId)) {
            conv.pendingLocal.delete(msg.localId);
            this.localMatches++;
            return true;
          }
          return false;
        },
        onDuplicateMessage: async () => {
          this.duplicateCallbacks++;
        },
        onCommitBatch: async (k, batch) => {
          const now = Date.now();
          let list = this.committed.get(k);
          if (!list) { list = []; this.committed.set(k, list); }
          for (const item of batch) {
            const m = item.message;
            const seqNo = Number(m.seqNo || 0);
            list.push({ seqNo, id: Number(m.id || 0), status: m.status, content: m.content, source: item.source, commitAt: now });
            const arrAt = this.arrivalTs.get(`${k}:${seqNo}`);
            if (arrAt != null) {
              this.reorderWaitMs.push(Math.max(0, now - arrAt));
            }
            if (typeof m.content === 'string' && m.content.startsWith('t:')) {
              const bar = m.content.indexOf('|');
              const sentMs = Number(m.content.slice(2, bar > 0 ? bar : undefined));
              if (Number.isFinite(sentMs) && sentMs > 0) {
                this.e2eCommitMs.push(Math.max(0, now - sentMs));
              }
            }
          }
        },
        onSaveConversation: async () => {},
        fetchSync: async (conv, req) => {
          this.syncCalls++;
          this.syncCallTimestamps.push(Date.now());
          if (this.fetchSyncOverride) {
            return this.fetchSyncOverride(conv, req);
          }
          const path = conv.type === 'GROUP' ? '/message/group/sync' : '/message/private/sync';
          const body = conv.type === 'GROUP'
            ? { groupId: conv.targetId, ...req }
            : { friendId: conv.targetId, ...req };
          const r = await api('POST', path, this.uid, body, 10000);
          this.syncLatencies.push(r.ms);
          if (r.status === 429 || r.json?.code === 429 || (r.json?.message && r.json.message.includes('频繁'))) {
            this.syncRateLimited++;
            this.syncErrors++;
            throw new Error(`429 rate limited: ${r.text}`);
          }
          if (r.status !== 200 || r.json?.code !== 200) {
            this.syncErrors++;
            throw new Error(`sync failed status=${r.status} body=${r.text}`);
          }
          return r.json.data;
        },
        fetchTails: async (friendIds, groupIds) => {
          const r = await api('POST', '/message/sync/tail', this.uid, { friendIds, groupIds }, 10000);
          if (r.status !== 200 || r.json?.code !== 200) {
            throw new Error(`tail failed: ${r.status} ${r.text}`);
          }
          return r.json.data;
        },
      },
      coordinatorOpts
    );
  }

  ensureConv(convKey, type, targetId, initContinuous = 0) {
    if (!this.convs.has(convKey)) {
      this.convs.set(convKey, {
        targetId,
        type,
        continuousSeqNo: initContinuous,
        maxSeqNo: initContinuous,
        maxMessageId: 0,
        minSeqNo: 0,
        pendingLocal: new Set(),
      });
    }
    return this.convs.get(convKey);
  }

  async connect() {
    return new Promise((resolve, reject) => {
      const ws = new WebSocket(this.wsUrl);
      this.ws = ws;
      let ok = false;
      const timer = setTimeout(() => {
        if (!ok) { try { ws.close(); } catch {} reject(new Error(`WS timeout u${this.uid}`)); }
      }, 15000);

      ws.addEventListener('open', () => {
        ws.send(JSON.stringify({ cmd: 0, data: { accessToken: mintToken(this.uid), devId: `ord-${this.uid}` } }));
      });
      ws.addEventListener('message', (ev) => {
        let frame;
        try { frame = JSON.parse(String(ev.data)); } catch { return; }
        if (frame.cmd === 0 && !ok) {
          ok = true;
          clearTimeout(timer);
          this.hbTimer = setInterval(() => {
            if (this.ws && this.ws.readyState === WebSocket.OPEN) {
              this.ws.send('{"cmd":1,"data":{}}');
            }
          }, 20000);
          resolve(this);
          return;
        }
        if (frame.cmd === 3 || frame.cmd === 4) {
          if (this.onWsMessageHook && this.onWsMessageHook(frame, this) === false) {
            return;
          }
          this.handleIncomingFrame(frame);
        }
      });
      ws.addEventListener('error', (err) => {
        if (!ok) { clearTimeout(timer); reject(err); }
      });
    });
  }

  handleIncomingFrame(frame, source = 'realtime') {
    const d = frame.data;
    if (!d) return;
    if (frame.cmd === 3 && Number(d.recvId) !== this.uid && Number(d.sendId) !== this.uid) return;
    const isGroup = frame.cmd === 4;
    const targetId = isGroup ? Number(d.groupId) : (Number(d.sendId) === this.uid ? Number(d.recvId) : Number(d.sendId));
    const convKey = isGroup ? `G:${targetId}` : `P:${targetId}`;
    this.ensureConv(convKey, isGroup ? 'GROUP' : 'PRIVATE', targetId);

    const seqNo = Number(d.seqNo || 0);
    const now = Date.now();
    if (seqNo > 0) {
      let arr = this.rawArrivals.get(convKey);
      if (!arr) { arr = []; this.rawArrivals.set(convKey, arr); }
      arr.push({ seqNo, id: Number(d.id || 0), ts: now });
      if (!this.arrivalTs.has(`${convKey}:${seqNo}`)) {
        this.arrivalTs.set(`${convKey}:${seqNo}`, now);
      }
    }
    this.coord.enqueueMessage(convKey, d, { source }).then(() => {
      const bsz = this.coord.getBufferSize(convKey);
      if (bsz > this.maxBufferLen) this.maxBufferLen = bsz;
      this.bufferLenSamples.push(bsz);
    });
  }

  close() {
    this.closed = true;
    if (this.hbTimer) clearInterval(this.hbTimer);
    this.coord.clearAll();
    if (this.ws) { try { this.ws.close(); } catch {} }
  }
}

async function connectBatch(uids, coordOpts = {}, batchSize = 100) {
  const clients = [];
  for (let i = 0; i < uids.length; i += batchSize) {
    const slice = uids.slice(i, i + batchSize);
    const connected = await Promise.all(
      slice.map((uid, idx) => new RealOrderClient(uid, WS_URLS[(i + idx) % WS_URLS.length], coordOpts).connect())
    );
    clients.push(...connected);
  }
  return clients;
}

function measureInversions(seqList) {
  let outOfOrderCount = 0;
  let maxSeen = 0;
  let adjacentInversions = 0;
  for (let i = 0; i < seqList.length; i++) {
    const s = seqList[i];
    if (s < maxSeen) outOfOrderCount++;
    else maxSeen = s;
    if (i > 0 && s < seqList[i - 1]) adjacentInversions++;
  }
  return {
    total: seqList.length,
    outOfOrderCount,
    adjacentInversions,
    outOfOrderRate: seqList.length > 0 ? +(outOfOrderCount / seqList.length).toFixed(6) : 0,
  };
}

function bucketTimestamps(tsList, originMs, stepMs) {
  const buckets = {};
  for (const ts of tsList) {
    const idx = Math.max(0, Math.floor((ts - originMs) / stepMs));
    buckets[idx] = (buckets[idx] || 0) + 1;
  }
  let peak = 0;
  for (const v of Object.values(buckets)) if (v > peak) peak = v;
  return { peak, bucketCount: Object.keys(buckets).length, buckets };
}

async function waitUntil(fn, timeoutMs = 20000, stepMs = 100) {
  const end = Date.now() + timeoutMs;
  while (Date.now() < end) {
    if (fn()) return true;
    await sleep(stepMs);
  }
  return fn();
}

// ===================== SCENARIO 1: Multi-Instance Concurrent Out-of-Order =====================
async function runS1(args) {
  const gid = Number(args.gid || 101);
  const senders = Number(args.senders || 50);
  const count = Number(args.count || 2000);
  const delayMax = Number(args['delay-max'] || 200);
  const delayRatio = Number(args['delay-ratio'] || 0.3);
  const observerLimit = Number(args.observers || 0); // 0 = all group members
  const g = loadGroup(gid);
  const members = observerLimit > 0 ? g.members.slice(0, observerLimit) : g.members;
  const convKey = `G:${gid}`;

  await faultPost('/reset', {});
  await faultPost('/config', { sendDelayRatio: delayRatio, sendDelayMaxMs: delayMax });

  // Get baseline max seqNo
  const baseTail = await api('POST', '/message/sync/tail', members[0], { friendIds: [], groupIds: [gid] });
  const baseSeq = Number(baseTail.json?.data?.groupMaxSeqNos?.[String(gid)] || 0);

  const clients = await connectBatch(members, { minGapWaitMs: 300, maxGapWaitMs: 800 });
  for (const c of clients) c.ensureConv(convKey, 'GROUP', gid, baseSeq);

  const sentSeqs = [];
  const sendLatencies = [];
  let sendFail = 0;
  let nextIdx = 0;
  const senderUids = g.members.slice(0, Math.min(senders, g.members.length));
  const tStart = performance.now();

  await Promise.all(
    senderUids.map(async (uid) => {
      while (true) {
        const my = nextIdx++;
        if (my >= count) break;
        const r = await api('POST', '/message/group/send', uid, {
          groupId: gid,
          type: 0,
          content: `t:${Date.now()}|s1-${my}`,
          localId: `s1-${my}-${(++reqSeq).toString(36)}`.slice(0, 30),
        });
        sendLatencies.push(r.ms);
        if (r.json?.code === 200 && r.json.data) {
          sentSeqs.push(Number(r.json.data.seqNo));
          // Mark sender's own message into sender client's coordinator so sender continuousSeqNo advances too
          const senderClient = clients.find((c) => c.uid === uid);
          if (senderClient) {
            senderClient.coord.enqueueMessage(convKey, r.json.data, { source: 'local_send', alreadyApplied: true });
          }
        } else {
          sendFail++;
        }
      }
    })
  );

  const sendMs = performance.now() - tStart;
  const targetMaxSeq = baseSeq + sentSeqs.length;

  // Wait for all connected clients to commit continuously to targetMaxSeq
  await waitUntil(
    () => clients.every((c) => (c.convs.get(convKey)?.continuousSeqNo || 0) >= targetMaxSeq),
    45000,
    200
  );

  await faultPost('/reset', {});

  // Aggregate arrival & commit metrics across all non-sender (and all) clients
  let totalRaw = 0, totalRawOOO = 0;
  let totalCommitted = 0, totalCommitOOO = 0;
  let fullyRecoveredClients = 0;
  const allReorderWaits = [];
  const allBufSamples = [];
  let maxBufGlobal = 0;
  let totalSyncCalls = 0;

  for (const c of clients) {
    const rawSeqs = (c.rawArrivals.get(convKey) || []).map((x) => x.seqNo);
    const invRaw = measureInversions(rawSeqs);
    totalRaw += invRaw.total;
    totalRawOOO += invRaw.outOfOrderCount;

    const comSeqs = (c.committed.get(convKey) || []).map((x) => x.seqNo);
    const invCom = measureInversions(comSeqs);
    totalCommitted += invCom.total;
    totalCommitOOO += invCom.outOfOrderCount;

    if ((c.convs.get(convKey)?.continuousSeqNo || 0) >= targetMaxSeq) {
      fullyRecoveredClients++;
    }
    for (const w of c.reorderWaitMs) allReorderWaits.push(w);
    for (const b of c.bufferLenSamples) allBufSamples.push(b);
    if (c.maxBufferLen > maxBufGlobal) maxBufGlobal = c.maxBufferLen;
    totalSyncCalls += c.syncCalls;
  }

  const avgBuf = allBufSamples.length > 0
    ? +(allBufSamples.reduce((a, b) => a + b, 0) / allBufSamples.length).toFixed(3)
    : 0;

  for (const c of clients) c.close();

  return {
    scenario: 'S1_multi_instance_ooo',
    params: { gid, groupSize: g.members.length, connectedClients: clients.length, senders, count, delayMax, delayRatio },
    baseSeq,
    targetMaxSeq,
    sentOK: sentSeqs.length,
    sendFail,
    sendQps: +(sentSeqs.length / (sendMs / 1000)).toFixed(2),
    httpLatency: stats(sendLatencies),
    rawArrivalTotal: totalRaw,
    rawArrivalOutOfOrder: totalRawOOO,
    rawArrivalOutOfOrderRate: totalRaw > 0 ? +(totalRawOOO / totalRaw).toFixed(6) : 0,
    finalCommitTotal: totalCommitted,
    finalCommitOutOfOrder: totalCommitOOO,
    finalCommitOutOfOrderRate: totalCommitted > 0 ? +(totalCommitOOO / totalCommitted).toFixed(6) : 0,
    fullyRecoveredClients,
    recoverySuccessRate: +(fullyRecoveredClients / clients.length).toFixed(6),
    reorderWaitLatency: stats(allReorderWaits),
    avgBufferLen: avgBuf,
    maxBufferLen: maxBufGlobal,
    totalSyncCalls,
    validOutOfOrderProduced: totalRawOOO > 0,
  };
}

// ===================== SCENARIO 2: Duplicate Messages & Idempotency =====================
async function runS2(args) {
  const count = Number(args.count || 2500); // per ratio or total across 4 ratios -> 10,000 total!
  const ratios = [0.01, 0.05, 0.10, 0.30];
  const senderUid = 1;
  const recvUid = 2;
  const convKey = `P:${senderUid}`;

  await faultPost('/reset', {});
  const results = [];

  for (const ratio of ratios) {
    const tailR = await api('POST', '/message/sync/tail', recvUid, { friendIds: [senderUid], groupIds: [] });
    const baseSeq = Number(tailR.json?.data?.privateMaxSeqNos?.[String(senderUid)] || 0);

    const recvClient = await new RealOrderClient(recvUid, WS_URLS[0], { minGapWaitMs: 200, maxGapWaitMs: 300 }).connect();
    recvClient.ensureConv(convKey, 'PRIVATE', senderUid, baseSeq);
    const senderClient = await new RealOrderClient(senderUid, WS_URLS[1], { minGapWaitMs: 200, maxGapWaitMs: 300 }).connect();
    senderClient.ensureConv(`P:${recvUid}`, 'PRIVATE', recvUid, baseSeq);

    let injectedDups = 0;
    const sentMsgs = [];
    let echoRaceTests = 0;

    // Intercept WS on recvClient to duplicate messages at `ratio` (2..5 copies)
    recvClient.onWsMessageHook = (frame, client) => {
      if (frame.cmd === 3 && Number(frame.data?.recvId) === recvUid) {
        client.handleIncomingFrame(frame, 'realtime');
        if (Math.random() < ratio) {
          const copies = 1 + Math.floor(Math.random() * 4); // total 2..5 arrivals
          for (let k = 0; k < copies; k++) {
            injectedDups++;
            // Re-inject immediately and with tiny delay (simulating Kafka redelivery + WS dup)
            if (k === 0) client.handleIncomingFrame(frame, 'realtime');
            else setTimeout(() => client.handleIncomingFrame(frame, 'realtime'), k * 5);
          }
        }
        return false; // handled
      }
      return true;
    };

    // Send `count` private messages with concurrency 20
    let idx = 0;
    await Promise.all(
      Array.from({ length: 20 }, async () => {
        while (true) {
          const my = idx++;
          if (my >= count) break;
          const lid = `s2-${ratio}-${my}-${(++reqSeq).toString(36)}`.slice(0, 30);
          // Register localId on sender for HTTP/WS echo race verification
          senderClient.convs.get(`P:${recvUid}`).pendingLocal.add(lid);
          const r = await api('POST', '/message/private/send', senderUid, {
            recvId: recvUid, type: 0, content: `s2-${ratio}-${my}`, localId: lid,
          });
          if (r.json?.code === 200 && r.json.data) {
            sentMsgs.push(r.json.data);
            // Race: enqueue HTTP return + simulated WS echo with same localId
            echoRaceTests++;
            senderClient.coord.enqueueMessage(`P:${recvUid}`, r.json.data, { source: 'local_send', alreadyApplied: true });
            senderClient.coord.enqueueMessage(`P:${recvUid}`, r.json.data, { source: 'realtime' });
          }
        }
      })
    );

    const targetMax = baseSeq + sentMsgs.length;
    await waitUntil(() => (recvClient.convs.get(convKey)?.continuousSeqNo || 0) >= targetMax, 25000, 100);

    // Also inject overlapping offline batch & sync pull duplicates!
    const sampleBatch = sentMsgs.slice(0, Math.min(100, sentMsgs.length));
    injectedDups += sampleBatch.length;
    await recvClient.coord.mergeOfflineBatch(convKey, sampleBatch);

    const syncR = await api('POST', '/message/private/sync', recvUid, {
      friendId: senderUid, fromSeqNo: baseSeq + 1, toSeqNo: Math.min(targetMax, baseSeq + 100), limit: 100,
    });
    const syncMsgs = syncR.json?.data?.messages || [];
    for (const sm of syncMsgs) {
      injectedDups++;
      await recvClient.coord.enqueueMessage(convKey, sm, { source: 'sync' });
    }

    await sleep(300);
    const committedList = recvClient.committed.get(convKey) || [];
    const uniqueSeqs = new Set(committedList.map((x) => x.seqNo));
    const uniqueIds = new Set(committedList.map((x) => x.id));
    const dupDisplayCount = committedList.length - uniqueSeqs.size;
    const inv = measureInversions(committedList.map((x) => x.seqNo));

    results.push({
      ratio,
      sent: sentMsgs.length,
      injectedDups,
      committedTotal: committedList.length,
      uniqueSeqCount: uniqueSeqs.size,
      uniqueIdCount: uniqueIds.size,
      dupDisplayCount,
      dupDisplayRate: committedList.length > 0 ? +(dupDisplayCount / committedList.length).toFixed(6) : 0,
      duplicateCallbacksCaught: recvClient.duplicateCallbacks,
      senderEchoRaceTests: echoRaceTests,
      senderUniqueCommitted: new Set((senderClient.committed.get(`P:${recvUid}`) || []).map((x) => x.seqNo)).size,
      finalOutOfOrder: inv.outOfOrderCount,
    });

    recvClient.close();
    senderClient.close();
  }

  return { scenario: 'S2_duplicate_idempotency', runs: results };
}

// ===================== SCENARIO 3: Mid-Stream Message Drop Recovery =====================
async function runS3(args) {
  const gid = Number(args.gid || 101);
  const count = Number(args.count || 1000);
  const g = loadGroup(gid);
  const convKey = `G:${gid}`;

  await faultPost('/reset', {});
  const cases = [];

  // Part A: Random drop 1%, 5%, 10%
  for (const dropRatio of [0.01, 0.05, 0.10]) {
    const tailR = await api('POST', '/message/sync/tail', g.members[0], { friendIds: [], groupIds: [gid] });
    const baseSeq = Number(tailR.json?.data?.groupMaxSeqNos?.[String(gid)] || 0);
    const clients = await connectBatch(g.members, { minGapWaitMs: 300, maxGapWaitMs: 800 });
    for (const c of clients) c.ensureConv(convKey, 'GROUP', gid, baseSeq);

    let droppedCount = 0;
    const dropTsByClientSeq = new Map();
    for (const c of clients) {
      c.onWsMessageHook = (frame) => {
        if (frame.cmd === 4 && Number(frame.data?.groupId) === gid) {
          const sq = Number(frame.data.seqNo || 0);
          // Do not drop the very last message here (tail drop is S4)
          if (sq < baseSeq + count && Math.random() < dropRatio) {
            droppedCount++;
            dropTsByClientSeq.set(`${c.uid}:${sq}`, Date.now());
            return false;
          }
        }
        return true;
      };
    }

    const sent = [];
    for (let i = 0; i < count; i++) {
      const senderUid = g.members[i % 10];
      const r = await api('POST', '/message/group/send', senderUid, {
        groupId: gid, type: 0, content: `s3-rand-${dropRatio}-${i}`, localId: `s3r-${i}-${(++reqSeq).toString(36)}`.slice(0, 30),
      });
      if (r.json?.code === 200 && r.json.data) {
        sent.push(r.json.data);
        const sc = clients.find((x) => x.uid === senderUid);
        if (sc) sc.coord.enqueueMessage(convKey, r.json.data, { source: 'local_send', alreadyApplied: true });
      }
    }

    const targetMax = baseSeq + sent.length;
    await waitUntil(() => clients.every((c) => (c.convs.get(convKey)?.continuousSeqNo || 0) >= targetMax), 35000, 200);

    const recoveryLatencies = [];
    let recoveredDrops = 0;
    let totalSyncCalls = 0;
    let unrecoveredTotal = 0;
    for (const c of clients) {
      totalSyncCalls += c.syncCalls;
      const com = c.committed.get(convKey) || [];
      const comMap = new Map(com.map((x) => [x.seqNo, x]));
      for (let s = baseSeq + 1; s <= targetMax; s++) {
        const dropAt = dropTsByClientSeq.get(`${c.uid}:${s}`);
        if (dropAt != null) {
          const item = comMap.get(s);
          if (item) {
            recoveredDrops++;
            recoveryLatencies.push(Math.max(0, item.commitAt - dropAt));
          } else {
            unrecoveredTotal++;
          }
        }
      }
    }
    for (const c of clients) c.close();

    cases.push({
      type: 'random_drop',
      dropRatio,
      groupSize: g.members.length,
      sent: sent.length,
      droppedWsFrames: droppedCount,
      recoveredDrops,
      unrecoveredDrops: unrecoveredTotal,
      recoverySuccessRate: droppedCount > 0 ? +(recoveredDrops / droppedCount).toFixed(6) : 1,
      recoveryLatency: stats(recoveryLatencies),
      avgSyncCallsPerClient: +(totalSyncCalls / clients.length).toFixed(2),
      totalSyncCalls,
      recoveryMechanism: 'group_sync_pull',
    });
  }

  // Part B: Consecutive burst drops: 1, 5, 20, 100, 200
  for (const burst of [1, 5, 20, 100, 200]) {
    const msgTotal = burst + 40;
    const tailR = await api('POST', '/message/sync/tail', g.members[0], { friendIds: [], groupIds: [gid] });
    const baseSeq = Number(tailR.json?.data?.groupMaxSeqNos?.[String(gid)] || 0);
    const subset = g.members.slice(0, 20);
    const clients = await connectBatch(subset, { minGapWaitMs: 300, maxGapWaitMs: 500 });
    for (const c of clients) c.ensureConv(convKey, 'GROUP', gid, baseSeq);

    const dropStart = baseSeq + 10;
    const dropEnd = dropStart + burst - 1;
    let droppedCount = 0;
    const dropTsByClient = new Map();
    for (const c of clients) {
      c.onWsMessageHook = (frame) => {
        if (frame.cmd === 4 && Number(frame.data?.groupId) === gid) {
          const sq = Number(frame.data.seqNo || 0);
          if (sq >= dropStart && sq <= dropEnd) {
            droppedCount++;
            if (!dropTsByClient.has(c.uid)) dropTsByClient.set(c.uid, Date.now());
            return false;
          }
        }
        return true;
      };
    }

    const sent = [];
    for (let i = 0; i < msgTotal; i++) {
      const senderUid = subset[i % 5];
      const r = await api('POST', '/message/group/send', senderUid, {
        groupId: gid, type: 0, content: `s3-burst-${burst}-${i}`, localId: `s3b-${burst}-${i}-${(++reqSeq).toString(36)}`.slice(0, 30),
      });
      if (r.json?.code === 200 && r.json.data) {
        sent.push(r.json.data);
        const sc = clients.find((x) => x.uid === senderUid);
        if (sc) sc.coord.enqueueMessage(convKey, r.json.data, { source: 'local_send', alreadyApplied: true });
      }
    }

    const targetMax = baseSeq + sent.length;
    await waitUntil(() => clients.every((c) => (c.convs.get(convKey)?.continuousSeqNo || 0) >= targetMax), 30000, 100);

    const recLat = [];
    let recovered = 0, unrec = 0, syncTotal = 0;
    const droppedSet = new Set();
    for (const c of clients) {
      // Only non-senders receive WS frames (or record exact dropped seqs)
      syncTotal += c.syncCalls;
      const com = c.committed.get(convKey) || [];
      const comMap = new Map(com.map((x) => [x.seqNo, x]));
      const dAt = dropTsByClient.get(c.uid);
      if (dAt != null) {
        let maxCommit = 0;
        let allOk = true;
        for (let s = dropStart; s <= dropEnd; s++) {
          const msgIdx = s - baseSeq - 1;
          const senderUid = subset[msgIdx % 5];
          if (senderUid === c.uid) continue; // sender doesn't receive own WS frame
          droppedSet.add(`${c.uid}:${s}`);
          const it = comMap.get(s);
          if (it) { recovered++; if (it.commitAt > maxCommit) maxCommit = it.commitAt; }
          else { unrec++; allOk = false; }
        }
        if (allOk && maxCommit > 0) recLat.push(Math.max(0, maxCommit - dAt));
      }
    }
    for (const c of clients) c.close();
    cases.push({
      type: 'consecutive_drop',
      consecutiveDropSize: burst,
      clients: subset.length,
      droppedWsFrames: droppedSet.size || droppedCount,
      recoveredDrops: recovered,
      unrecoveredDrops: unrec,
      recoverySuccessRate: (droppedSet.size || droppedCount) > 0 ? +(recovered / (droppedSet.size || droppedCount)).toFixed(6) : 1,
      recoveryLatency: stats(recLat),
      avgSyncCallsPerClient: +(syncTotal / subset.length).toFixed(2),
      recoveryMechanism: 'group_sync_pull',
    });
  }

  // Part C: Private chat ACK resend recovery vs /sync pull distinction
  // Connect u3 & u4; drop WS frame for 1 private message without sending ACK and hold coordinator gap pull -> verify server delivery-ACK timeout (15s) resends it!
  const u3 = 3, u4 = 4;
  const pTail = await api('POST', '/message/sync/tail', u4, { friendIds: [u3], groupIds: [] });
  const pBase = Number(pTail.json?.data?.privateMaxSeqNos?.[String(u3)] || 0);
  const c4 = await new RealOrderClient(u4, WS_URLS[0], { minGapWaitMs: 60000, maxGapWaitMs: 60000 }).connect();
  c4.ensureConv(`P:${u3}`, 'PRIVATE', u3, pBase);
  let ackDropDone = false;
  let ackResendArrivedAt = 0;
  let ackDropAt = 0;
  c4.onWsMessageHook = (frame) => {
    if (frame.cmd === 3 && Number(frame.data?.sendId) === u3) {
      if (!ackDropDone) {
        ackDropDone = true;
        ackDropAt = Date.now();
        return false; // drop first delivery & do NOT send ACK
      }
      if (ackResendArrivedAt === 0) ackResendArrivedAt = Date.now();
    }
    return true;
  };
  const pr = await api('POST', '/message/private/send', u3, {
    recvId: u4, type: 0, content: 's3-ack-resend-test', localId: `s3ack-${(++reqSeq).toString(36)}`,
  });
  await waitUntil(() => ackResendArrivedAt > 0, 22000, 200);
  c4.close();

  cases.push({
    type: 'private_ack_resend',
    sentSeqNo: pr.json?.data?.seqNo,
    recoveredByAckResend: ackResendArrivedAt > 0,
    ackResendLatencyMs: ackResendArrivedAt > 0 ? ackResendArrivedAt - ackDropAt : -1,
    recoveryMechanism: 'delivery_ack_timeout_resend',
  });

  return { scenario: 'S3_mid_stream_drop_recovery', cases };
}

// ===================== SCENARIO 4: Tail Message Drop Recovery =====================
async function runS4() {
  const senderUid = 5, recvUid = 6;
  const convKey = `P:${senderUid}`;
  await faultPost('/reset', {});
  const cases = [];

  for (const dropTail of [1, 5, 10]) {
    for (const trigger of ['open_conversation', 'switch_conversation', 'reconnect', 'app_foreground']) {
      const tailR = await api('POST', '/message/sync/tail', recvUid, { friendIds: [senderUid], groupIds: [] });
      const baseSeq = Number(tailR.json?.data?.privateMaxSeqNos?.[String(senderUid)] || 0);
      const client = await new RealOrderClient(recvUid, WS_URLS[0], { minGapWaitMs: 100, maxGapWaitMs: 200 }).connect();
      client.ensureConv(convKey, 'PRIVATE', senderUid, baseSeq);

      const leadCount = 5;
      const totalSend = leadCount + dropTail;
      const dropFrom = baseSeq + leadCount + 1;
      let dropped = 0;

      client.onWsMessageHook = (frame) => {
        if (frame.cmd === 3 && Number(frame.data?.sendId) === senderUid) {
          if (Number(frame.data.seqNo) >= dropFrom) {
            dropped++;
            return false;
          }
        }
        return true;
      };

      for (let i = 0; i < totalSend; i++) {
        await api('POST', '/message/private/send', senderUid, {
          recvId: recvUid, type: 0, content: `s4-${dropTail}-${trigger}-${i}`, localId: `s4-${(++reqSeq).toString(36)}`,
        });
      }
      // Wait for leading messages to settle, stop sending completely
      await waitUntil(() => (client.convs.get(convKey)?.continuousSeqNo || 0) >= baseSeq + leadCount, 5000, 50);
      await sleep(300);

      const t0 = performance.now();
      if (trigger === 'reconnect') {
        await client.coord.recoverAfterReconnect([convKey]);
      } else {
        // open_conversation / switch_conversation / app_foreground all invoke verifyTails(..., { force: true })
        await client.coord.verifyTails([convKey], { force: true });
      }
      const targetMax = baseSeq + totalSend;
      const ok = await waitUntil(() => (client.convs.get(convKey)?.continuousSeqNo || 0) >= targetMax, 8000, 30);
      const recoverMs = +(performance.now() - t0).toFixed(2);
      const inv = measureInversions((client.committed.get(convKey) || []).map((x) => x.seqNo));
      client.close();

      cases.push({
        dropTail,
        trigger,
        dropped,
        recovered: ok,
        recoverMs,
        finalContinuousSeqNo: client.convs.get(convKey)?.continuousSeqNo,
        targetMax,
        outOfOrder: inv.outOfOrderCount,
      });
    }
  }
  return { scenario: 'S4_tail_message_drop', cases };
}

// ===================== SCENARIO 5: Valid Gap & Async Persistence Consistency =====================
async function runS5() {
  await faultPost('/reset', {});
  const results = {};

  // Subcase 1: Mid-join group (use group 102, user 20001 joins AFTER seqNo grows)
  // First ensure some messages exist in group 102
  const g102 = loadGroup(102);
  const t102 = await api('POST', '/message/sync/tail', g102.members[0], { friendIds: [], groupIds: [102] });
  const preSeq = Number(t102.json?.data?.groupMaxSeqNos?.['102'] || 0);
  for (let i = 0; i < 5; i++) {
    await api('POST', '/message/group/send', g102.members[0], {
      groupId: 102, type: 0, content: `s5-prejoin-${i}`, localId: `s5pj-${(++reqSeq).toString(36)}`,
    });
  }
  await faultPost('/flushNow', {});
  // Invite user 99 (guaranteed friend of group 102 owner u101, and NOT initially in group 102!) via API (/group/invite)
  const joinUid = 99;
  await sleep(1100); // ensure created_time > previous messages' send_time
  const invRes = await api('POST', '/group/invite', g102.members[0], { groupId: 102, friendIds: [joinUid] });
  await sleep(1100);
  const postSend = await api('POST', '/message/group/send', g102.members[0], {
    groupId: 102, type: 0, content: 's5-postjoin-msg', localId: `s5po-${(++reqSeq).toString(36)}`,
  });
  await faultPost('/flushNow', {});
  const postSeq = Number(postSend.json?.data?.seqNo || 0);
  const midJoinSync = await api('POST', '/message/group/sync', joinUid, {
    groupId: 102, fromSeqNo: 1, limit: 100, includeBaseline: true,
  });
  // Verify with real coordinator starting from 0
  const cMid = new RealOrderClient(joinUid, WS_URLS[0], { minGapWaitMs: 50, maxGapWaitMs: 100 });
  cMid.ensureConv('G:102', 'GROUP', 102, 0);
  await cMid.coord.enqueueMessage('G:102', postSend.json.data);
  const midOk = await waitUntil(() => (cMid.convs.get('G:102')?.continuousSeqNo || 0) >= postSeq, 5000, 50);
  results.sub1_mid_join = {
    inviteCode: invRes.json?.code,
    preSeq,
    postSeq,
    syncStartSeqNo: midJoinSync.json?.data?.syncStartSeqNo,
    confirmed: midJoinSync.json?.data?.confirmed,
    skipRanges: midJoinSync.json?.data?.skipRanges,
    returnedSeqs: (midJoinSync.json?.data?.messages || []).map((m) => m.seqNo),
    coordContinuousSeqNo: cMid.convs.get('G:102')?.continuousSeqNo,
    noPermanentBlock: midOk,
  };
  cMid.close();

  // Subcase 2: Quit group & rejoin (user 99 quits group 102 -> messages sent -> rejoins)
  const quitRes = await api('DELETE', '/group/quit/102', joinUid);
  await sleep(1100);
  const duringQuit = [];
  for (let i = 0; i < 3; i++) {
    const r = await api('POST', '/message/group/send', g102.members[0], {
      groupId: 102, type: 0, content: `s5-during-quit-${i}`, localId: `s5dq-${(++reqSeq).toString(36)}`,
    });
    if (r.json?.data) duringQuit.push(Number(r.json.data.seqNo));
  }
  await sleep(1100);
  const rejoinRes = await api('POST', '/group/invite', g102.members[0], { groupId: 102, friendIds: [joinUid] });
  await sleep(1100);
  const afterRejoin = await api('POST', '/message/group/send', g102.members[0], {
    groupId: 102, type: 0, content: 's5-after-rejoin', localId: `s5ar-${(++reqSeq).toString(36)}`,
  });
  await faultPost('/flushNow', {});
  const rejoinSync = await api('POST', '/message/group/sync', joinUid, {
    groupId: 102, fromSeqNo: postSeq + 1, limit: 100, includeBaseline: true,
  });
  results.sub2_quit_rejoin = {
    quitCode: quitRes.json?.code,
    rejoinCode: rejoinRes.json?.code,
    duringQuitSeqs: duringQuit,
    afterRejoinSeq: afterRejoin.json?.data?.seqNo,
    syncStartSeqNo: rejoinSync.json?.data?.syncStartSeqNo,
    confirmed: rejoinSync.json?.data?.confirmed,
    skipRanges: rejoinSync.json?.data?.skipRanges,
    returnedSeqs: (rejoinSync.json?.data?.messages || []).map((m) => m.seqNo),
  };

  // Subcase 4: Recall instruction arrives BEFORE original message
  const u7 = 7, u8 = 8;
  const t78 = await api('POST', '/message/sync/tail', u8, { friendIds: [u7], groupIds: [] });
  const b78 = Number(t78.json?.data?.privateMaxSeqNos?.[String(u7)] || 0);
  const sentForRecall = await api('POST', '/message/private/send', u7, {
    recvId: u8, type: 0, content: 's5-to-be-recalled', localId: `s5rc-${(++reqSeq).toString(36)}`,
  });
  await faultPost('/flushNow', {});
  const recallRes = await api('DELETE', `/message/private/recall/${sentForRecall.json.data.id}`, u7);
  const c8 = new RealOrderClient(u8, WS_URLS[0], { minGapWaitMs: 50, maxGapWaitMs: 100 });
  c8.ensureConv(`P:${u7}`, 'PRIVATE', u7, b78);
  // Deliver recall frame FIRST (type=10, no seqNo or recalled status), then original msg
  if (recallRes.json?.data) {
    await c8.coord.enqueueMessage(`P:${u7}`, { ...recallRes.json.data, type: 10, seqNo: 0 });
  }
  await c8.coord.enqueueMessage(`P:${u7}`, sentForRecall.json.data);
  const sub4Sync = await api('POST', '/message/private/sync', u8, {
    friendId: u7, fromSeqNo: sentForRecall.json.data.seqNo, toSeqNo: sentForRecall.json.data.seqNo, limit: 10,
  });
  results.sub4_recall_before_original = {
    origSeqNo: sentForRecall.json?.data?.seqNo,
    recallCode: recallRes.json?.code,
    coordContinuousSeqNo: c8.convs.get(`P:${u7}`)?.continuousSeqNo,
    syncReturnedStatus: sub4Sync.json?.data?.messages?.[0]?.status,
    syncSkipRanges: sub4Sync.json?.data?.skipRanges,
    ok: (c8.convs.get(`P:${u7}`)?.continuousSeqNo || 0) >= Number(sentForRecall.json.data.seqNo),
  };
  c8.close();

  // Subcase 5: Delete chat then receive new messages
  const u9 = 9, u10 = 10;
  for (let i = 0; i < 3; i++) {
    await api('POST', '/message/private/send', u9, {
      recvId: u10, type: 0, content: `s5-pre-del-${i}`, localId: `s5pd-${(++reqSeq).toString(36)}`,
    });
  }
  await faultPost('/flushNow', {});
  await sleep(1100);
  const delRes = await api('DELETE', '/message/private/deleteChat', u10, { chatId: u9 });
  await sleep(1100);
  const afterDel = await api('POST', '/message/private/send', u9, {
    recvId: u10, type: 0, content: 's5-after-del', localId: `s5ad-${(++reqSeq).toString(36)}`,
  });
  await faultPost('/flushNow', {});
  const delSync = await api('POST', '/message/private/sync', u10, {
    friendId: u9, fromSeqNo: 1, limit: 100, includeBaseline: true,
  });
  results.sub5_delete_chat = {
    deleteCode: delRes.json?.code,
    afterDelSeqNo: afterDel.json?.data?.seqNo,
    syncStartSeqNo: delSync.json?.data?.syncStartSeqNo,
    confirmed: delSync.json?.data?.confirmed,
    skipRanges: delSync.json?.data?.skipRanges,
    returnedSeqs: (delSync.json?.data?.messages || []).map((m) => m.seqNo),
  };

  // Subcase 6: Redis seqNo allocated, MySQL NOT yet persisted (holdBatchFlush=true)
  await faultPost('/reset', {});
  await faultPost('/config', { holdBatchFlush: true });
  const s6m1 = await api('POST', '/message/group/send', g102.members[0], {
    groupId: 102, type: 0, content: 's5-staged-not-flushed-1', localId: `s5st1-${(++reqSeq).toString(36)}`,
  });
  const s6m2 = await api('POST', '/message/group/send', g102.members[0], {
    groupId: 102, type: 0, content: 's5-staged-not-flushed-2', localId: `s5st2-${(++reqSeq).toString(36)}`,
  });
  const stagedSeq1 = Number(s6m1.json?.data?.seqNo || 0);
  const stagedSeq2 = Number(s6m2.json?.data?.seqNo || 0);
  // Call sync while holdBatchFlush=true (flushPending returns early without flushing!)
  const s6SyncHeld = await api('POST', '/message/group/sync', g102.members[1], {
    groupId: 102, fromSeqNo: stagedSeq1, toSeqNo: stagedSeq2, limit: 20,
  });
  await faultPost('/config', { holdBatchFlush: false });
  await faultPost('/flushNow', {});
  const s6SyncAfter = await api('POST', '/message/group/sync', g102.members[1], {
    groupId: 102, fromSeqNo: stagedSeq1, toSeqNo: stagedSeq2, limit: 20,
  });
  const s6IllegalSkip = (s6SyncHeld.json?.data?.skipRanges || []).some(
    (r) => stagedSeq1 >= r.start && stagedSeq1 <= r.end
  );
  results.sub6_redis_staged_unpersisted = {
    stagedSeqs: [stagedSeq1, stagedSeq2],
    duringHold: {
      confirmed: s6SyncHeld.json?.data?.confirmed,
      skipRanges: s6SyncHeld.json?.data?.skipRanges,
      returnedCount: (s6SyncHeld.json?.data?.messages || []).length,
      illegalSkip: s6IllegalSkip,
    },
    afterRelease: {
      confirmed: s6SyncAfter.json?.data?.confirmed,
      returnedSeqs: (s6SyncAfter.json?.data?.messages || []).map((m) => m.seqNo),
    },
  };

  // Subcase 7: In-flight flush window (records popped from Redis pending, MySQL tx NOT committed yet!)
  await faultPost('/reset', {});
  await faultPost('/config', { holdFlushBeforeInsertMs: 1500 });
  const s7m = await api('POST', '/message/group/send', g102.members[0], {
    groupId: 102, type: 0, content: 's5-inflight-window', localId: `s5if-${(++reqSeq).toString(36)}`,
  });
  const inflightSeq = Number(s7m.json?.data?.seqNo || 0);
  // Trigger background flushNow (which pops pending then sleeps 1500ms before DB insert), and query /sync concurrently mid-window!
  const flushProm = faultPost('/flushNow', {});
  await sleep(300); // mid-window: popped from Redis, DB insert still sleeping!
  const s7SyncMid = await api('POST', '/message/group/sync', g102.members[1], {
    groupId: 102, fromSeqNo: inflightSeq, toSeqNo: inflightSeq, limit: 10,
  });
  await flushProm;
  await faultPost('/reset', {});
  const s7SyncPost = await api('POST', '/message/group/sync', g102.members[1], {
    groupId: 102, fromSeqNo: inflightSeq, toSeqNo: inflightSeq, limit: 10,
  });
  const s7IllegalSkip = (s7SyncMid.json?.data?.skipRanges || []).some(
    (r) => inflightSeq >= r.start && inflightSeq <= r.end
  );
  results.sub7_inflight_flush_window = {
    inflightSeq,
    midWindow: {
      confirmed: s7SyncMid.json?.data?.confirmed,
      skipRanges: s7SyncMid.json?.data?.skipRanges,
      returnedSeqs: (s7SyncMid.json?.data?.messages || []).map((m) => m.seqNo),
      illegalSkip: s7IllegalSkip,
    },
    postFlush: {
      confirmed: s7SyncPost.json?.data?.confirmed,
      returnedSeqs: (s7SyncPost.json?.data?.messages || []).map((m) => m.seqNo),
    },
  };

  // Subcase 8: flushPending() throws RuntimeException -> verify confirmed=false & no illegal skip
  await faultPost('/reset', {});
  await faultPost('/config', { holdBatchFlush: true, failSyncFlush: true });
  const s8m = await api('POST', '/message/group/send', g102.members[0], {
    groupId: 102, type: 0, content: 's5-flush-fail', localId: `s5ff-${(++reqSeq).toString(36)}`,
  });
  const s8Seq = Number(s8m.json?.data?.seqNo || 0);
  const s8SyncFail = await api('POST', '/message/group/sync', g102.members[1], {
    groupId: 102, fromSeqNo: s8Seq, toSeqNo: s8Seq, limit: 10,
  });
  await faultPost('/reset', {});
  await faultPost('/flushNow', {});
  const s8SyncRec = await api('POST', '/message/group/sync', g102.members[1], {
    groupId: 102, fromSeqNo: s8Seq, toSeqNo: s8Seq, limit: 10,
  });
  results.sub8_flush_pending_failure = {
    seqNo: s8Seq,
    duringFault: {
      status: s8SyncFail.status,
      confirmed: s8SyncFail.json?.data?.confirmed,
      skipRanges: s8SyncFail.json?.data?.skipRanges,
      illegalSkip: (s8SyncFail.json?.data?.skipRanges || []).some((r) => s8Seq >= r.start && s8Seq <= r.end),
    },
    afterRecovery: {
      confirmed: s8SyncRec.json?.data?.confirmed,
      returnedSeqs: (s8SyncRec.json?.data?.messages || []).map((m) => m.seqNo),
    },
  };

  // Subcase 9: Redis query failure during sync
  await faultPost('/reset', {});
  await faultPost('/config', { failSyncRedis: true });
  const s9SyncFail = await api('POST', '/message/group/sync', g102.members[1], {
    groupId: 102, fromSeqNo: s8Seq, toSeqNo: s8Seq, limit: 10,
  });
  await faultPost('/reset', {});
  const s9SyncRec = await api('POST', '/message/group/sync', g102.members[1], {
    groupId: 102, fromSeqNo: s8Seq, toSeqNo: s8Seq, limit: 10,
  });
  results.sub9_redis_failure = {
    duringFault: {
      status: s9SyncFail.status,
      code: s9SyncFail.json?.code,
      confirmed: s9SyncFail.json?.data?.confirmed,
      skipRanges: s9SyncFail.json?.data?.skipRanges,
      illegalSkip: (s9SyncFail.json?.data?.skipRanges || []).some((r) => s8Seq >= r.start && s8Seq <= r.end),
    },
    afterRecovery: {
      confirmed: s9SyncRec.json?.data?.confirmed,
      returnedSeqs: (s9SyncRec.json?.data?.messages || []).map((m) => m.seqNo),
    },
  };

  // Subcase 10: MySQL rollback / transient DB fault simulated via syncInjectErrorCode=500 -> coordinator retries & recovers
  await faultPost('/reset', {});
  await faultPost('/config', { syncInjectErrorCode: 500, syncInjectRemaining: 2 });
  const c10 = new RealOrderClient(g102.members[2], WS_URLS[0], { minGapWaitMs: 50, maxGapWaitMs: 100, baseBackoffMs: 200, backoffJitterMs: 50 });
  c10.ensureConv('G:102', 'GROUP', 102, s8Seq - 2);
  await c10.coord.syncConversationGap('G:102', { targetSeqNo: s8Seq, expedite: true });
  const s10Ok = await waitUntil(() => (c10.convs.get('G:102')?.continuousSeqNo || 0) >= s8Seq, 8000, 100);
  await faultPost('/reset', {});
  results.sub10_transient_db_error_recovery = {
    targetSeqNo: s8Seq,
    syncCalls: c10.syncCalls,
    syncErrorsBeforeRecovery: c10.syncErrors,
    recovered: s10Ok,
    finalContinuousSeqNo: c10.convs.get('G:102')?.continuousSeqNo,
  };
  c10.close();

  const illegalSkips = [
    results.sub6_redis_staged_unpersisted.duringHold.illegalSkip,
    results.sub7_inflight_flush_window.midWindow.illegalSkip,
    results.sub8_flush_pending_failure.duringFault.illegalSkip,
    results.sub9_redis_failure.duringFault.illegalSkip,
  ].filter(Boolean).length;

  return { scenario: 'S5_valid_gap_and_async_consistency', illegalSkipCount: illegalSkips, details: results };
}

// ===================== SCENARIO 6: 1000-Member Group Gap-Pull Storm Ablation (A/B/C/D) =====================
async function runS6(args) {
  const gid = Number(args.gid || 301);
  const groupTag = String(args.group || 'A').toUpperCase(); // A, B, C, D
  const delays = (args.delays || '200,400,500,700,1000,-1').split(',').map(Number); // -1 = total WS drop
  const g = loadGroup(gid);
  const convKey = `G:${gid}`;

  const groupConfigs = {
    A: { name: 'Fixed 300ms pull', minGapWaitMs: 300, maxGapWaitMs: 300, maxGlobalConcurrentPulls: 1000, minPullIntervalMs: 0, baseBackoffMs: 300, backoffJitterMs: 0 },
    B: { name: '300-800ms jitter', minGapWaitMs: 300, maxGapWaitMs: 800, maxGlobalConcurrentPulls: 1000, minPullIntervalMs: 0, baseBackoffMs: 500, backoffJitterMs: 500 },
    C: { name: 'B + single-flight/cooldown/global-3', minGapWaitMs: 300, maxGapWaitMs: 800, maxGlobalConcurrentPulls: 3, minPullIntervalMs: 300, baseBackoffMs: 500, backoffJitterMs: 500 },
    D: { name: 'C + server rate-limit & backoff', minGapWaitMs: 300, maxGapWaitMs: 800, maxGlobalConcurrentPulls: 3, minPullIntervalMs: 300, baseBackoffMs: 500, backoffJitterMs: 500 },
  };
  const cfg = groupConfigs[groupTag];
  if (!cfg) throw new Error(`Unknown S6 group ${groupTag}`);

  const runs = [];
  for (const delayMs of delays) {
    await faultPost('/reset', {});
    const tailR = await api('POST', '/message/sync/tail', g.members[0], { friendIds: [], groupIds: [gid] });
    const baseSeq = Number(tailR.json?.data?.groupMaxSeqNos?.[String(gid)] || 0);

    // Connect all 1000 members with real MessageReorderCoordinator
    const clients = await connectBatch(g.members, cfg, 100);
    for (const c of clients) c.ensureConv(convKey, 'GROUP', gid, baseSeq);

    // Send 2 messages: M1 (seq = baseSeq + 1, delayed or dropped) and M2 (seq = baseSeq + 2, delivered immediately!)
    // Use a client-side gate on WS frames so ALL 1000 clients simultaneously observe M2 while M1 is missing/delayed!
    const targetM1 = baseSeq + 1;
    const targetM2 = baseSeq + 2;
    let stormStartMs = 0;
    const heldM1 = [];

    for (const c of clients) {
      c.onWsMessageHook = (frame, client) => {
        if (frame.cmd === 4 && Number(frame.data?.groupId) === gid) {
          const sq = Number(frame.data.seqNo || 0);
          if (sq === targetM1) {
            heldM1.push({ frame, client });
            return false; // hold M1
          }
          if (sq === targetM2 && stormStartMs === 0) {
            stormStartMs = Date.now();
          }
        }
        return true;
      };
    }

    const r1 = await api('POST', '/message/group/send', g.members[0], {
      groupId: gid, type: 0, content: `s6-${groupTag}-${delayMs}-m1`, localId: `s6m1-${(++reqSeq).toString(36)}`,
    });
    const r2 = await api('POST', '/message/group/send', g.members[0], {
      groupId: gid, type: 0, content: `s6-${groupTag}-${delayMs}-m2`, localId: `s6m2-${(++reqSeq).toString(36)}`,
    });
    // Sender itself already knows M1 & M2
    clients[0].coord.enqueueMessage(convKey, r1.json.data, { source: 'local_send', alreadyApplied: true });
    clients[0].coord.enqueueMessage(convKey, r2.json.data, { source: 'local_send', alreadyApplied: true });

    // Wait until M2 arrives at clients (storm trigger!)
    await waitUntil(() => stormStartMs > 0, 5000, 10);
    const originMs = stormStartMs || Date.now();

    // If delayMs >= 0, release M1 to all clients after `delayMs` from M2 trigger
    if (delayMs >= 0) {
      setTimeout(() => {
        for (const h of heldM1) {
          h.client.handleIncomingFrame(h.frame, 'realtime');
        }
      }, delayMs);
    }

    // Wait until ALL 1000 clients recover continuously to targetM2 (up to 35s for D with backoff)
    const allRecovered = await waitUntil(
      () => clients.every((c) => (c.convs.get(convKey)?.continuousSeqNo || 0) >= targetM2),
      35000,
      50
    );
    const allRecoveredMs = Date.now() - originMs;

    // Collect client-side & server-side metrics
    const allSyncTs = [];
    const allSyncLat = [];
    let clientInitiated = 0, clientRateLimited = 0, clientErrors = 0, recoveredCount = 0;
    for (const c of clients) {
      clientInitiated += c.syncCalls;
      clientRateLimited += c.syncRateLimited;
      clientErrors += c.syncErrors;
      for (const ts of c.syncCallTimestamps) allSyncTs.push(ts);
      for (const l of c.syncLatencies) allSyncLat.push(l);
      if ((c.convs.get(convKey)?.continuousSeqNo || 0) >= targetM2) recoveredCount++;
    }
    const autoCancelledCount = Math.max(0, (clients.length - 1) - clients.filter((c, i) => i > 0 && c.syncCalls > 0).length);

    const serverMetrics = await faultMetrics(true);
    const b10 = bucketTimestamps(allSyncTs, originMs, 10);
    const b100 = bucketTimestamps(allSyncTs, originMs, 100);
    const b1000 = bucketTimestamps(allSyncTs, originMs, 1000);

    for (const c of clients) c.close();
    await sleep(300);

    runs.push({
      group: groupTag,
      configName: cfg.name,
      delayMs,
      clients: clients.length,
      allRecovered,
      recoveredCount,
      allRecoveredMs,
      clientInitiatedSyncReqs: clientInitiated,
      autoCancelledPulls: autoCancelledCount,
      clientRateLimited,
      clientErrors,
      serverSyncTotal: serverMetrics.agg.syncRequestsTotal,
      serverSyncAccepted: serverMetrics.agg.syncRequestsAccepted,
      serverSyncRateLimited: serverMetrics.agg.syncRequestsRateLimited,
      serverFlushPendingCalls: serverMetrics.agg.syncFlushPendingCalls,
      serverDbQueries: serverMetrics.agg.syncDbQueries,
      peakPer10ms: b10.peak,
      peakPer100ms: b100.peak,
      peakPer1s: b1000.peak,
      peakQpsFrom10ms: b10.peak * 100,
      peakQpsFrom100ms: b100.peak * 10,
      syncApiLatency: stats(allSyncLat),
      client10msBuckets: b10.buckets,
      client100msBuckets: b100.buckets,
      server10msBuckets: serverMetrics.agg.syncRequest10msBuckets,
    });
  }

  return { scenario: `S6_gap_pull_storm_${groupTag}`, group: groupTag, config: cfg, runs };
}

// ===================== SCENARIO 7: Continuous Sync Failures & Backoff =====================
async function runS7() {
  const gid = 103;
  const g = loadGroup(gid);
  const convKey = `G:${gid}`;
  await faultPost('/reset', {});

  // Seed 2 messages so seqNo exists
  const t0 = await api('POST', '/message/sync/tail', g.members[0], { friendIds: [], groupIds: [gid] });
  const baseSeq = Number(t0.json?.data?.groupMaxSeqNos?.[String(gid)] || 0);
  const m1 = await api('POST', '/message/group/send', g.members[0], {
    groupId: gid, type: 0, content: 's7-m1', localId: `s7m1-${(++reqSeq).toString(36)}`,
  });
  const m2 = await api('POST', '/message/group/send', g.members[0], {
    groupId: gid, type: 0, content: 's7-m2', localId: `s7m2-${(++reqSeq).toString(36)}`,
  });
  await faultPost('/flushNow', {});
  const seq1 = Number(m1.json.data.seqNo);
  const seq2 = Number(m2.json.data.seqNo);

  const subResults = {};

  // Test 7A: Exhaust 6 retries under HTTP 500 using virtual deterministic clock to verify EXACT backoff bounds + 15s cap + max 6 retries + post-exhaustion recovery!
  {
    let fakeNow = 1000;
    const scheduledDelays = [];
    let timers = [];
    let nextTid = 1;
    const c = new RealOrderClient(g.members[1], WS_URLS[0], {
      minGapWaitMs: 300,
      maxGapWaitMs: 800,
      baseBackoffMs: 500,
      maxBackoffMs: 15000,
      backoffJitterMs: 500,
      maxRetryCount: 6,
      minPullIntervalMs: 300,
      now: () => fakeNow,
      random: () => 0.5, // deterministic midpoint -> initial 550ms, jitter 250ms
      scheduleTimer: (fn, delay) => {
        const id = nextTid++;
        scheduledDelays.push(delay);
        timers.push({ id, at: fakeNow + delay, fn });
        return id;
      },
      cancelTimer: (id) => { timers = timers.filter((t) => t.id !== id); },
    });
    c.ensureConv(convKey, 'GROUP', gid, baseSeq);
    await faultPost('/config', { syncInjectErrorCode: 500, syncInjectRemaining: 100 });
    await c.coord.enqueueMessage(convKey, m2.json.data); // triggers gap for seq1

    for (let step = 0; step < 20 && timers.length > 0; step++) {
      timers.sort((a, b) => a.at - b.at);
      const next = timers.shift();
      fakeNow = next.at;
      await next.fn();
      await sleep(20);
    }
    const retriesAfterExhaust = c.coord.getStateSnapshot(convKey).retryCount;
    const callsDuring500 = c.syncCalls;

    // Now clear fault and trigger recoverAfterReconnect -> MUST recover after exhaustion!
    await faultPost('/reset', {});
    await c.coord.recoverAfterReconnect([convKey]);
    while (timers.length > 0) {
      timers.sort((a, b) => a.at - b.at);
      const next = timers.shift();
      fakeNow = next.at;
      await next.fn();
      await sleep(30);
    }
    subResults.http500_backoff_and_exhaustion = {
      scheduledDelaysMs: scheduledDelays,
      initialWaitInRange300_800: scheduledDelays[0] >= 300 && scheduledDelays[0] <= 800,
      callsBeforeExhaust: callsDuring500,
      retryCountAfterExhaust: retriesAfterExhaust,
      cappedAtMaxRetry6: retriesAfterExhaust === 7 && callsDuring500 === 7, // 1 initial + 6 retries
      recoveredAfterReconnect: (c.convs.get(convKey)?.continuousSeqNo || 0) >= seq2,
    };
    c.close();
  }

  // Test 7B: HTTP 429, Timeout, confirmed=false, Redis error, MySQL error real endpoint checks
  for (const [name, faultCfg] of [
    ['http429', { syncInjectErrorCode: 429, syncInjectRemaining: 2 }],
    ['timeout_delay', { syncInjectDelayMs: 600, syncInjectRemaining: 2 }],
    ['confirmed_false', { holdBatchFlush: true, failSyncFlush: true }],
    ['redis_error', { failSyncRedis: true }],
  ]) {
    await faultPost('/reset', {});
    await faultPost('/config', faultCfg);
    const c = new RealOrderClient(g.members[2], WS_URLS[0], { minGapWaitMs: 50, maxGapWaitMs: 100, baseBackoffMs: 200, backoffJitterMs: 50 });
    c.ensureConv(convKey, 'GROUP', gid, baseSeq);
    await c.coord.enqueueMessage(convKey, m2.json.data);
    await sleep(600);
    const errsDuringFault = c.syncErrors;
    await faultPost('/reset', {});
    await faultPost('/flushNow', {});
    const ok = await waitUntil(() => (c.convs.get(convKey)?.continuousSeqNo || 0) >= seq2, 6000, 100);
    subResults[name] = { syncCalls: c.syncCalls, errsDuringFault, recoveredAfterClear: ok };
    c.close();
  }

  // Test 7C: Single-flight, global concurrent pulls <= 3 across 10 conversations, 300ms cooldown
  {
    let activeNow = 0, peakActive = 0;
    const perConvConcurrent = new Map();
    let singleFlightViolations = 0;
    const c = new RealOrderClient(g.members[3], WS_URLS[0], {
      minGapWaitMs: 10, maxGapWaitMs: 20, maxGlobalConcurrentPulls: 3, minPullIntervalMs: 300,
    });
    c.fetchSyncOverride = async (conv, req) => {
      activeNow++;
      if (activeNow > peakActive) peakActive = activeNow;
      const k = conv.targetId;
      if ((perConvConcurrent.get(k) || 0) > 0) singleFlightViolations++;
      perConvConcurrent.set(k, (perConvConcurrent.get(k) || 0) + 1);
      await sleep(120);
      perConvConcurrent.set(k, perConvConcurrent.get(k) - 1);
      activeNow--;
      return { messages: [{ id: req.fromSeqNo, seqNo: req.fromSeqNo, content: 'ok' }], serverMaxSeqNo: req.fromSeqNo, confirmed: true, hasMore: false };
    };
    const proms = [];
    for (let i = 1; i <= 10; i++) {
      const ck = `G:${1000 + i}`;
      c.ensureConv(ck, 'GROUP', 1000 + i, 0);
      proms.push(c.coord.syncConversationGap(ck, { targetSeqNo: 1, expedite: true }));
      proms.push(c.coord.syncConversationGap(ck, { targetSeqNo: 2, expedite: true })); // duplicate trigger tests single-flight
    }
    await Promise.all(proms);
    await sleep(500);
    subResults.concurrency_and_single_flight = {
      peakGlobalConcurrentPulls: peakActive,
      globalLimitRespected: peakActive <= 3,
      singleFlightViolations,
    };
    c.close();
  }

  await faultPost('/reset', {});
  return { scenario: 'S7_continuous_sync_failures', results: subResults };
}

// ===================== SCENARIO 8: Buffer Capacity Overflow (50/100/200/500/1000) =====================
async function runS8() {
  const gid = 104;
  const g = loadGroup(gid);
  const convKey = `G:${gid}`;
  await faultPost('/reset', {});
  const cases = [];

  for (const aheadCount of [50, 100, 200, 500, 1000]) {
    const t0 = await api('POST', '/message/sync/tail', g.members[0], { friendIds: [], groupIds: [gid] });
    const baseSeq = Number(t0.json?.data?.groupMaxSeqNos?.[String(gid)] || 0);

    // Send 1 + aheadCount real messages to server first (persisted in MySQL)
    const sent = [];
    let nextI = 0;
    const total = aheadCount + 1;
    await Promise.all(
      Array.from({ length: 20 }, async () => {
        while (true) {
          const my = nextI++;
          if (my >= total) break;
          const r = await api('POST', '/message/group/send', g.members[my % 10], {
            groupId: gid, type: 0, content: `s8-${aheadCount}-${my}`, localId: `s8-${aheadCount}-${my}-${(++reqSeq).toString(36)}`.slice(0, 30),
          });
          if (r.json?.code === 200 && r.json.data) sent.push(r.json.data);
        }
      })
    );
    sent.sort((a, b) => Number(a.seqNo) - Number(b.seqNo));
    await faultPost('/flushNow', {});

    const heapBefore = process.memoryUsage().heapUsed;
    // Hold gap pull briefly while feeding aheadCount high-seqNo messages (skipping sent[0])
    const client = new RealOrderClient(g.members[1], WS_URLS[0], {
      minGapWaitMs: 5000, maxGapWaitMs: 5000, maxBufferSize: 100, maxPagesPerSync: 20, minPullIntervalMs: 50,
    });
    client.ensureConv(convKey, 'GROUP', gid, baseSeq);

    // Prevent auto-pull during feeding so we can inspect exact overflow buffer state!
    let blockPull = true;
    const origFetch = client.coord.adapters.fetchSync;
    client.coord.adapters.fetchSync = async (conv, req) => {
      if (blockPull) {
        return { messages: [], serverMaxSeqNo: baseSeq + total, confirmed: false, hasMore: false };
      }
      return origFetch(conv, req);
    };

    let peakBuf = 0;
    for (let i = 1; i < sent.length; i++) {
      await client.coord.enqueueMessage(convKey, sent[i]);
      const sz = client.coord.getBufferSize(convKey);
      if (sz > peakBuf) peakBuf = sz;
    }
    const snapBefore = client.coord.getStateSnapshot(convKey);
    const convBefore = client.convs.get(convKey);
    const heapPeak = process.memoryUsage().heapUsed;

    const lowestRetained = snapBefore.bufferSeqNos[0] || 0;
    const highestRetained = snapBefore.bufferSeqNos[snapBefore.bufferSeqNos.length - 1] || 0;
    const expectedLowest = Number(sent[1].seqNo);
    const expectedMaxSeq = Number(sent[sent.length - 1].seqNo);

    // Now unblock real /message/group/sync and deliver missing sent[0] -> verify paginated recovery of ALL evicted messages!
    blockPull = false;
    await client.coord.enqueueMessage(convKey, sent[0]);
    await client.coord.syncConversationGap(convKey, { targetSeqNo: expectedMaxSeq, expedite: true });
    const recovered = await waitUntil(
      () => (client.convs.get(convKey)?.continuousSeqNo || 0) >= expectedMaxSeq,
      20000,
      100
    );
    const comSeqs = (client.committed.get(convKey) || []).map((x) => x.seqNo);
    const inv = measureInversions(comSeqs);
    const uniqueCommitted = new Set(comSeqs).size;

    cases.push({
      aheadCount,
      totalMessages: sent.length,
      peakBufferSize: peakBuf,
      capRespected100: peakBuf <= 100,
      overflowedFlag: snapBefore.overflowed,
      lowSeqPriorityRetained: lowestRetained === expectedLowest && (aheadCount <= 100 || highestRetained === expectedLowest + 99),
      maxSeqNoHighWatermarkRetained: Number(convBefore.maxSeqNo) === expectedMaxSeq,
      heapDeltaKB: +((heapPeak - heapBefore) / 1024).toFixed(1),
      syncPullPages: client.syncCalls,
      recovered,
      uniqueCommitted,
      completenessRate: +(uniqueCommitted / sent.length).toFixed(6),
      finalOutOfOrder: inv.outOfOrderCount,
    });
    client.close();
  }

  return { scenario: 'S8_buffer_capacity_overflow', cases };
}

// ===================== SCENARIO 9: Disconnect/Reconnect & Client Restart Mid-Gap =====================
async function runS9() {
  const senderUid = 11, recvUid = 12;
  const convKey = `P:${senderUid}`;
  await faultPost('/reset', {});
  const cases = [];

  // 9A: Client disconnect 1s, 5s, 30s -> reconnect on OTHER im-server node -> recoverAfterReconnect
  for (const dropSec of [1, 5, 30]) {
    const t0 = await api('POST', '/message/sync/tail', recvUid, { friendIds: [senderUid], groupIds: [] });
    const baseSeq = Number(t0.json?.data?.privateMaxSeqNos?.[String(senderUid)] || 0);
    let client = await new RealOrderClient(recvUid, WS_URLS[0], { minGapWaitMs: 100, maxGapWaitMs: 200 }).connect();
    client.ensureConv(convKey, 'PRIVATE', senderUid, baseSeq);

    // Send 3 online messages first
    for (let i = 0; i < 3; i++) {
      await api('POST', '/message/private/send', senderUid, {
        recvId: recvUid, type: 0, content: `s9-pre-${dropSec}-${i}`, localId: `s9pre-${(++reqSeq).toString(36)}`,
      });
    }
    await waitUntil(() => (client.convs.get(convKey)?.continuousSeqNo || 0) >= baseSeq + 3, 5000, 50);

    // Disconnect WS for dropSec seconds; send messages while disconnected
    client.ws.close();
    const offlineCount = dropSec === 30 ? 30 : 10;
    const dropStart = Date.now();
    for (let i = 0; i < offlineCount; i++) {
      await api('POST', '/message/private/send', senderUid, {
        recvId: recvUid, type: 0, content: `s9-off-${dropSec}-${i}`, localId: `s9off-${(++reqSeq).toString(36)}`,
      });
      await sleep(Math.floor((dropSec * 1000) / offlineCount));
    }
    const elapsedDrop = Date.now() - dropStart;
    if (elapsedDrop < dropSec * 1000) await sleep(dropSec * 1000 - elapsedDrop);

    // Reconnect on OTHER im-server node (cross-node reconnect!)
    const recStart = performance.now();
    client.wsUrl = WS_URLS[1];
    await client.connect();
    await client.coord.recoverAfterReconnect([convKey]);
    const targetMax = baseSeq + 3 + offlineCount;
    const ok = await waitUntil(() => (client.convs.get(convKey)?.continuousSeqNo || 0) >= targetMax, 10000, 50);
    const recoverMs = +(performance.now() - recStart).toFixed(2);
    const comSeqs = (client.committed.get(convKey) || []).map((x) => x.seqNo);
    const inv = measureInversions(comSeqs);
    const uniqueCount = new Set(comSeqs).size;

    cases.push({
      type: `disconnect_${dropSec}s_cross_node`,
      dropSec,
      sentTotal: 3 + offlineCount,
      recovered: ok,
      recoverMs,
      uniqueCommitted: uniqueCount,
      dupCommitted: comSeqs.length - uniqueCount,
      outOfOrder: inv.outOfOrderCount,
      finalMaxMessageId: client.convs.get(convKey)?.maxMessageId,
      finalContinuousSeqNo: client.convs.get(convKey)?.continuousSeqNo,
    });
    client.close();
  }

  // 9B: Client process restart mid-gap (persist continuousSeqNo / maxSeqNo / maxMessageId, destroy coordinator, recreate & recover!)
  {
    const t0 = await api('POST', '/message/sync/tail', recvUid, { friendIds: [senderUid], groupIds: [] });
    const baseSeq = Number(t0.json?.data?.privateMaxSeqNos?.[String(senderUid)] || 0);
    const sent = [];
    for (let i = 0; i < 6; i++) {
      const r = await api('POST', '/message/private/send', senderUid, {
        recvId: recvUid, type: 0, content: `s9-restart-${i}`, localId: `s9rs-${(++reqSeq).toString(36)}`,
      });
      sent.push(r.json.data);
    }
    await faultPost('/flushNow', {});

    // Client 1 receives msg 0,1 (continuous advances by 2), then msg 4,5 (creates gap 2,3 in buffer), then CRASHES!
    const c1 = new RealOrderClient(recvUid, WS_URLS[0], { minGapWaitMs: 60000, maxGapWaitMs: 60000 });
    c1.ensureConv(convKey, 'PRIVATE', senderUid, baseSeq);
    await c1.coord.enqueueMessage(convKey, sent[0]);
    await c1.coord.enqueueMessage(convKey, sent[1]);
    await c1.coord.enqueueMessage(convKey, sent[4]);
    await c1.coord.enqueueMessage(convKey, sent[5]);
    const persisted = JSON.parse(JSON.stringify({
      targetId: senderUid,
      type: 'PRIVATE',
      continuousSeqNo: c1.convs.get(convKey).continuousSeqNo,
      maxSeqNo: c1.convs.get(convKey).maxSeqNo,
      maxMessageId: c1.convs.get(convKey).maxMessageId,
    }));
    c1.close();

    // Client 2 boots fresh from persisted SQLite/localStorage state -> calls recoverAfterReconnect!
    const c2 = new RealOrderClient(recvUid, WS_URLS[1], { minGapWaitMs: 50, maxGapWaitMs: 100 });
    c2.convs.set(convKey, { ...persisted, pendingLocal: new Set() });
    const tRec = performance.now();
    await c2.coord.recoverAfterReconnect([convKey]);
    const targetMax = Number(sent[sent.length - 1].seqNo);
    const ok = await waitUntil(() => (c2.convs.get(convKey)?.continuousSeqNo || 0) >= targetMax, 8000, 50);
    const comSeqs = (c2.committed.get(convKey) || []).map((x) => x.seqNo);
    cases.push({
      type: 'client_restart_mid_gap',
      persistedBeforeCrash: persisted,
      recovered: ok,
      recoverMs: +(performance.now() - tRec).toFixed(2),
      recoveredSeqsAfterRestart: comSeqs,
      finalContinuousSeqNo: c2.convs.get(convKey)?.continuousSeqNo,
      finalMaxMessageId: c2.convs.get(convKey)?.maxMessageId,
      outOfOrder: measureInversions(comSeqs).outOfOrderCount,
    });
    c2.close();
  }

  return { scenario: 'S9_disconnect_and_restart', cases };
}

// ===================== SCENARIO 10: Ordering Overhead Performance Regression =====================
async function runS10(args) {
  const gid = Number(args.gid || 105);
  const count = Number(args.count || 2000);
  const senders = Number(args.senders || 20);
  const g = loadGroup(gid);
  const convKey = `G:${gid}`;
  await faultPost('/reset', {});

  async function runOneMode(useCoordinator) {
    const t0 = await api('POST', '/message/sync/tail', g.members[0], { friendIds: [], groupIds: [gid] });
    const baseSeq = Number(t0.json?.data?.groupMaxSeqNos?.[String(gid)] || 0);

    const clients = await connectBatch(g.members, { minGapWaitMs: 300, maxGapWaitMs: 800 });
    for (const c of clients) c.ensureConv(convKey, 'GROUP', gid, baseSeq);

    const directReceived = new Map();
    const directE2e = [];
    if (!useCoordinator) {
      for (const c of clients) {
        directReceived.set(c.uid, []);
        c.onWsMessageHook = (frame) => {
          if (frame.cmd === 4 && Number(frame.data?.groupId) === gid) {
            const arr = directReceived.get(c.uid);
            arr.push(Number(frame.data.seqNo || 0));
            const content = frame.data.content || '';
            if (content.startsWith('t:')) {
              const sentMs = Number(content.slice(2, content.indexOf('|')));
              if (Number.isFinite(sentMs)) directE2e.push(Math.max(0, Date.now() - sentMs));
            }
            return false; // bypass coordinator (pre-ordering direct push!)
          }
          return true;
        };
      }
    }

    const cpuBefore = process.cpuUsage();
    const heapBefore = process.memoryUsage().heapUsed;
    const sendLat = [];
    let nextI = 0, sentOK = 0;
    const senderUids = g.members.slice(0, senders);
    const st = performance.now();

    await Promise.all(
      senderUids.map(async (uid) => {
        while (true) {
          const my = nextI++;
          if (my >= count) break;
          const r = await api('POST', '/message/group/send', uid, {
            groupId: gid, type: 0, content: `t:${Date.now()}|s10-${my}`, localId: `s10-${my}-${(++reqSeq).toString(36)}`.slice(0, 30),
          });
          sendLat.push(r.ms);
          if (r.json?.code === 200 && r.json.data) {
            sentOK++;
            if (useCoordinator) {
              const sc = clients.find((x) => x.uid === uid);
              if (sc) sc.coord.enqueueMessage(convKey, r.json.data, { source: 'local_send', alreadyApplied: true });
            }
          }
        }
      })
    );
    const sendSec = (performance.now() - st) / 1000;
    const expectedDeliveries = sentOK * (g.members.length - 1);
    const targetMax = baseSeq + sentOK;

    if (useCoordinator) {
      await waitUntil(() => clients.every((c) => (c.convs.get(convKey)?.continuousSeqNo || 0) >= targetMax), 25000, 100);
    } else {
      await waitUntil(
        () => Array.from(directReceived.values()).reduce((a, b) => a + b.length, 0) >= expectedDeliveries,
        25000,
        100
      );
    }
    const totalSec = (performance.now() - st) / 1000;
    const cpuDelta = process.cpuUsage(cpuBefore);
    const heapDeltaMB = +((process.memoryUsage().heapUsed - heapBefore) / 1024 / 1024).toFixed(2);

    let totalRecv = 0, totalCommit = 0, rawOOO = 0, finalOOO = 0;
    const e2eAll = [], reorderOverhead = [];
    if (useCoordinator) {
      for (const c of clients) {
        const raw = (c.rawArrivals.get(convKey) || []).map((x) => x.seqNo);
        const com = (c.committed.get(convKey) || []).map((x) => x.seqNo);
        totalRecv += raw.length;
        totalCommit += com.length;
        rawOOO += measureInversions(raw).outOfOrderCount;
        finalOOO += measureInversions(com).outOfOrderCount;
        for (const e of c.e2eCommitMs) e2eAll.push(e);
        for (const w of c.reorderWaitMs) reorderOverhead.push(w);
      }
    } else {
      for (const arr of directReceived.values()) {
        totalRecv += arr.length;
        totalCommit += arr.length;
        const inv = measureInversions(arr).outOfOrderCount;
        rawOOO += inv;
        finalOOO += inv;
      }
      for (const e of directE2e) e2eAll.push(e);
    }

    for (const c of clients) c.close();
    await sleep(300);

    return {
      mode: useCoordinator ? 'p0_p1_reorder_coordinator' : 'legacy_direct_push',
      sentOK,
      sendQps: +(sentOK / sendSec).toFixed(2),
      recvThroughput: +(totalRecv / totalSec).toFixed(2),
      commitThroughput: +(totalCommit / totalSec).toFixed(2),
      httpLatency: stats(sendLat),
      e2eLatency: stats(e2eAll),
      clientReorderOverheadLatency: stats(reorderOverhead),
      rawOutOfOrder: rawOOO,
      finalOutOfOrder: finalOOO,
      clientCpuMs: +((cpuDelta.user + cpuDelta.system) / 1000).toFixed(1),
      clientHeapDeltaMB: heapDeltaMB,
    };
  }

  const baseline = await runOneMode(false);
  const ordered = await runOneMode(true);
  return { scenario: 'S10_ordering_overhead_regression', baseline, ordered };
}

async function main() {
  const args = parseArgs();
  const sc = String(args.scenario || 's1').toLowerCase();
  let res;
  switch (sc) {
    case 's1': res = await runS1(args); break;
    case 's2': res = await runS2(args); break;
    case 's3': res = await runS3(args); break;
    case 's4': res = await runS4(args); break;
    case 's5': res = await runS5(args); break;
    case 's6': res = await runS6(args); break;
    case 's7': res = await runS7(args); break;
    case 's8': res = await runS8(args); break;
    case 's9': res = await runS9(args); break;
    case 's10': res = await runS10(args); break;
    default: throw new Error(`Unknown scenario: ${sc}`);
  }
  res.timestamp = new Date().toISOString();
  const out = JSON.stringify(res, null, 2);
  console.log(out);
  if (args.out) {
    fs.writeFileSync(args.out, out);
  }
  process.exit(0);
}

main().catch((err) => {
  console.error('ORDERING BENCH ERROR:', err);
  process.exit(1);
});
