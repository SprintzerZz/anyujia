import test from 'node:test';
import assert from 'node:assert/strict';

import * as webReorder from '../src/utils/messageReorder.ts';
import * as uniReorder from '../../im-uniapp/common/messageReorder.js';

function createFakeClock() {
  let currentTime = 10_000;
  let nextId = 1;
  const timers = new Map();

  return {
    now: () => currentTime,
    scheduleTimer: (fn, delayMs) => {
      const id = nextId++;
      timers.set(id, { fn, runAt: currentTime + delayMs, delayMs });
      return id;
    },
    cancelTimer: (id) => {
      timers.delete(id);
    },
    scheduledDelays: () => Array.from(timers.values()).map((t) => t.delayMs),
    pendingCount: () => timers.size,
    async advanceBy(ms) {
      currentTime += ms;
      while (true) {
        const due = Array.from(timers.entries())
          .filter(([, t]) => t.runAt <= currentTime)
          .sort((a, b) => a[1].runAt - b[1].runAt);
        if (!due.length) {
          break;
        }
        const [id, timer] = due[0];
        timers.delete(id);
        timer.fn();
        await flushMicrotasks();
      }
    }
  };
}

async function flushMicrotasks() {
  for (let i = 0; i < 40; i++) {
    await Promise.resolve();
  }
}

function makeMsg(seqNo, extra = {}) {
  return {
    id: 1000 + seqNo,
    localId: `loc-${seqNo}`,
    seqNo,
    content: `msg-${seqNo}`,
    type: 0,
    status: 0,
    sendTime: 1700000000000 + seqNo * 1000,
    ...extra
  };
}

function makeHarness(mod, { convs = [], fetchSync, fetchTails, options = {}, onMatchLocalSending } = {}) {
  const clock = createFakeClock();
  const convMap = new Map(convs.map((c) => [c.key, c]));
  const committedBatches = [];
  const duplicates = [];
  const savedConvs = [];
  const syncCalls = [];
  const tailCalls = [];

  const coordinator = new mod.MessageReorderCoordinator(
    {
      getConversation: (k) => convMap.get(k),
      buildConvKey: (type, targetId) => `${type}-${targetId}`,
      onSaveConversation: async (conv) => {
        savedConvs.push({ key: conv.key, continuousSeqNo: conv.continuousSeqNo, maxSeqNo: conv.maxSeqNo });
      },
      onCommitBatch: async (convKey, entries) => {
        committedBatches.push({
          convKey,
          seqNos: entries.map((e) => e.message.seqNo),
          entries
        });
      },
      onDuplicateMessage: async (convKey, msg) => {
        duplicates.push({ convKey, seqNo: msg.seqNo, id: msg.id });
      },
      onMatchLocalSending: async (convKey, msg) => (onMatchLocalSending ? onMatchLocalSending(convKey, msg) : false),
      fetchSync: async (conv, params) => {
        syncCalls.push({ convKey: conv.key, ...params });
        return fetchSync(conv, params);
      },
      fetchTails: async (friendIds, groupIds) => {
        tailCalls.push({ friendIds, groupIds });
        return fetchTails ? fetchTails(friendIds, groupIds) : { privateMaxSeqNos: {}, groupMaxSeqNos: {} };
      },
      isPrivateConv: (conv) => conv.type === 1,
      isGroupConv: (conv) => conv.type === 2
    },
    {
      now: clock.now,
      random: () => 0.5,
      scheduleTimer: clock.scheduleTimer,
      cancelTimer: clock.cancelTimer,
      ...options
    }
  );

  return { clock, convMap, coordinator, committedBatches, duplicates, savedConvs, syncCalls, tailCalls };
}

for (const [label, mod] of [
  ['im-web (TS)', webReorder],
  ['im-uniapp (JS)', uniReorder]
]) {
  test(`[${label}] out-of-order 102->103->101 buffers and releases contiguously without HTTP pull`, async () => {
    const conv = { key: '1-10', type: 1, targetId: 10, maxMessageId: 1100, minSeqNo: 1, maxSeqNo: 100, continuousSeqNo: 100 };
    const h = makeHarness(mod, { convs: [conv], fetchSync: async () => { throw new Error('should not call'); } });

    await h.coordinator.enqueueMessage('1-10', makeMsg(102));
    assert.equal(conv.continuousSeqNo, 100);
    assert.equal(conv.maxSeqNo, 102);
    assert.equal(conv.maxMessageId, 1100);
    assert.equal(h.coordinator.getBufferSize('1-10'), 1);
    assert.equal(h.committedBatches.length, 0);
    // 300 + 0.5 * (800 - 300) = 550ms jittered wait
    assert.deepEqual(h.clock.scheduledDelays(), [550]);

    await h.coordinator.enqueueMessage('1-10', makeMsg(103));
    assert.equal(conv.continuousSeqNo, 100);
    assert.equal(conv.maxSeqNo, 103);
    assert.equal(h.coordinator.getBufferSize('1-10'), 2);

    // 101 arrives before 550ms timeout -> drains 101, 102, 103 in one ordered batch and cancels timer
    await h.coordinator.enqueueMessage('1-10', makeMsg(101));
    assert.equal(conv.continuousSeqNo, 103);
    assert.equal(conv.maxSeqNo, 103);
    assert.equal(conv.maxMessageId, 1103);
    assert.equal(h.coordinator.getBufferSize('1-10'), 0);
    assert.equal(h.clock.pendingCount(), 0);
    assert.deepEqual(h.committedBatches[0].seqNos, [101, 102, 103]);

    await h.clock.advanceBy(2000);
    assert.equal(h.syncCalls.length, 0);
  });

  test(`[${label}] deduplicates repeated seqNo and handles self-send confirmation + WS echo race`, async () => {
    const conv = { key: '1-10', type: 1, targetId: 10, maxMessageId: 1100, minSeqNo: 1, maxSeqNo: 100, continuousSeqNo: 100 };
    const h = makeHarness(mod, { convs: [conv], fetchSync: async () => ({ messages: [], skipRanges: [], serverMaxSeqNo: 102, hasMore: false, confirmed: true }) });

    // Duplicate seqNo <= continuousSeqNo
    await h.coordinator.enqueueMessage('1-10', makeMsg(100));
    assert.equal(h.committedBatches.length, 0);
    assert.equal(h.duplicates.length, 1);

    // Local send confirmation gets seqNo=102 while 101 is still in flight
    await h.coordinator.enqueueMessage('1-10', makeMsg(102, { selfSend: true }), { alreadyApplied: true, source: 'self' });
    assert.equal(conv.continuousSeqNo, 100);
    assert.equal(conv.maxSeqNo, 102);

    // WS echo for 102 arrives while 102 is buffered -> preserves alreadyApplied = true, no dup
    await h.coordinator.enqueueMessage('1-10', makeMsg(102, { selfSend: true }), { source: 'realtime' });
    assert.equal(h.coordinator.getBufferSize('1-10'), 1);

    // 101 arrives -> commits 101 (alreadyApplied=false) and 102 (alreadyApplied=true) in order
    await h.coordinator.enqueueMessage('1-10', makeMsg(101));
    assert.equal(conv.continuousSeqNo, 102);
    assert.deepEqual(h.committedBatches[0].seqNos, [101, 102]);
    assert.equal(h.committedBatches[0].entries[0].alreadyApplied, false);
    assert.equal(h.committedBatches[0].entries[1].alreadyApplied, true);
  });

  test(`[${label}] baseline sync skips pre-join history (1..5000) and commits visible 5001..5002`, async () => {
    const conv = { key: '2-88', type: 2, targetId: 88, maxMessageId: 0, minSeqNo: 0, maxSeqNo: 0, continuousSeqNo: 0 };
    const h = makeHarness(mod, {
      convs: [conv],
      fetchSync: async (_c, params) => {
        assert.equal(params.includeBaseline, true);
        return {
          messages: [makeMsg(5001), makeMsg(5002)],
          skipRanges: [{ start: 1, end: 5000 }],
          syncStartSeqNo: 5001,
          serverMaxSeqNo: 5002,
          hasMore: false,
          confirmed: true
        };
      }
    });

    await h.coordinator.enqueueMessage('2-88', makeMsg(5002));
    assert.equal(conv.continuousSeqNo, 0);
    await h.clock.advanceBy(600);

    assert.equal(h.syncCalls.length, 1);
    assert.equal(conv.minSeqNo, 5001);
    assert.equal(conv.continuousSeqNo, 5002);
    assert.equal(conv.maxSeqNo, 5002);
    assert.deepEqual(h.committedBatches[0].seqNos, [5001, 5002]);
  });

  test(`[${label}] confirmed skipRange advances gap while unconfirmed empty response triggers exponential backoff`, async () => {
    const conv = { key: '2-99', type: 2, targetId: 99, maxMessageId: 1100, minSeqNo: 1, maxSeqNo: 100, continuousSeqNo: 100 };
    let attempt = 0;
    const h = makeHarness(mod, {
      convs: [conv],
      fetchSync: async () => {
        attempt++;
        if (attempt === 1) {
          // Server could not confirm pending flush -> empty skipRanges + confirmed=false
          return { messages: [], skipRanges: [], serverMaxSeqNo: 102, hasMore: false, confirmed: false };
        }
        if (attempt === 2) {
          throw new Error('rate limited');
        }
        // Attempt 3 confirms 101 is permanently invisible
        return { messages: [makeMsg(102)], skipRanges: [{ start: 101, end: 101 }], serverMaxSeqNo: 102, hasMore: false, confirmed: true };
      }
    });

    await h.coordinator.enqueueMessage('2-99', makeMsg(102));
    await h.clock.advanceBy(550); // attempt 1 runs -> confirmed=false -> retryCount=1 -> backoff 500 + 250 = 750ms
    assert.equal(attempt, 1);
    assert.equal(conv.continuousSeqNo, 100);
    assert.equal(h.coordinator.getStateSnapshot('2-99').retryCount, 1);
    assert.deepEqual(h.clock.scheduledDelays(), [750]);

    await h.clock.advanceBy(750); // attempt 2 throws -> retryCount=2 -> backoff 1000 + 250 = 1250ms
    assert.equal(attempt, 2);
    assert.equal(h.coordinator.getStateSnapshot('2-99').retryCount, 2);
    assert.deepEqual(h.clock.scheduledDelays(), [1250]);

    await h.clock.advanceBy(1250); // attempt 3 confirms skip 101 and releases 102!
    assert.equal(attempt, 3);
    assert.equal(conv.continuousSeqNo, 102);
    assert.equal(h.coordinator.getStateSnapshot('2-99').retryCount, 0);
    assert.deepEqual(h.committedBatches[0].seqNos, [102]);
  });

  test(`[${label}] buffer capacity control caps at maxBufferSize and catches up evicted high seqNos`, async () => {
    const conv = { key: '2-55', type: 2, targetId: 55, maxMessageId: 1000, minSeqNo: 1, maxSeqNo: 0, continuousSeqNo: 0 };
    const h = makeHarness(mod, {
      convs: [conv],
      options: { maxBufferSize: 5 },
      fetchSync: async (_c, params) => {
        const start = params.fromSeqNo || 1;
        const end = Math.min(params.toSeqNo || 10, start + 3);
        const msgs = [];
        for (let s = start; s <= end; s++) {
          msgs.push(makeMsg(s));
        }
        return {
          messages: msgs,
          skipRanges: [],
          syncStartSeqNo: params.includeBaseline ? 1 : undefined,
          serverMaxSeqNo: 10,
          hasMore: end < (params.toSeqNo || 10),
          confirmed: true
        };
      }
    });

    // Push 2..10 (9 out-of-order messages) with maxBufferSize=5
    for (let s = 2; s <= 10; s++) {
      await h.coordinator.enqueueMessage('2-55', makeMsg(s));
    }
    // Buffer strictly capped at 5 lowest seqNos (2..6), highest (7..10) evicted, maxSeqNo preserved as 10
    assert.equal(h.coordinator.getBufferSize('2-55'), 5);
    assert.deepEqual(h.coordinator.getStateSnapshot('2-55').bufferSeqNos, [2, 3, 4, 5, 6]);
    assert.equal(conv.maxSeqNo, 10);
    assert.equal(h.coordinator.getStateSnapshot('2-55').overflowed, true);

    // Overflow scheduled expedited catch-up (delay 0) -> recovers all 1..10 in exact order!
    await h.clock.advanceBy(10);
    await h.clock.advanceBy(1000);
    assert.equal(conv.continuousSeqNo, 10);
    assert.equal(h.coordinator.getBufferSize('2-55'), 0);
    const allCommitted = h.committedBatches.flatMap((b) => b.seqNos);
    assert.deepEqual(allCommitted, [1, 2, 3, 4, 5, 6, 7, 8, 9, 10]);
  });

  test(`[${label}] global pull concurrency limit enforces maxGlobalConcurrentPulls`, async () => {
    const convs = [1, 2, 3, 4, 5].map((id) => ({
      key: `2-${id}`,
      type: 2,
      targetId: id,
      maxMessageId: 1010,
      minSeqNo: 1,
      maxSeqNo: 10,
      continuousSeqNo: 10
    }));

    let inFlight = 0;
    let peakInFlight = 0;
    const resolvers = [];

    const h = makeHarness(mod, {
      convs,
      options: { maxGlobalConcurrentPulls: 2 },
      fetchSync: (conv) =>
        new Promise((resolve) => {
          inFlight++;
          peakInFlight = Math.max(peakInFlight, inFlight);
          resolvers.push(() => {
            inFlight--;
            resolve({
              messages: [makeMsg(11), makeMsg(12)],
              skipRanges: [],
              serverMaxSeqNo: 12,
              hasMore: false,
              confirmed: true
            });
          });
        })
    });

    for (const c of convs) {
      await h.coordinator.enqueueMessage(c.key, makeMsg(12));
    }
    await h.clock.advanceBy(600);
    assert.equal(peakInFlight, 2);
    assert.equal(resolvers.length, 2);

    while (resolvers.length > 0) {
      const done = resolvers.shift();
      done();
      await flushMicrotasks();
    }
    assert.equal(peakInFlight, 2);
    for (const c of convs) {
      assert.equal(c.continuousSeqNo, 12);
    }
  });

  test(`[${label}] offline merge, reconnect recovery, and silent tail validation heal missing tail`, async () => {
    const conv = { key: '1-7', type: 1, targetId: 7, maxMessageId: 1010, minSeqNo: 1, maxSeqNo: 10, continuousSeqNo: 10 };
    const h = makeHarness(mod, {
      convs: [conv],
      fetchTails: async () => ({ privateMaxSeqNos: { '7': 14 }, groupMaxSeqNos: {} }),
      fetchSync: async (_c, params) => {
        const msgs = [];
        for (let s = params.fromSeqNo; s <= (params.toSeqNo || 14); s++) {
          msgs.push(makeMsg(s));
        }
        return { messages: msgs, skipRanges: [], serverMaxSeqNo: 14, hasMore: false, confirmed: true };
      }
    });

    // Offline load brings 11 and 12 cleanly
    await h.coordinator.mergeOfflineBatch('1-7', [makeMsg(12), makeMsg(11), makeMsg(11)]);
    assert.equal(conv.continuousSeqNo, 12);
    assert.deepEqual(h.committedBatches[0].seqNos, [11, 12]);

    // Tail messages 13 & 14 were silently dropped (no 15 arrived) -> reconnect recovery detects serverMax=14 and pulls!
    await h.coordinator.recoverAfterReconnect(['1-7']);
    assert.equal(h.tailCalls.length, 1);
    assert.equal(conv.maxSeqNo, 14);

    // Throttled tail check within 15s is skipped
    await h.coordinator.verifyTails(['1-7'], { force: false });
    assert.equal(h.tailCalls.length, 1);

    await h.clock.advanceBy(600);
    assert.equal(conv.continuousSeqNo, 14);
    assert.deepEqual(h.committedBatches[1].seqNos, [13, 14]);
  });
}
