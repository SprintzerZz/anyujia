#!/usr/bin/env node
/**
 * P2 Topic D (Part 1): Real Disk-Backed SQLite Sharded Cache Benchmark (mirrors im-uniapp/db/sqliteDb.js)
 * Compares P1 flat `messages` table vs P2 `message_shards` (200/shard) + `conv_shard_meta` (persisted skipRanges) + LRU pruning.
 */
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { performance } from 'node:perf_hooks';
import { DatabaseSync } from 'node:sqlite';
import { fileURLToPath, pathToFileURL } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const rootDir = path.resolve(__dirname, '../..');
const shardMod = await import(pathToFileURL(path.join(rootDir, 'im-uniapp/db/shardedMessageCache.js')).href);
const reorderMod = await import(pathToFileURL(path.join(rootDir, 'im-uniapp/common/messageReorder.js')).href);

function pct(sorted, p) {
  if (!sorted.length) return 0;
  return Number(sorted[Math.min(sorted.length - 1, Math.floor(sorted.length * p))].toFixed(3));
}
function stats(arr) {
  const s = arr.slice().sort((a, b) => a - b);
  const avg = s.reduce((a, b) => a + b, 0) / Math.max(1, s.length);
  return {
    count: s.length,
    avg_ms: Number(avg.toFixed(3)),
    p50_ms: pct(s, 0.5),
    p95_ms: pct(s, 0.95),
    p99_ms: pct(s, 0.99),
    max_ms: Number((s[s.length - 1] || 0).toFixed(3)),
  };
}

function makeMessages(convKey, startSeq, count) {
  const list = [];
  for (let i = 0; i < count; i++) {
    const seq = startSeq + i;
    list.push({
      id: 1_000_000 + seq,
      localId: `${convKey}-loc-${seq}`,
      convKey,
      seqNo: seq,
      sendId: (seq % 100) + 1,
      sendTime: 1_760_000_000_000 + seq * 100,
      type: 0,
      status: 2,
      content: `super-group-message-payload-${seq}-` + 'x'.repeat(96),
    });
  }
  return list;
}

const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'boxim-p2-sqlite-'));
const flatPath = path.join(tmpDir, 'flat_p1.db');
const shardPath = path.join(tmpDir, 'sharded_p2.db');

const flatDb = new DatabaseSync(flatPath);
const shardDb = new DatabaseSync(shardPath);

// Initialize exact schemas from im-uniapp/db/sqliteDb.js
flatDb.exec(`
  PRAGMA journal_mode = WAL;
  CREATE TABLE messages (
    localId TEXT PRIMARY KEY,
    id INTEGER,
    convKey TEXT NOT NULL,
    sendTime INTEGER NOT NULL,
    seqNo INTEGER,
    data TEXT NOT NULL
  );
  CREATE INDEX idx_messages_id ON messages(id);
  CREATE INDEX idx_messages_conv_seq_time ON messages(convKey, seqNo, sendTime);
`);

shardDb.exec(`
  PRAGMA journal_mode = WAL;
  CREATE TABLE message_shards (
    shardKey TEXT PRIMARY KEY,
    convKey TEXT NOT NULL,
    shardId INTEGER NOT NULL,
    minSeqNo INTEGER NOT NULL,
    maxSeqNo INTEGER NOT NULL,
    messageCount INTEGER NOT NULL,
    data TEXT NOT NULL,
    updatedAt INTEGER NOT NULL,
    lastAccessAt INTEGER NOT NULL
  );
  CREATE TABLE conv_shard_meta (
    convKey TEXT PRIMARY KEY,
    data TEXT NOT NULL,
    updatedAt INTEGER NOT NULL
  );
  CREATE INDEX idx_shards_conv_shard ON message_shards(convKey, shardId);
  CREATE INDEX idx_shards_lru ON message_shards(lastAccessAt);
`);

const flatInsert = flatDb.prepare('INSERT OR REPLACE INTO messages(localId,id,convKey,sendTime,seqNo,data) VALUES (?,?,?,?,?,?)');
const flatRecent = flatDb.prepare('SELECT data FROM messages WHERE convKey = ? ORDER BY seqNo DESC, sendTime DESC LIMIT ?');
const flatRange = flatDb.prepare('SELECT data FROM messages WHERE convKey = ? AND seqNo >= ? AND seqNo <= ? ORDER BY seqNo ASC, sendTime ASC');

const shardGet = shardDb.prepare('SELECT shardKey,convKey,shardId,minSeqNo,maxSeqNo,messageCount,data,updatedAt,lastAccessAt FROM message_shards WHERE shardKey = ?');
const shardUpsert = shardDb.prepare('INSERT OR REPLACE INTO message_shards(shardKey,convKey,shardId,minSeqNo,maxSeqNo,messageCount,data,updatedAt,lastAccessAt) VALUES (?,?,?,?,?,?,?,?,?)');
const shardRecent = shardDb.prepare('SELECT shardKey,convKey,shardId,data FROM message_shards WHERE convKey = ? ORDER BY shardId DESC LIMIT ?');
const shardMetaUpsert = shardDb.prepare('INSERT OR REPLACE INTO conv_shard_meta(convKey,data,updatedAt) VALUES (?,?,?)');
const shardMetaGet = shardDb.prepare('SELECT data FROM conv_shard_meta WHERE convKey = ?');

function writeFlatBatch(msgs) {
  flatDb.exec('BEGIN');
  for (const m of msgs) {
    flatInsert.run(m.localId, m.id, m.convKey, m.sendTime, m.seqNo, JSON.stringify(m));
  }
  flatDb.exec('COMMIT');
}

function writeShardBatch(msgs) {
  const groups = shardMod.groupMessagesByShard(msgs);
  const now = Date.now();
  shardDb.exec('BEGIN');
  for (const [key, bucket] of groups.entries()) {
    const row = shardGet.get(key);
    const existing = row ? {
      shardKey: row.shardKey, convKey: row.convKey, shardId: Number(row.shardId),
      minSeqNo: Number(row.minSeqNo), maxSeqNo: Number(row.maxSeqNo), messageCount: Number(row.messageCount),
      messages: JSON.parse(row.data), updatedAt: Number(row.updatedAt), lastAccessAt: Number(row.lastAccessAt),
    } : undefined;
    const next = shardMod.mergeMessagesIntoShard(bucket.convKey, bucket.shardId, existing, bucket.messages, now);
    shardUpsert.run(next.shardKey, next.convKey, next.shardId, next.minSeqNo, next.maxSeqNo, next.messageCount, JSON.stringify(next.messages), next.updatedAt, next.lastAccessAt);
  }
  shardDb.exec('COMMIT');
}

function pruneShards(opts) {
  const rows = shardDb.prepare('SELECT shardKey,convKey,shardId,lastAccessAt FROM message_shards').all();
  const meta = rows.map((r) => ({ shardKey: r.shardKey, convKey: r.convKey, shardId: Number(r.shardId), lastAccessAt: Number(r.lastAccessAt) }));
  const evict = shardMod.selectShardsToEvict(meta, opts);
  if (evict.length) {
    shardDb.exec('BEGIN');
    const del = shardDb.prepare('DELETE FROM message_shards WHERE shardKey = ?');
    for (const k of evict) del.run(k);
    shardDb.exec('COMMIT');
  }
  return evict.length;
}

const results = { time: new Date().toISOString(), engine: 'SQLite (real disk WAL, exact im-uniapp sqliteDb.js schema)' };

// === D1: Super-group 50,000-message bulk ingest (500 batches of 100 msgs) ===
const convKey = '2-50001';
const flatBatchMs = [];
const shardBatchMs = [];
const tFlatStart = performance.now();
for (let b = 0; b < 500; b++) {
  const batch = makeMessages(convKey, b * 100 + 1, 100);
  const ts = performance.now();
  writeFlatBatch(batch);
  flatBatchMs.push(performance.now() - ts);
}
const flatTotalMs = performance.now() - tFlatStart;

let prunedInD1 = 0;
const tShardStart = performance.now();
for (let b = 0; b < 500; b++) {
  const batch = makeMessages(convKey, b * 100 + 1, 100);
  const ts = performance.now();
  writeShardBatch(batch);
  if ((b + 1) % 25 === 0) prunedInD1 += pruneShards();
  shardBatchMs.push(performance.now() - ts);
}
prunedInD1 += pruneShards();
const shardTotalMs = performance.now() - tShardStart;

const flatRowsAfter = Number(flatDb.prepare('SELECT COUNT(*) AS c FROM messages WHERE convKey = ?').get(convKey).c);
const shardCountAfter = Number(shardDb.prepare('SELECT COUNT(*) AS c FROM message_shards WHERE convKey = ?').get(convKey).c);
const shardMsgsAfter = Number(shardDb.prepare('SELECT COALESCE(SUM(messageCount),0) AS c FROM message_shards WHERE convKey = ?').get(convKey).c);
const flatSizeKB = Number((fs.statSync(flatPath).size / 1024).toFixed(1));
const shardSizeKB = Number((fs.statSync(shardPath).size / 1024).toFixed(1));

results.D1_supergroup_50k_ingest = {
  total_messages_ingested: 50000,
  batch_size: 100,
  flat_p1: {
    total_ms: Number(flatTotalMs.toFixed(1)),
    batch_latency: stats(flatBatchMs),
    stored_rows: flatRowsAfter,
    db_file_kb: flatSizeKB,
  },
  sharded_p2: {
    total_ms: Number(shardTotalMs.toFixed(1)),
    batch_latency: stats(shardBatchMs),
    retained_shards: shardCountAfter,
    retained_messages: shardMsgsAfter,
    evicted_cold_shards: prunedInD1,
    db_file_kb: shardSizeKB,
    write_time_reduction_pct: Number(((1 - shardTotalMs / flatTotalMs) * 100).toFixed(2)),
    storage_reduction_pct: Number(((1 - shardSizeKB / flatSizeKB) * 100).toFixed(2)),
  },
};

// === D2: Cold-start recent 30 messages read (200 iterations) ===
const flatRecentMs = [];
const shardRecentMs = [];
for (let i = 0; i < 200; i++) {
  const t1 = performance.now();
  const r1 = flatRecent.all(convKey, 30).map((r) => JSON.parse(r.data)).reverse();
  flatRecentMs.push(performance.now() - t1);
  if (r1.length !== 30 || r1[29].seqNo !== 50000) throw new Error('flat recent mismatch');

  const t2 = performance.now();
  const srows = shardRecent.all(convKey, 2).map((r) => ({ shardKey: r.shardKey, convKey: r.convKey, shardId: Number(r.shardId), messages: JSON.parse(r.data) }));
  const r2 = shardMod.extractRecentFromShards(srows, 30);
  shardRecentMs.push(performance.now() - t2);
  if (r2.length !== 30 || r2[29].seqNo !== 50000) throw new Error('shard recent mismatch');
}
results.D2_cold_start_tail30 = {
  flat_p1: stats(flatRecentMs),
  sharded_p2: stats(shardRecentMs),
};

// === D3: Cross-shard pagination (20 consecutive 30-msg page-ups inside retained [45001..50000]) ===
const flatPageMs = [];
const shardPageMs = [];
for (let round = 0; round < 10; round++) {
  for (let p = 0; p < 20; p++) {
    const hi = 50000 - p * 30;
    const lo = hi - 29;
    const t1 = performance.now();
    const r1 = flatRange.all(convKey, lo, hi).map((r) => JSON.parse(r.data));
    flatPageMs.push(performance.now() - t1);

    const t2 = performance.now();
    const ids = shardMod.computeShardIdsForRange(lo, hi);
    const shards = ids.map((id) => shardGet.get(shardMod.buildShardKey(convKey, id))).filter(Boolean)
      .map((r) => ({ shardKey: r.shardKey, convKey: r.convKey, shardId: Number(r.shardId), messages: JSON.parse(r.data) }));
    const r2 = shardMod.extractRangeFromShards(shards, lo, hi);
    shardPageMs.push(performance.now() - t2);
    if (r1.length !== 30 || r2.length !== 30 || r2[0].seqNo !== lo || r2[29].seqNo !== hi) {
      throw new Error(`page mismatch [${lo}..${hi}]`);
    }
  }
}
results.D3_cross_shard_pagination = {
  flat_p1: stats(flatPageMs),
  sharded_p2: stats(shardPageMs),
};

// === D4: Cold-start persisted skipRanges vs P1 RAM-only skipRanges ===
const skips = [{ start: 1, end: 100 }, { start: 501, end: 520 }, { start: 1001, end: 1015 }];
shardMetaUpsert.run(convKey, JSON.stringify({ skipRanges: skips }), Date.now());
const loadedMeta = JSON.parse(shardMetaGet.get(convKey).data);

async function simColdStartSyncCalls(hydrate) {
  let syncCalls = 0;
  const conv = { key: convKey, type: 1, targetId: 50001, minSeqNo: 1, maxSeqNo: 1000, continuousSeqNo: 1000, maxMessageId: 1000 };
  let timerId = 1;
  const timers = new Map();
  const coord = new reorderMod.MessageReorderCoordinator({
    getConversation: () => conv,
    buildConvKey: (t, id) => `${t}-${id}`,
    onSaveConversation: async () => {},
    onCommitBatch: async () => {},
    onDuplicateMessage: async () => {},
    onMatchLocalSending: async () => false,
    fetchSync: async () => {
      syncCalls++;
      return { messages: [], skipRanges: [{ start: 1001, end: 1015 }], serverMaxSeqNo: 1016, hasMore: false, confirmed: true };
    },
    fetchTails: async () => ({ privateMaxSeqNos: {}, groupMaxSeqNos: {} }),
    isPrivateConv: () => false,
    isGroupConv: () => true,
  }, {
    scheduleTimer: (fn) => { const id = timerId++; timers.set(id, fn); return id; },
    cancelTimer: (id) => timers.delete(id),
  });
  if (hydrate) coord.hydrateSkipRanges(convKey, loadedMeta.skipRanges);
  await coord.enqueueMessage(convKey, { id: 2016, localId: 'c-1016', seqNo: 1016, sendTime: Date.now() });
  for (const [, fn] of Array.from(timers.entries())) { await fn(); }
  return { syncCalls, continuousSeqNo: conv.continuousSeqNo };
}
const p1Cold = await simColdStartSyncCalls(false);
const p2Cold = await simColdStartSyncCalls(true);
results.D4_cold_start_skip_hydration = {
  p1_no_persisted_skips: p1Cold,
  p2_hydrated_from_conv_shard_meta: p2Cold,
  redundant_sync_reduction_pct: p1Cold.syncCalls > 0 ? Number(((1 - p2Cold.syncCalls / p1Cold.syncCalls) * 100).toFixed(1)) : 0,
};

// === D5: 50 super groups x 1,500 msgs (375+ shards -> pruned to <=200 global cap, 50/50 tail shards pinned) ===
for (let g = 1; g <= 50; g++) {
  const ck = `2-700${g}`;
  for (let b = 0; b < 15; b++) {
    writeShardBatch(makeMessages(ck, b * 100 + 1, 100));
  }
}
const shardsBeforeGlobal = Number(shardDb.prepare('SELECT COUNT(*) AS c FROM message_shards').get().c);
const tPrune = performance.now();
const evictedGlobal = pruneShards();
const pruneMs = performance.now() - tPrune;
const shardsAfterGlobal = Number(shardDb.prepare('SELECT COUNT(*) AS c FROM message_shards').get().c);
let pinnedHits = 0;
for (let g = 1; g <= 50; g++) {
  const ck = `2-700${g}`;
  const tailKey = shardMod.buildShardKey(ck, shardMod.computeShardId(1500));
  if (shardGet.get(tailKey)) pinnedHits++;
}
results.D5_50_groups_global_lru_eviction = {
  groups: 50,
  msgs_per_group: 1500,
  shards_before_prune: shardsBeforeGlobal,
  shards_evicted: evictedGlobal,
  shards_after_prune: shardsAfterGlobal,
  global_cap: 200,
  prune_duration_ms: Number(pruneMs.toFixed(2)),
  active_tail_shards_pinned: `${pinnedHits}/50`,
  all_tail_shards_preserved: pinnedHits === 50 && shardsAfterGlobal <= 200,
};

flatDb.close();
shardDb.close();
fs.rmSync(tmpDir, { recursive: true, force: true });

const outDir = path.join(rootDir, 'bench/raw-results/p2/local-cache');
fs.mkdirSync(outDir, { recursive: true });
const outFile = path.join(outDir, 'p2_sqlite_sharded_bench.json');
fs.writeFileSync(outFile, JSON.stringify(results, null, 2));
console.log(JSON.stringify(results, null, 2));
console.log('Saved ->', outFile);
