import test from 'node:test';
import assert from 'node:assert/strict';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const rootDir = path.resolve(__dirname, '../..');

const webShardMod = await import(pathToFileURL(path.join(rootDir, 'im-web/src/db/shardedMessageCache.ts')).href);
const uniShardMod = await import(pathToFileURL(path.join(rootDir, 'im-uniapp/db/shardedMessageCache.js')).href);
const webReorderMod = await import(pathToFileURL(path.join(rootDir, 'im-web/src/utils/messageReorder.ts')).href);
const uniReorderMod = await import(pathToFileURL(path.join(rootDir, 'im-uniapp/common/messageReorder.js')).href);

function createFakeClock() {
  let now = 10_000;
  let nextId = 1;
  const timers = new Map();
  return {
    now: () => now,
    scheduleTimer(fn, delayMs) {
      const id = nextId++;
      timers.set(id, { fn, runAt: now + Math.max(0, delayMs) });
      return id;
    },
    cancelTimer(id) {
      timers.delete(id);
    },
    async advance(ms) {
      const target = now + ms;
      while (true) {
        let nextEntry = null;
        for (const [id, item] of timers.entries()) {
          if (item.runAt <= target && (!nextEntry || item.runAt < nextEntry.item.runAt)) {
            nextEntry = { id, item };
          }
        }
        if (!nextEntry) break;
        timers.delete(nextEntry.id);
        now = nextEntry.item.runAt;
        nextEntry.item.fn();
        await Promise.resolve();
        await Promise.resolve();
      }
      now = target;
      await Promise.resolve();
    }
  };
}

for (const [label, shardMod] of [
  ['im-web (TS)', webShardMod],
  ['im-uniapp (JS)', uniShardMod]
]) {
  test(`[${label}] sharded cache packs 200-seqNo shards, dedupes, reads ranges and recent tail`, () => {
    const convKey = '2-9001';
    assert.equal(shardMod.computeShardId(1), 0);
    assert.equal(shardMod.computeShardId(200), 0);
    assert.equal(shardMod.computeShardId(201), 1);
    assert.deepEqual(shardMod.computeShardIdsForRange(195, 205), [0, 1]);

    const msgs = [];
    for (let seq = 1; seq <= 450; seq++) {
      msgs.push({
        id: 10000 + seq,
        localId: `loc-${seq}`,
        convKey,
        seqNo: seq,
        sendTime: 1_700_000_000_000 + seq * 10,
        content: `m-${seq}`
      });
    }
    const grouped = shardMod.groupMessagesByShard(msgs);
    assert.equal(grouped.size, 3); // shard 0 (1..200), shard 1 (201..400), shard 2 (401..450)

    const shards = [];
    for (const [, bucket] of grouped.entries()) {
      shards.push(shardMod.mergeMessagesIntoShard(bucket.convKey, bucket.shardId, undefined, bucket.messages, 1000));
    }
    assert.equal(shards[0].messageCount, 200);
    assert.equal(shards[1].messageCount, 200);
    assert.equal(shards[2].messageCount, 50);

    // Duplicate merge updates status without increasing count
    const updatedShard0 = shardMod.mergeMessagesIntoShard(
      convKey,
      0,
      shards[0],
      [{ id: 10005, localId: 'loc-5', convKey, seqNo: 5, sendTime: 1_700_000_000_050, status: 3 }],
      2000
    );
    assert.equal(updatedShard0.messageCount, 200);
    assert.equal(updatedShard0.messages.find((m) => m.seqNo === 5).status, 3);

    // Cross-shard range query [198..203]
    const page = shardMod.extractRangeFromShards([updatedShard0, shards[1]], 198, 203);
    assert.deepEqual(page.map((m) => m.seqNo), [198, 199, 200, 201, 202, 203]);

    // Recent tail query spanning shard 2 (50 msgs) + tail of shard 1 (10 msgs)
    const recent = shardMod.extractRecentFromShards([updatedShard0, shards[1], shards[2]], 60);
    assert.equal(recent.length, 60);
    assert.equal(recent[0].seqNo, 391);
    assert.equal(recent[59].seqNo, 450);
  });

  test(`[${label}] LRU eviction caps per-conversation and global shards while pinning active tail shard`, () => {
    const shards = [];
    // Conv A has 6 shards (0..5), shard 1 was accessed very recently, shard 5 is newest tail
    for (let s = 0; s < 6; s++) {
      shards.push({
        shardKey: shardMod.buildShardKey('2-100', s),
        convKey: '2-100',
        shardId: s,
        minSeqNo: s * 200 + 1,
        maxSeqNo: (s + 1) * 200,
        messageCount: 200,
        messages: [],
        updatedAt: 1000 + s,
        lastAccessAt: s === 1 ? 9999 : 1000 + s
      });
    }
    // Conv B has 3 shards (0..2)
    for (let s = 0; s < 3; s++) {
      shards.push({
        shardKey: shardMod.buildShardKey('2-200', s),
        convKey: '2-200',
        shardId: s,
        minSeqNo: s * 200 + 1,
        maxSeqNo: (s + 1) * 200,
        messageCount: 200,
        messages: [],
        updatedAt: 500 + s,
        lastAccessAt: 500 + s
      });
    }

    const evicted = shardMod.selectShardsToEvict(shards, { maxShardsPerConv: 3, maxTotalShards: 5 });
    // Conv A must drop 3 coldest non-pinned shards: shard 0 (1000), shard 2 (1002), shard 3 (1003); keeping pinned shard 5 + hot shard 1 + shard 4
    assert.ok(evicted.includes('2-100#0'));
    assert.ok(evicted.includes('2-100#2'));
    assert.ok(evicted.includes('2-100#3'));
    assert.ok(!evicted.includes('2-100#5')); // newest active tail shard MUST be pinned
    assert.ok(!evicted.includes('2-100#1')); // recently accessed warm shard kept
    // Global cap 5 further evicts coldest non-pinned shard from Conv B (2-200#0), keeping 2-200#2 pinned
    assert.ok(evicted.includes('2-200#0'));
    assert.ok(!evicted.includes('2-200#2'));
    assert.equal(shards.length - evicted.length, 5);
  });
}

for (const [label, reorderMod] of [
  ['im-web (TS)', webReorderMod],
  ['im-uniapp (JS)', uniReorderMod]
]) {
  test(`[${label}] coordinator collects out-of-order rate, reorder wait samples, cancelled pulls, and hydrates persisted skipRanges`, async () => {
    const clock = createFakeClock();
    const conv = {
      key: '2-500',
      type: 1,
      targetId: 500,
      minSeqNo: 1,
      maxSeqNo: 100,
      continuousSeqNo: 100,
      maxMessageId: 1000
    };
    const committed = [];
    const reported = [];
    const persistedSkips = [];

    const coord = new reorderMod.MessageReorderCoordinator(
      {
        getConversation: (k) => (k === conv.key ? conv : undefined),
        buildConvKey: (t, id) => `${t}-${id}`,
        onSaveConversation: async () => {},
        onCommitBatch: async (_k, entries) => {
          committed.push(...entries.map((e) => e.message.seqNo));
        },
        onDuplicateMessage: async () => {},
        onMatchLocalSending: async () => false,
        fetchSync: async () => ({
          messages: [],
          skipRanges: [{ start: 104, end: 105 }],
          serverMaxSeqNo: 106,
          hasMore: false,
          confirmed: true
        }),
        fetchTails: async () => ({ privateMaxSeqNos: {}, groupMaxSeqNos: {} }),
        isPrivateConv: (c) => c.type === 0,
        isGroupConv: (c) => c.type === 1,
        metricsPlatform: 'web',
        onReportMetrics: async (batch) => {
          reported.push(batch);
        },
        onSkipRangesUpdated: async (k, ranges) => {
          persistedSkips.push({ k, ranges });
        }
      },
      {
        now: clock.now,
        random: () => 0.5,
        scheduleTimer: clock.scheduleTimer,
        cancelTimer: clock.cancelTimer
      }
    );

    // 1. Arrive 102 out-of-order (starts jitter timer), advance 120ms, then arrive 101 -> auto-cancels gap pull!
    await coord.enqueueMessage(conv.key, { id: 1002, localId: 'l-102', seqNo: 102, sendTime: 1002 });
    await clock.advance(120);
    await coord.enqueueMessage(conv.key, { id: 1001, localId: 'l-101', seqNo: 101, sendTime: 1001 });

    assert.deepEqual(committed, [101, 102]);
    await coord.flushMetrics();
    assert.equal(reported.length, 1);
    assert.equal(reported[0].chatType, 'group');
    assert.equal(reported[0].receivedCount, 2);
    assert.equal(reported[0].outOfOrderCount, 1);
    assert.equal(reported[0].gapPullCancelled, 1);
    assert.deepEqual(reported[0].reorderWaitMsSamples, [120]);

    // 2. Cold-start hydrate persisted skipRanges [103..104] -> arriving 105 immediately skips 103..104 with ZERO HTTP sync!
    coord.hydrateSkipRanges(conv.key, [{ start: 103, end: 104 }]);
    await coord.enqueueMessage(conv.key, { id: 1005, localId: 'l-105', seqNo: 105, sendTime: 1005 });
    assert.deepEqual(committed, [101, 102, 105]);
    assert.equal(conv.continuousSeqNo, 105);
  });
}
