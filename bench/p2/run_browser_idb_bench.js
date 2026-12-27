async () => {
  const { default: Dexie } = await import('/node_modules/.vite/deps/dexie.js').catch(() => import('dexie'));
  const { default: ImIndexedDB } = await import('/src/db/indexedDb.ts');
  const {
    groupMessagesByShard,
    mergeMessagesIntoShard,
    selectShardsToEvict,
    extractRecentFromShards,
    extractRangeFromShards,
    buildShardKey,
    computeShardIdsForRange,
  } = await import('/src/db/shardedMessageCache.ts');
  const { MessageReorderCoordinator } = await import('/src/utils/messageReorder.ts');

  const percentile = (arr, p) => {
    if (!arr.length) return 0;
    const s = arr.slice().sort((a, b) => a - b);
    return Number(s[Math.min(s.length - 1, Math.floor(s.length * p))].toFixed(3));
  };
  const avg = (arr) => arr.length ? Number((arr.reduce((a, b) => a + b, 0) / arr.length).toFixed(3)) : 0;

  const makeMsg = (convKey, seqNo, baseTs) => ({
    id: 1000000 + seqNo,
    localId: `${convKey}-l-${seqNo}`,
    convKey,
    groupId: 301,
    seqNo,
    sendId: (seqNo % 1000) + 1,
    sendNickName: `u${(seqNo % 1000) + 1}`,
    content: `super-group-indexeddb-benchmark-msg-${seqNo}-${'x'.repeat(96)}`,
    type: 0,
    status: 0,
    sendTime: baseTs + seqNo * 1000,
    selfSend: false,
  });

  const cleanDb = async (name) => {
    await Dexie.delete(name);
  };

  const results = {
    engine: 'Chromium IndexedDB (Dexie v6 + real im-web/src/db/indexedDb.ts)',
    userAgent: navigator.userAgent,
    timestamp: new Date().toISOString(),
  };

  // =========================================================================
  // D1: 50,000-message super-group ingest (500 batches x 100 msgs)
  // Compare P1 Flat (messages table only, 50k rows retained) vs
  //         P2 Sharded (messageShards 200/shard + LRU cap 25 shards = 5k msgs)
  // =========================================================================
  const CONV = 'GROUP-301';
  const TOTAL = 50000;
  const BATCH = 100;
  const baseTs = Date.now() - TOTAL * 1000;

  await cleanDb('im-web-bench-flat');
  await cleanDb('im-web-bench-sharded');

  // --- P1 Flat IndexedDB ---
  const flatDb = new Dexie('im-web-bench-flat');
  flatDb.version(5).stores({
    messages: 'localId,id,[convKey+seqNo+sendTime]',
  });
  await flatDb.open();

  const flatBatchMs = [];
  const tFlat0 = performance.now();
  for (let start = 1; start <= TOTAL; start += BATCH) {
    const batch = [];
    for (let s = start; s < start + BATCH; s++) batch.push(makeMsg(CONV, s, baseTs));
    const bt0 = performance.now();
    await flatDb.table('messages').bulkPut(batch);
    flatBatchMs.push(performance.now() - bt0);
  }
  const flatTotalMs = performance.now() - tFlat0;
  const flatCount = await flatDb.table('messages').count();
  // Measure raw serialized footprint of retained records
  const flatSampleRows = await flatDb.table('messages').limit(1000).toArray();
  const avgRowBytes = flatSampleRows.reduce((acc, r) => acc + JSON.stringify(r).length, 0) / flatSampleRows.length;
  const flatEstimatedPayloadKB = Number(((avgRowBytes * flatCount) / 1024).toFixed(1));

  // --- P2 Sharded IndexedDB (real Dexie v6 messageShards schema + real merge/prune) ---
  const shardedDb = new ImIndexedDB();
  shardedDb.open('bench-sharded');
  const shardTable = shardedDb.db.table('messageShards');

  const shardBatchMs = [];
  let evictedD1 = 0;
  const tShard0 = performance.now();
  for (let start = 1; start <= TOTAL; start += BATCH) {
    const batch = [];
    for (let s = start; s < start + BATCH; s++) batch.push(makeMsg(CONV, s, baseTs));
    const bt0 = performance.now();
    const groups = groupMessagesByShard(batch);
    const keys = Array.from(groups.keys());
    const existing = await shardTable.bulkGet(keys);
    const now = Date.now();
    const toPut = [];
    for (let i = 0; i < keys.length; i++) {
      const b = groups.get(keys[i]);
      toPut.push(mergeMessagesIntoShard(b.convKey, b.shardId, existing[i], b.messages, now));
    }
    await shardTable.bulkPut(toPut);
    if ((start - 1) % 2000 === 0 && start > 5000) {
      evictedD1 += await shardedDb.pruneColdShards({ maxShardsPerConv: 25, maxTotalShards: 200 });
    }
    shardBatchMs.push(performance.now() - bt0);
  }
  evictedD1 += await shardedDb.pruneColdShards({ maxShardsPerConv: 25, maxTotalShards: 200 });
  const shardTotalMs = performance.now() - tShard0;
  const allRetainedShards = await shardTable.toArray();
  const retainedMsgs = allRetainedShards.reduce((a, s) => a + s.messageCount, 0);
  const shardPayloadKB = Number(
    (allRetainedShards.reduce((acc, s) => acc + JSON.stringify(s).length, 0) / 1024).toFixed(1)
  );

  results.D1_supergroup_50k_ingest = {
    total_messages_ingested: TOTAL,
    batch_size: BATCH,
    flat_p1: {
      total_ms: Number(flatTotalMs.toFixed(1)),
      batch_avg_ms: avg(flatBatchMs),
      batch_p50_ms: percentile(flatBatchMs, 0.5),
      batch_p95_ms: percentile(flatBatchMs, 0.95),
      batch_p99_ms: percentile(flatBatchMs, 0.99),
      idb_records_retained: flatCount,
      estimated_payload_kb: flatEstimatedPayloadKB,
    },
    sharded_p2: {
      total_ms: Number(shardTotalMs.toFixed(1)),
      batch_avg_ms: avg(shardBatchMs),
      batch_p50_ms: percentile(shardBatchMs, 0.5),
      batch_p95_ms: percentile(shardBatchMs, 0.95),
      batch_p99_ms: percentile(shardBatchMs, 0.99),
      idb_records_retained: allRetainedShards.length,
      messages_retained: retainedMsgs,
      cold_shards_evicted: evictedD1,
      payload_kb: shardPayloadKB,
    },
    write_time_change_pct: Number((((shardTotalMs - flatTotalMs) / flatTotalMs) * 100).toFixed(2)),
    idb_record_reduction_pct: Number((((flatCount - allRetainedShards.length) / flatCount) * 100).toFixed(2)),
    payload_storage_reduction_pct: Number((((flatEstimatedPayloadKB - shardPayloadKB) / flatEstimatedPayloadKB) * 100).toFixed(2)),
  };

  // =========================================================================
  // D2: Cold-start tail 30-message read (100 iterations each)
  // =========================================================================
  const flatTailMs = [];
  let flatTailSampleLen = 0;
  for (let i = 0; i < 100; i++) {
    const t0 = performance.now();
    const rows = await flatDb
      .table('messages')
      .where('[convKey+seqNo+sendTime]')
      .between([CONV, Dexie.minKey, 0], [CONV, Dexie.maxKey, Infinity], true, true)
      .reverse()
      .limit(30)
      .toArray();
    rows.reverse();
    flatTailMs.push(performance.now() - t0);
    flatTailSampleLen = rows.length;
  }

  const shardTailMs = [];
  let shardTailSampleLen = 0;
  for (let i = 0; i < 100; i++) {
    const t0 = performance.now();
    const rows = await shardedDb.findRecentMessagesByConvKey(CONV, 30);
    shardTailMs.push(performance.now() - t0);
    shardTailSampleLen = rows.length;
    // Allow fire-and-forget lastAccessAt touch to settle like real user session cold-starts
    await new Promise((r) => setTimeout(r, 8));
  }

  results.D2_cold_start_tail30 = {
    iterations: 100,
    flat_p1: {
      rows_returned: flatTailSampleLen,
      avg_ms: avg(flatTailMs),
      p50_ms: percentile(flatTailMs, 0.5),
      p95_ms: percentile(flatTailMs, 0.95),
      p99_ms: percentile(flatTailMs, 0.99),
    },
    sharded_p2: {
      rows_returned: shardTailSampleLen,
      avg_ms: avg(shardTailMs),
      p50_ms: percentile(shardTailMs, 0.5),
      p95_ms: percentile(shardTailMs, 0.95),
      p99_ms: percentile(shardTailMs, 0.99),
    },
    avg_latency_change_pct: Number((((avg(shardTailMs) - avg(flatTailMs)) / avg(flatTailMs)) * 100).toFixed(2)),
  };

  // =========================================================================
  // D3: Cross-shard 20-page scrollback pagination (50 msgs/page x 5 rounds = 100 reads)
  // =========================================================================
  const flatPageMs = [];
  const shardPageMs = [];
  for (let round = 0; round < 5; round++) {
    for (let p = 0; p < 20; p++) {
      const hi = TOTAL - p * 50;
      const lo = hi - 49;
      const t0 = performance.now();
      await flatDb
        .table('messages')
        .where('[convKey+seqNo+sendTime]')
        .between([CONV, lo, 0], [CONV, hi, Infinity], true, true)
        .toArray();
      flatPageMs.push(performance.now() - t0);

      const t1 = performance.now();
      await shardedDb.findPageMessage(CONV, lo, hi);
      shardPageMs.push(performance.now() - t1);
    }
  }

  results.D3_scrollback_pagination = {
    pages_per_round: 20,
    rounds: 5,
    flat_p1: {
      avg_ms: avg(flatPageMs),
      p50_ms: percentile(flatPageMs, 0.5),
      p95_ms: percentile(flatPageMs, 0.95),
      p99_ms: percentile(flatPageMs, 0.99),
    },
    sharded_p2: {
      avg_ms: avg(shardPageMs),
      p50_ms: percentile(shardPageMs, 0.5),
      p95_ms: percentile(shardPageMs, 0.95),
      p99_ms: percentile(shardPageMs, 0.99),
    },
    avg_latency_change_pct: Number((((avg(shardPageMs) - avg(flatPageMs)) / avg(flatPageMs)) * 100).toFixed(2)),
  };

  // =========================================================================
  // D4: Cold-start persisted skipRanges hydration (real ImIndexedDB + real MessageReorderCoordinator)
  // =========================================================================
  const skipConv = 'GROUP-999';
  const confirmedSkips = [
    { start: 1001, end: 1005 },
    { start: 1008, end: 1015 },
  ];
  await shardedDb.saveConvSkipRanges(skipConv, confirmedSkips);
  // True cold-start: close and reopen IndexedDB!
  shardedDb.close();
  shardedDb.open('bench-sharded');
  const hydratedSkips = await shardedDb.loadConvSkipRanges(skipConv);

  const runColdStartProbe = async (withHydration) => {
    let syncCalls = 0;
    const committed = [];
    const conv = {
      key: skipConv,
      type: 'GROUP',
      targetId: 999,
      minSeqNo: 1,
      maxSeqNo: 1007,
      continuousSeqNo: 1007,
      maxMessageId: 5000,
    };
    const coord = new MessageReorderCoordinator({
      getConversation: () => conv,
      buildConvKey: (t, id) => `${t}-${id}`,
      onSaveConversation: async () => {},
      onCommitBatch: async (_k, entries) => {
        for (const e of entries) committed.push(e.message.seqNo);
      },
      onDuplicateMessage: async () => {},
      onMatchLocalSending: async () => false,
      fetchSync: async () => {
        syncCalls++;
        return {
          messages: [],
          skipRanges: confirmedSkips,
          serverMaxSeqNo: 1016,
          hasMore: false,
          confirmed: true,
        };
      },
      fetchTails: async () => ({}),
      isPrivateConv: () => false,
      isGroupConv: () => true,
      waitMinMs: 25,
      waitMaxMs: 35,
    });
    if (withHydration) {
      coord.hydrateSkipRanges(skipConv, hydratedSkips);
    }
    await coord.enqueueMessage(skipConv, makeMsg(skipConv, 1016, baseTs), { source: 'realtime' });
    // Wait > 800ms (real P1 300-800ms jitter window) so unhydrated P1 fires real /sync while hydrated P2 commits at 0ms
    await new Promise((r) => setTimeout(r, 950));
    coord.clearAll();
    return { syncCalls, continuousSeqNo: conv.continuousSeqNo, committed };
  };

  const p1Cold = await runColdStartProbe(false);
  const p2Cold = await runColdStartProbe(true);
  results.D4_cold_start_skip_hydration = {
    persisted_skip_ranges: hydratedSkips,
    p1_without_hydration: p1Cold,
    p2_with_hydration: p2Cold,
    redundant_sync_reduction_pct: p1Cold.syncCalls > 0
      ? Number((((p1Cold.syncCalls - p2Cold.syncCalls) / p1Cold.syncCalls) * 100).toFixed(1))
      : 0,
  };

  // =========================================================================
  // D5: 50 super-groups x 1,500 msgs = 400 shards -> Global LRU cap <= 200
  // =========================================================================
  await shardedDb.db.table('messageShards').clear();
  const groupShards = [];
  const tNow = Date.now();
  for (let g = 1; g <= 50; g++) {
    const ck = `GROUP-${8000 + g}`;
    for (let sid = 0; sid < 8; sid++) {
      const msgs = [];
      const count = sid === 7 ? 100 : 200;
      for (let j = 1; j <= count; j++) {
        msgs.push(makeMsg(ck, sid * 200 + j, baseTs));
      }
      groupShards.push({
        shardKey: buildShardKey(ck, sid),
        convKey: ck,
        shardId: sid,
        minSeqNo: sid * 200 + 1,
        maxSeqNo: sid * 200 + count,
        messageCount: count,
        messages: msgs,
        updatedAt: tNow - (50 - g) * 1000 - (7 - sid) * 5000,
        lastAccessAt: tNow - (50 - g) * 1000 - (7 - sid) * 5000,
      });
    }
  }
  await shardedDb.db.table('messageShards').bulkPut(groupShards);
  const beforeCount = await shardedDb.db.table('messageShards').count();
  const tPrune0 = performance.now();
  const evictedD5 = await shardedDb.pruneColdShards({ maxShardsPerConv: 25, maxTotalShards: 200 });
  const pruneMs = performance.now() - tPrune0;
  const afterShards = await shardedDb.db.table('messageShards').toArray();
  const pinnedPresent = new Set(afterShards.filter((s) => s.shardId === 7).map((s) => s.convKey)).size;

  results.D5_global_lru_50_groups = {
    groups: 50,
    shards_before: beforeCount,
    shards_evicted: evictedD5,
    shards_after: afterShards.length,
    global_cap: 200,
    cap_respected: afterShards.length <= 200,
    active_tail_shards_pinned: pinnedPresent,
    active_tail_pin_rate: Number((pinnedPresent / 50).toFixed(4)),
    prune_ms: Number(pruneMs.toFixed(2)),
  };

  // Cleanup benchmark IndexedDB databases
  flatDb.close();
  shardedDb.close();
  await cleanDb('im-web-bench-flat');
  await cleanDb('im-web-bench-sharded');

  return results;
}
