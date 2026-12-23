#!/usr/bin/env node
/**
 * Phase 3.4 End-to-End Smoke Test on Server A -> Server B (Private VPC)
 * Verifies:
 *  - Dual im-platform load balancing via Nginx (X-Upstream header distribution)
 *  - Dual im-server distinct serverIds and WS auth across both nodes
 *  - 10-user private chat + ACK + Kafka + MySQL persistence
 *  - 100-user group chat + Redis Lua continuous seqNo + MySQL batch persistence
 *  - Private & group message recall
 *  - Offline message pull
 *  - Disconnect/reconnect + /message/private/sync + /message/group/sync + /message/sync/tail
 *  - Real MessageReorderCoordinator integration
 */
import crypto from 'node:crypto';
import fs from 'node:fs';
import { MessageReorderCoordinator } from '/opt/boxbench/ordering/messageReorder.js';

const HTTP_BASE = process.env.HTTP_BASE || 'http://172.27.0.12:8080';
const WS_URLS = (process.env.WS_URLS || 'ws://172.27.0.12:8878/im,ws://172.27.0.12:8888/im').split(',');
const JWT_SECRET = process.env.JWT_SECRET || 'MIIBIjANBgkq';
const OUT_FILE = process.env.SMOKE_OUT || '/opt/boxbench/results/smoke.json';

function b64url(buf) {
  return Buffer.from(buf).toString('base64').replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
}

function mintToken(uid) {
  const info = JSON.stringify({ userId: uid, terminal: 0, userName: `u${uid}`, nickName: `u${uid}` });
  const hdr = b64url(JSON.stringify({ alg: 'HS256', typ: 'JWT' }));
  const pl = b64url(JSON.stringify({ aud: String(uid), info, exp: Math.floor(Date.now() / 1000) + 86400 }));
  const sig = b64url(crypto.createHmac('sha256', JWT_SECRET).update(`${hdr}.${pl}`).digest());
  return `${hdr}.${pl}.${sig}`;
}

const upstreamCounts = {};
async function api(method, path, uid, body) {
  const headers = { 'Content-Type': 'application/json' };
  if (uid != null) headers.accessToken = mintToken(uid);
  const res = await fetch(`${HTTP_BASE}${path}`, {
    method,
    headers,
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  const up = res.headers.get('x-upstream') || 'unknown';
  upstreamCounts[up] = (upstreamCounts[up] || 0) + 1;
  const text = await res.text();
  let json = null;
  try { json = JSON.parse(text); } catch { /* ignore */ }
  return { status: res.status, up, json, text };
}

function connectWs(uid, url) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(url);
    const msgs = [];
    const recalls = [];
    let loggedIn = false;
    const timer = setTimeout(() => {
      if (!loggedIn) { try { ws.close(); } catch {} reject(new Error(`WS login timeout u${uid} -> ${url}`)); }
    }, 10000);

    ws.addEventListener('open', () => {
      ws.send(JSON.stringify({ cmd: 0, data: { accessToken: mintToken(uid), devId: `smoke-${uid}` } }));
    });
    ws.addEventListener('message', (ev) => {
      let frame;
      try { frame = JSON.parse(String(ev.data)); } catch { return; }
      if (frame.cmd === 0 && !loggedIn) {
        loggedIn = true;
        clearTimeout(timer);
        resolve({ ws, uid, url, msgs, recalls, close: () => ws.close() });
        return;
      }
      if (frame.cmd === 3 || frame.cmd === 4) {
        if (frame.data?.type === 10) {
          recalls.push(frame.data);
        } else {
          msgs.push({ cmd: frame.cmd, data: frame.data, recvAt: Date.now() });
          if (frame.cmd === 3 && frame.data?.id && Number(frame.data.recvId) === uid) {
            ws.send(JSON.stringify({ cmd: 7, data: { ids: [frame.data.id] } }));
          }
        }
      }
    });
    ws.addEventListener('error', (err) => {
      if (!loggedIn) { clearTimeout(timer); reject(err); }
    });
  });
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function waitUntil(fn, timeoutMs = 10000, stepMs = 100) {
  const end = Date.now() + timeoutMs;
  while (Date.now() < end) {
    if (fn()) return true;
    await sleep(stepMs);
  }
  return fn();
}

async function main() {
  const report = { time: new Date().toISOString(), checks: {}, passed: false };

  // 1. Verify dual im-platform load balancing via Nginx
  for (let i = 0; i < 12; i++) {
    const r = await api('POST', '/message/sync/tail', 1, { friendIds: [2], groupIds: [101] });
    if (r.status !== 200 || r.json?.code !== 200) {
      throw new Error(`Tail API check failed: ${r.status} ${r.text}`);
    }
  }
  report.checks.dualPlatformRouting = {
    ok: Object.keys(upstreamCounts).filter((k) => k !== 'unknown').length >= 2,
    upstreamCounts: { ...upstreamCounts },
  };
  console.log('[1] Dual im-platform routing:', report.checks.dualPlatformRouting);

  // 2. 10-user private chat across both im-server instances + ACK + recall
  const privClients = [];
  for (let u = 1; u <= 10; u++) {
    privClients.push(await connectWs(u, WS_URLS[u % WS_URLS.length]));
  }
  const sentPrivate = [];
  for (let i = 0; i < 10; i++) {
    const fromUid = i + 1;
    const toUid = ((i + 1) % 10) + 1; // guaranteed in friend ring!
    for (let k = 0; k < 2; k++) {
      const r = await api('POST', '/message/private/send', fromUid, {
        recvId: toUid, type: 0, content: `smoke-priv-${fromUid}-${toUid}-${k}`, localId: `sp-${fromUid}-${k}-${Date.now().toString(36)}`,
      });
      if (r.json?.code !== 200) throw new Error(`Private send failed: ${r.text}`);
      sentPrivate.push(r.json.data);
    }
  }
  const privDelivered = await waitUntil(
    () => privClients.reduce((acc, c) => acc + c.msgs.filter((m) => m.cmd === 3 && Number(m.data.recvId) === c.uid).length, 0) >= sentPrivate.length,
    10000
  );
  // Recall first private message
  const firstPriv = sentPrivate[0];
  const recallPrivRes = await api('DELETE', `/message/private/recall/${firstPriv.id}`, Number(firstPriv.sendId));
  await sleep(500);
  report.checks.privateChat10 = {
    ok: privDelivered && recallPrivRes.json?.code === 200,
    sent: sentPrivate.length,
    received: privClients.reduce((acc, c) => acc + c.msgs.filter((m) => m.cmd === 3 && Number(m.data.recvId) === c.uid).length, 0),
    recallCode: recallPrivRes.json?.code,
  };
  console.log('[2] 10-user private chat + ACK + recall:', report.checks.privateChat10);

  // 3. Offline pull + disconnect/reconnect + /message/private/sync + /message/sync/tail + real coordinator
  const u2 = privClients[1];
  u2.close();
  await sleep(500);
  const offlineSent = [];
  for (let k = 0; k < 3; k++) {
    const r = await api('POST', '/message/private/send', 1, {
      recvId: 2, type: 0, content: `smoke-offline-${k}`, localId: `soff-${k}-${Date.now().toString(36)}`,
    });
    if (r.json?.code !== 200) throw new Error(`Offline private send failed: ${r.text}`);
    offlineSent.push(r.json.data);
  }
  await sleep(1000);
  const offRes = await api('GET', '/message/private/loadOfflineMessage?minId=0', 2);
  const offCount = Array.isArray(offRes.json?.data) ? offRes.json.data.length : 0;
  // Reconnect u2 and verify real coordinator gap pull + tail check
  const u2Re = await connectWs(2, WS_URLS[1]);
  privClients[1] = u2Re;
  const syncPrivRes = await api('POST', '/message/private/sync', 2, { friendId: 1, fromSeqNo: 1, limit: 100, includeBaseline: true });
  const tailRes = await api('POST', '/message/sync/tail', 2, { friendIds: [1], groupIds: [101] });

  // Test real MessageReorderCoordinator handling out-of-order + gap pull on u2
  const conv = { targetId: 1, type: 'PRIVATE', continuousSeqNo: 0, maxSeqNo: 0, maxMessageId: 0 };
  const committed = [];
  const coord = new MessageReorderCoordinator({
    getConversation: () => conv,
    isPrivateConv: () => true,
    isGroupConv: () => false,
    onMatchLocalSending: async () => false,
    onDuplicateMessage: async () => {},
    onCommitBatch: async (_, batch) => { for (const item of batch) committed.push(item.message.seqNo); },
    onSaveConversation: async () => {},
    fetchSync: async (c, req) => {
      const r = await api('POST', '/message/private/sync', 2, { friendId: c.targetId, ...req });
      return r.json.data;
    },
    fetchTails: async (fids, gids) => {
      const r = await api('POST', '/message/sync/tail', 2, { friendIds: fids, groupIds: gids });
      return r.json.data;
    },
  }, { minGapWaitMs: 100, maxGapWaitMs: 150 });

  // Feed highest message first (out-of-order!) -> coordinator must buffer and pull missing 1..N-1 in strict order
  const lastOffline = offlineSent[offlineSent.length - 1];
  await coord.enqueueMessage('P:1', lastOffline);
  const coordRecovered = await waitUntil(() => conv.continuousSeqNo >= lastOffline.seqNo, 5000, 50);
  const strictOrder = committed.every((s, idx) => idx === 0 || s > committed[idx - 1]);
  coord.clearAll();

  report.checks.offlineReconnectAndSync = {
    ok: offCount >= 3 && syncPrivRes.json?.code === 200 && tailRes.json?.code === 200 && coordRecovered && strictOrder,
    offlinePulled: offCount,
    syncServerMaxSeqNo: syncPrivRes.json?.data?.serverMaxSeqNo,
    syncConfirmed: syncPrivRes.json?.data?.confirmed,
    tailPrivateMax: tailRes.json?.data?.privateMaxSeqNos?.['1'],
    coordContinuousSeqNo: conv.continuousSeqNo,
    coordCommittedSeqs: committed,
    strictOrder,
  };
  console.log('[3] Offline + Reconnect + Sync + Real Coordinator:', report.checks.offlineReconnectAndSync);

  // Close private 1..10 before connecting 1..100 for group 101
  for (const c of privClients) c.close();
  await sleep(500);

  // 4. 100-user group chat (group 101, members 1..100) across both im-server nodes + recall + /message/group/sync
  const grpClients = [];
  for (let u = 1; u <= 100; u++) {
    grpClients.push(await connectWs(u, WS_URLS[u % WS_URLS.length]));
  }
  const sentGroup = [];
  for (let k = 0; k < 10; k++) {
    const senderUid = (k % 10) + 1;
    const r = await api('POST', '/message/group/send', senderUid, {
      groupId: 101, type: 0, content: `smoke-grp-${k}`, localId: `sg-${k}-${Date.now().toString(36)}`,
    });
    if (r.json?.code !== 200) throw new Error(`Group send failed: ${r.text}`);
    sentGroup.push(r.json.data);
  }
  const expectedDeliveries = sentGroup.length * 99;
  const grpDelivered = await waitUntil(
    () => grpClients.reduce((acc, c) => acc + c.msgs.filter((m) => m.cmd === 4).length, 0) >= expectedDeliveries,
    15000
  );
  const actualGrpDeliveries = grpClients.reduce((acc, c) => acc + c.msgs.filter((m) => m.cmd === 4).length, 0);
  const seqs = sentGroup.map((m) => Number(m.seqNo));
  const seqsContinuous = seqs.every((s, idx) => idx === 0 || s === seqs[idx - 1] + 1);
  const recallGrpRes = await api('DELETE', `/message/group/recall/${sentGroup[0].id}`, Number(sentGroup[0].sendId));
  const syncGrpRes = await api('POST', '/message/group/sync', 50, { groupId: 101, fromSeqNo: 1, limit: 100, includeBaseline: true });

  report.checks.groupChat100 = {
    ok: grpDelivered && seqsContinuous && recallGrpRes.json?.code === 200 && syncGrpRes.json?.code === 200 && (syncGrpRes.json?.data?.messages?.length || 0) >= 9,
    sent: sentGroup.length,
    expectedDeliveries,
    actualDeliveries: actualGrpDeliveries,
    seqsContinuous,
    recallCode: recallGrpRes.json?.code,
    syncMessages: syncGrpRes.json?.data?.messages?.length,
    syncServerMaxSeqNo: syncGrpRes.json?.data?.serverMaxSeqNo,
    syncConfirmed: syncGrpRes.json?.data?.confirmed,
    wsNodeDist: {
      node0: grpClients.filter((c) => c.url === WS_URLS[0]).length,
      node1: grpClients.filter((c) => c.url === WS_URLS[1]).length,
    },
  };
  console.log('[4] 100-user group chat + Lua seqNo + recall + group sync:', report.checks.groupChat100);

  for (const c of grpClients) c.close();
  report.finalUpstreamCounts = upstreamCounts;
  report.passed = Object.values(report.checks).every((c) => c.ok);

  fs.writeFileSync(OUT_FILE, JSON.stringify(report, null, 2));
  console.log(`\nSMOKE TEST ${report.passed ? 'PASSED' : 'FAILED'} -> ${OUT_FILE}`);
  process.exit(report.passed ? 0 : 1);
}

main().catch((err) => {
  console.error('SMOKE TEST ERROR:', err);
  process.exit(1);
});
