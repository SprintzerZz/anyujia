#!/usr/bin/env node
/**
 * P2 Topic B: Live Prometheus Observability & Alert Threshold Verification + Metrics Endpoint Overhead
 * Runs on Server A against dual im-platform (172.27.0.10:8080) & dual im-server (8878/8888).
 */
import crypto from 'node:crypto';
import fs from 'node:fs';
import { MessageReorderCoordinator } from '/opt/boxbench/ordering/messageReorder.js';

const B_PRIV = process.env.BENCH_SERVER_B_PRIVATE_IP || '172.27.0.10';
const HTTP_BASE = `http://${B_PRIV}:8080`;
const WS_URLS = [`ws://${B_PRIV}:8878/im`, `ws://${B_PRIV}:8888/im`];
const JWT_SECRET = process.env.JWT_SECRET || 'MIIBIjANBgkq';
const OUT_FILE = process.env.OUT_FILE || '/opt/boxbench/results/p2_observability.json';

function b64url(buf) {
  return Buffer.from(buf).toString('base64').replace(/=/g, '').replace(/\+/g, '-').replace(/\//g, '_');
}
const tokCache = new Map();
function mintToken(uid) {
  if (tokCache.has(uid)) return tokCache.get(uid);
  const hdr = b64url(JSON.stringify({ alg: 'HS256', typ: 'JWT' }));
  const now = Math.floor(Date.now() / 1000);
  const info = JSON.stringify({ userId: uid, userName: `u${uid}`, nickName: `u${uid}`, terminal: 0 });
  const pl = b64url(JSON.stringify({ aud: String(uid), exp: now + 86400, info }));
  const sig = b64url(crypto.createHmac('sha256', JWT_SECRET).update(`${hdr}.${pl}`).digest());
  const t = `${hdr}.${pl}.${sig}`;
  tokCache.set(uid, t);
  return t;
}

async function api(path, uid, body = null, method = 'POST') {
  const headers = { 'Content-Type': 'application/json' };
  if (uid != null) headers.accessToken = mintToken(uid);
  const res = await fetch(`${HTTP_BASE}${path}`, {
    method,
    headers,
    body: body ? JSON.stringify(body) : undefined,
  });
  const text = await res.text();
  try {
    return { status: res.status, json: JSON.parse(text) };
  } catch {
    return { status: res.status, text };
  }
}

async function setFault(cfg) {
  await fetch(`${HTTP_BASE}/bench-p1/bench/fault/config`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(cfg),
  });
  await fetch(`${HTTP_BASE}/bench-p2/bench/fault/config`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(cfg),
  });
}

async function resetFault() {
  await fetch(`${HTTP_BASE}/bench-p1/bench/fault/reset`, { method: 'POST' });
  await fetch(`${HTTP_BASE}/bench-p2/bench/fault/reset`, { method: 'POST' });
}

async function scrapeAll() {
  const endpoints = {
    p1: `${HTTP_BASE}/metrics-p1`,
    p2: `${HTTP_BASE}/metrics-p2`,
    s1: `${HTTP_BASE}/metrics-s1`,
    s2: `${HTTP_BASE}/metrics-s2`,
  };
  const out = {};
  for (const [k, url] of Object.entries(endpoints)) {
    const r = await fetch(url);
    out[k] = await r.text();
  }
  return out;
}

function sumMetric(texts, metricName, labelContains = '') {
  let sum = 0;
  for (const txt of texts) {
    for (const line of txt.split('\n')) {
      if (!line || line.startsWith('#')) continue;
      if (!line.startsWith(metricName)) continue;
      const spaceIdx = line.lastIndexOf(' ');
      if (spaceIdx < 0) continue;
      const head = line.slice(0, spaceIdx);
      if (head !== metricName && !head.startsWith(metricName + '{')) continue;
      if (labelContains && !head.includes(labelContains)) continue;
      const v = Number(line.slice(spaceIdx + 1));
      if (Number.isFinite(v)) sum += v;
    }
  }
  return sum;
}

function parseHistogramBuckets(texts, bucketMetric, labelContains = '') {
  const buckets = new Map();
  for (const txt of texts) {
    for (const line of txt.split('\n')) {
      if (!line.startsWith(bucketMetric + '{')) continue;
      if (labelContains && !line.includes(labelContains)) continue;
      const m = line.match(/le="([^"]+)"/);
      if (!m) continue;
      const le = m[1];
      const v = Number(line.slice(line.lastIndexOf(' ') + 1));
      if (Number.isFinite(v)) {
        buckets.set(le, (buckets.get(le) || 0) + v);
      }
    }
  }
  return Object.fromEntries(buckets);
}

function estimateHistogramQuantile(buckets, q) {
  const entries = Object.entries(buckets)
    .filter(([le]) => le !== '+Inf')
    .map(([le, cnt]) => [Number(le), cnt])
    .sort((a, b) => a[0] - b[0]);
  const total = buckets['+Inf'] || (entries.length ? entries[entries.length - 1][1] : 0);
  if (total <= 0) return 0;
  const target = total * q;
  let prevLe = 0;
  let prevCnt = 0;
  for (const [le, cnt] of entries) {
    if (cnt >= target) {
      const frac = cnt === prevCnt ? 0 : (target - prevCnt) / (cnt - prevCnt);
      return prevLe + frac * (le - prevLe);
    }
    prevLe = le;
    prevCnt = cnt;
  }
  return entries.length ? entries[entries.length - 1][0] : 0;
}

class ObsWsClient {
  constructor(uid, wsUrl) {
    this.uid = uid;
    this.wsUrl = wsUrl;
    this.ws = null;
    this.convs = new Map();
    this.committed = [];
    this.coord = new MessageReorderCoordinator({
      getConversation: (k) => this.convs.get(k),
      buildConvKey: (t, id) => `${t}-${id}`,
      onSaveConversation: async () => {},
      onCommitBatch: async (_k, entries) => {
        for (const e of entries) this.committed.push(e.message.seqNo);
      },
      onDuplicateMessage: async () => {},
      onMatchLocalSending: async () => false,
      fetchSync: async (conv, params) => {
        const res = await api('/message/group/sync', this.uid, {
          groupId: conv.targetId,
          fromSeqNo: params.fromSeqNo,
          toSeqNo: params.toSeqNo,
          limit: params.limit,
          includeBaseline: params.includeBaseline,
        });
        const d = res.json?.data || {};
        return {
          messages: d.messages || [],
          skipRanges: d.skipRanges || [],
          syncStartSeqNo: d.syncStartSeqNo,
          serverMaxSeqNo: Number(d.serverMaxSeqNo || 0),
          hasMore: Boolean(d.hasMore),
          nextSeqNo: d.nextSeqNo,
          confirmed: d.confirmed !== false,
        };
      },
      fetchTails: async (f, g) => (await api('/message/sync/tail', this.uid, { friendIds: f, groupIds: g })).json?.data || {},
      isPrivateConv: (c) => c.type === 0,
      isGroupConv: (c) => c.type === 1,
      metricsPlatform: 'web',
      onReportMetrics: async (batch) => {
        await api('/message/sync/metrics', this.uid, batch);
      },
    });
  }

  connect() {
    return new Promise((resolve, reject) => {
      const ws = new WebSocket(this.wsUrl);
      this.ws = ws;
      const timer = setTimeout(() => reject(new Error(`WS login timeout u${this.uid}`)), 10000);
      ws.addEventListener('open', () => {
        ws.send(JSON.stringify({ cmd: 0, data: { accessToken: mintToken(this.uid), devId: `obs-${this.uid}` } }));
      });
      ws.addEventListener('message', (ev) => {
        const msg = JSON.parse(String(ev.data));
        if (msg.cmd === 0) {
          clearTimeout(timer);
          resolve();
        } else if (msg.cmd === 4 && msg.data) {
          const m = msg.data;
          const convKey = `1-${m.groupId}`;
          if (!this.convs.has(convKey)) {
            this.convs.set(convKey, { key: convKey, type: 1, targetId: m.groupId, minSeqNo: 1, maxSeqNo: 0, continuousSeqNo: 0, maxMessageId: 0 });
          }
          void this.coord.enqueueMessage(convKey, m, { source: 'realtime' });
        }
      });
      ws.addEventListener('error', (e) => {
        clearTimeout(timer);
        reject(e);
      });
    });
  }

  close() {
    try { this.coord.clearAll(); } catch {}
    try { this.ws?.close(); } catch {}
  }
}

async function main() {
  const groups = JSON.parse(fs.readFileSync('/opt/boxbench/groups.json', 'utf8'));
  const g100 = groups.find((g) => g.members.length === 100);
  if (!g100) throw new Error('No 100-member group found in groups.json');

  await resetFault();
  const baseScrape = await scrapeAll();
  const report = { time: new Date().toISOString(), groupId: g100.id, scenarios: {} };

  // === B1: Out-of-order delay injection (40%, 0~600ms) + real client metrics reporting ===
  console.log('[B1] Connecting 40 real clients + injecting 40% 0~600ms delay before Kafka...');
  const clients = [];
  for (let i = 0; i < 40; i++) {
    const c = new ObsWsClient(g100.members[i], WS_URLS[i % WS_URLS.length]);
    await c.connect();
    clients.push(c);
  }
  await new Promise((r) => setTimeout(r, 800));
  const midServerScrape = await scrapeAll();
  const onlineS1 = sumMetric([midServerScrape.s1], 'im_server_online_channels');
  const onlineS2 = sumMetric([midServerScrape.s2], 'im_server_online_channels');

  await setFault({ sendDelayRatio: 0.4, sendDelayMaxMs: 600 });
  const senders = g100.members.slice(40, 60);
  const sendPromises = [];
  for (let i = 0; i < 200; i++) {
    const uid = senders[i % senders.length];
    sendPromises.push(api('/message/group/send', uid, { localId: `obs-b1-${Date.now()}-${i}`, groupId: g100.id, type: 0, content: `obs-b1-${i}` }));
    if (sendPromises.length >= 20) {
      await Promise.all(sendPromises.splice(0));
    }
  }
  await Promise.all(sendPromises);
  await new Promise((r) => setTimeout(r, 2500));
  for (const c of clients) {
    await c.coord.flushMetrics();
  }
  await resetFault();
  const afterB1 = await scrapeAll();

  const b1Recv = sumMetric([afterB1.p1, afterB1.p2], 'im_client_messages_received_total', 'chat_type="group"')
    - sumMetric([baseScrape.p1, baseScrape.p2], 'im_client_messages_received_total', 'chat_type="group"');
  const b1Ooo = sumMetric([afterB1.p1, afterB1.p2], 'im_client_messages_out_of_order_total', 'chat_type="group"')
    - sumMetric([baseScrape.p1, baseScrape.p2], 'im_client_messages_out_of_order_total', 'chat_type="group"');
  const b1Cancelled = sumMetric([afterB1.p1, afterB1.p2], 'im_client_gap_pull_cancelled_total', 'chat_type="group"')
    - sumMetric([baseScrape.p1, baseScrape.p2], 'im_client_gap_pull_cancelled_total', 'chat_type="group"');
  const b1Buckets = parseHistogramBuckets([afterB1.p1, afterB1.p2], 'im_client_reorder_wait_seconds_bucket', 'chat_type="group"');
  const b1P99s = estimateHistogramQuantile(b1Buckets, 0.99);
  const b1P50s = estimateHistogramQuantile(b1Buckets, 0.50);
  const b1OooRate = b1Recv > 0 ? b1Ooo / b1Recv : 0;

  report.scenarios.B1_client_ordering_metrics = {
    received_delta: b1Recv,
    out_of_order_delta: b1Ooo,
    out_of_order_rate: Number(b1OooRate.toFixed(4)),
    gap_pull_cancelled_delta: b1Cancelled,
    reorder_wait_p50_ms: Number((b1P50s * 1000).toFixed(1)),
    reorder_wait_p99_ms: Number((b1P99s * 1000).toFixed(1)),
    histogram_buckets: b1Buckets,
    alert_ImClientOutOfOrderRateHigh_triggered: b1OooRate > 0.15,
    alert_ImClientReorderWaitP99High_triggered: b1P99s > 0.5,
  };
  console.log('[B1]', JSON.stringify(report.scenarios.B1_client_ordering_metrics));

  // === B2: Server-side group sync storm detection + rate limit rejection metrics ===
  // Fire 120 concurrent /message/group/sync requests for g100 -> ~60 per im-platform instance, crosses stormThreshold=30 in 10s window!
  console.log('[B2] Firing 120 simultaneous /message/group/sync calls to trigger burst_window storm detector...');
  const b2Reqs = [];
  for (let i = 0; i < 120; i++) {
    const uid = g100.members[i % g100.members.length];
    b2Reqs.push(api('/message/group/sync', uid, { groupId: g100.id, fromSeqNo: 1, toSeqNo: 50, limit: 50, includeBaseline: false }));
  }
  await Promise.all(b2Reqs);
  const afterB2 = await scrapeAll();
  const stormBurstDelta = sumMetric([afterB2.p1, afterB2.p2], 'im_sync_storm_detected_total', 'trigger="burst_window"')
    - sumMetric([afterB1.p1, afterB1.p2], 'im_sync_storm_detected_total', 'trigger="burst_window"');
  const syncAcceptedDelta = sumMetric([afterB2.p1, afterB2.p2], 'im_sync_requests_total', 'chat_type="group",outcome="accepted"')
    - sumMetric([afterB1.p1, afterB1.p2], 'im_sync_requests_total', 'chat_type="group",outcome="accepted"');
  const syncDurBuckets = parseHistogramBuckets([afterB2.p1, afterB2.p2], 'im_sync_request_duration_seconds_bucket', 'chat_type="group"');

  report.scenarios.B2_server_storm_detection = {
    sync_fired: 120,
    sync_accepted_delta: syncAcceptedDelta,
    storm_burst_window_delta: stormBurstDelta,
    sync_duration_p99_ms: Number((estimateHistogramQuantile(syncDurBuckets, 0.99) * 1000).toFixed(2)),
    alert_ImGroupSyncStormDetected_triggered: stormBurstDelta >= 1,
  };
  console.log('[B2]', JSON.stringify(report.scenarios.B2_server_storm_detection));

  // === B3: Unconfirmed sync (failSyncFlush=true on a fresh group 102 routed to platform1 so firstVisible==null && hadPending==true) ===
  const gEmpty = groups.find((g) => g.id !== g100.id && g.members.length === 100) || g100;
  console.log(`[B3] Injecting holdBatchFlush + failSyncFlush on fresh group ${gEmpty.id} via platform1...`);
  await setFault({ holdBatchFlush: true, failSyncFlush: true });
  await api('/bench-p1/message/group/send', gEmpty.members[0], { localId: `obs-b3-${Date.now()}-1`, groupId: gEmpty.id, type: 0, content: 'obs-b3-pending-1' });
  await api('/bench-p1/message/group/send', gEmpty.members[0], { localId: `obs-b3-${Date.now()}-2`, groupId: gEmpty.id, type: 0, content: 'obs-b3-pending-2' });
  const b3Res = [];
  for (let i = 0; i < 15; i++) {
    b3Res.push(await api('/bench-p1/message/group/sync', gEmpty.members[i + 1], { groupId: gEmpty.id, fromSeqNo: 1, toSeqNo: 250, limit: 100, includeBaseline: true }));
  }
  await resetFault();
  const afterB3 = await scrapeAll();
  const unconfirmedDelta = sumMetric([afterB3.p1, afterB3.p2], 'im_sync_requests_total', 'outcome="unconfirmed"')
    - sumMetric([afterB2.p1, afterB2.p2], 'im_sync_requests_total', 'outcome="unconfirmed"');
  const flushPendingDelta = sumMetric([afterB3.p1, afterB3.p2], 'im_sync_flush_pending_total', 'chat_type="group"')
    - sumMetric([afterB2.p1, afterB2.p2], 'im_sync_flush_pending_total', 'chat_type="group"');

  report.scenarios.B3_unconfirmed_sync_alert = {
    requests: 15,
    unconfirmed_group_id: gEmpty.id,
    unconfirmed_metric_delta: unconfirmedDelta,
    flush_pending_metric_delta: flushPendingDelta,
    alert_ImSyncUnconfirmedRatioHigh_triggered: unconfirmedDelta >= 1,
  };
  console.log('[B3]', JSON.stringify(report.scenarios.B3_unconfirmed_sync_alert));

  // === B4: im-server Prometheus /metrics + Cardinality Hygiene Check ===
  const allMetricText = [afterB3.p1, afterB3.p2, afterB3.s1, afterB3.s2].join('\n');
  const unnormalizedNodeTopicMatch = allMetricText.match(/topic="im\.message\.(group|private|system)\.\d+"/g) || [];
  const s1Conc = sumMetric([afterB3.s1], 'im_kafka_consumer_concurrency', 'topic="im.message.group.node"');
  const s2Conc = sumMetric([afterB3.s2], 'im_kafka_consumer_concurrency', 'topic="im.message.group.node"');
  const s1Consumed = sumMetric([afterB3.s1], 'im_kafka_consume_records_total', 'topic="im.message.group.node"');
  const s2Consumed = sumMetric([afterB3.s2], 'im_kafka_consume_records_total', 'topic="im.message.group.node"');
  const s1Dlq = sumMetric([afterB3.s1], 'im_kafka_dlq_published_total');

  report.scenarios.B4_server_metrics_and_cardinality = {
    im_server1_online_channels: onlineS1,
    im_server2_online_channels: onlineS2,
    im_server1_group_concurrency: s1Conc,
    im_server2_group_concurrency: s2Conc,
    im_server1_group_records_consumed: s1Consumed,
    im_server2_group_records_consumed: s2Consumed,
    im_server1_dlq_published_total: s1Dlq,
    unnormalized_dynamic_serverId_topics_found: unnormalizedNodeTopicMatch.length,
    cardinality_hygiene_ok: unnormalizedNodeTopicMatch.length === 0,
  };
  console.log('[B4]', JSON.stringify(report.scenarios.B4_server_metrics_and_cardinality));

  // === B5: Metrics ingest endpoint load test (100 QPS for 15s = 1,500 reports) ===
  console.log('[B5] Load testing POST /message/sync/metrics at ~100 QPS for 15s (simulating 3,000 clients / 30s)...');
  const lats = [];
  let okCnt = 0;
  let errCnt = 0;
  const tStart = Date.now();
  const payload = {
    platform: 'web',
    chatType: 'group',
    receivedCount: 30,
    outOfOrderCount: 2,
    gapPullTriggered: 0,
    gapPullCancelled: 1,
    stormEvents: 0,
    bufferOverflows: 0,
    reorderWaitMsSamples: [12, 25],
  };
  const workers = [];
  for (let w = 0; w < 10; w++) {
    workers.push((async () => {
      let iter = 0;
      while (Date.now() - tStart < 15000) {
        const uid = g100.members[(w * 10 + (iter++ % 10)) % g100.members.length];
        const ts = performance.now();
        const r = await api('/message/sync/metrics', uid, payload);
        lats.push(performance.now() - ts);
        if (r.status === 200 && r.json?.code === 200) okCnt++;
        else errCnt++;
        await new Promise((res) => setTimeout(res, 95));
      }
    })());
  }
  await Promise.all(workers);
  const elapsedSec = (Date.now() - tStart) / 1000;
  lats.sort((a, b) => a - b);
  const pct = (p) => lats.length ? lats[Math.min(lats.length - 1, Math.floor(lats.length * p))] : 0;

  report.scenarios.B5_metrics_ingest_overhead = {
    duration_sec: Number(elapsedSec.toFixed(2)),
    total_requests: okCnt + errCnt,
    ok_count: okCnt,
    error_count: errCnt,
    actual_qps: Number((okCnt / elapsedSec).toFixed(1)),
    latency_avg_ms: Number((lats.reduce((a, b) => a + b, 0) / Math.max(1, lats.length)).toFixed(2)),
    latency_p50_ms: Number(pct(0.5).toFixed(2)),
    latency_p95_ms: Number(pct(0.95).toFixed(2)),
    latency_p99_ms: Number(pct(0.99).toFixed(2)),
    latency_max_ms: Number((lats[lats.length - 1] || 0).toFixed(2)),
  };
  console.log('[B5]', JSON.stringify(report.scenarios.B5_metrics_ingest_overhead));

  for (const c of clients) c.close();
  fs.writeFileSync(OUT_FILE, JSON.stringify(report, null, 2));
  console.log(`Saved observability report -> ${OUT_FILE}`);
}

main().catch((e) => {
  console.error(e);
  process.exit(1);
});
