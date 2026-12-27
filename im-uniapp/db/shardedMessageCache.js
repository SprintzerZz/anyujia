/** 超大群本地消息分片容量（按 seqNo 连续分桶：每 200 条一个分片） */
export const MESSAGE_SHARD_SIZE = 200;
/** 单会话本地分片上限（25 × 200 = 5,000 条热/温消息） */
export const DEFAULT_MAX_SHARDS_PER_CONV = 25;
/** 全局本地分片上限（200 × 200 = 40,000 条） */
export const DEFAULT_MAX_TOTAL_SHARDS = 200;

export function computeShardId(seqNo, shardSize = MESSAGE_SHARD_SIZE) {
	const n = Number(seqNo || 0);
	if (!Number.isFinite(n) || n <= 0) {
		return -1;
	}
	return Math.floor((n - 1) / shardSize);
}

export function buildShardKey(convKey, shardId) {
	return `${convKey}#${shardId}`;
}

export function computeShardIdsForRange(minSeqNo, maxSeqNo, shardSize = MESSAGE_SHARD_SIZE) {
	const lo = Math.max(1, Number(minSeqNo || 1));
	const hi = Number(maxSeqNo || 0);
	if (!Number.isFinite(hi) || hi < lo) {
		return [];
	}
	const startShard = computeShardId(lo, shardSize);
	const endShard = computeShardId(hi, shardSize);
	const ids = [];
	for (let s = startShard; s <= endShard; s++) {
		ids.push(s);
	}
	return ids;
}

function compareShardMessages(a, b) {
	const seqA = Number(a.seqNo || 0);
	const seqB = Number(b.seqNo || 0);
	if (seqA !== seqB) {
		return seqA - seqB;
	}
	const timeA = Number(a.sendTime || 0);
	const timeB = Number(b.sendTime || 0);
	if (timeA !== timeB) {
		return timeA - timeB;
	}
	return Number(a.id || 0) - Number(b.id || 0);
}

export function mergeMessagesIntoShard(convKey, shardId, existing, incoming, now = Date.now()) {
	const byKey = new Map();
	const keyOf = (m) => {
		if (m.seqNo && Number(m.seqNo) > 0) return `s:${Number(m.seqNo)}`;
		if (m.id && Number(m.id) > 0) return `i:${Number(m.id)}`;
		return `l:${String(m.localId)}`;
	};
	if (existing && existing.messages && existing.messages.length) {
		for (const m of existing.messages) {
			byKey.set(keyOf(m), m);
		}
	}
	for (const m of incoming) {
		const k = keyOf(m);
		const prev = byKey.get(k);
		byKey.set(k, prev ? Object.assign({}, prev, m) : m);
	}
	const merged = Array.from(byKey.values()).sort(compareShardMessages);
	let minSeq = merged.length ? Number(merged[0].seqNo || 0) : 0;
	let maxSeq = merged.length ? Number(merged[merged.length - 1].seqNo || 0) : 0;
	for (const m of merged) {
		const s = Number(m.seqNo || 0);
		if (s > 0) {
			if (minSeq === 0 || s < minSeq) minSeq = s;
			if (s > maxSeq) maxSeq = s;
		}
	}
	return {
		shardKey: buildShardKey(convKey, shardId),
		convKey,
		shardId,
		minSeqNo: minSeq,
		maxSeqNo: maxSeq,
		messageCount: merged.length,
		messages: merged,
		updatedAt: now,
		lastAccessAt: Math.max(now, (existing && existing.lastAccessAt) || 0)
	};
}

export function groupMessagesByShard(messages, shardSize = MESSAGE_SHARD_SIZE) {
	const groups = new Map();
	for (const m of messages || []) {
		const convKey = m && m.convKey ? String(m.convKey) : '';
		const shardId = computeShardId(Number((m && m.seqNo) || 0), shardSize);
		if (!convKey || shardId < 0) {
			continue;
		}
		const shardKey = buildShardKey(convKey, shardId);
		let bucket = groups.get(shardKey);
		if (!bucket) {
			bucket = { convKey, shardId, messages: [] };
			groups.set(shardKey, bucket);
		}
		bucket.messages.push(m);
	}
	return groups;
}

export function extractRangeFromShards(shards, minSeqNo, maxSeqNo) {
	const out = [];
	for (const shard of shards || []) {
		if (!shard || !shard.messages || !shard.messages.length) continue;
		for (const m of shard.messages) {
			const s = Number(m.seqNo || 0);
			if (s >= minSeqNo && s <= maxSeqNo) {
				out.push(m);
			}
		}
	}
	return out.sort(compareShardMessages);
}

export function extractRecentFromShards(shards, limit) {
	if (!shards || !shards.length || limit <= 0) {
		return [];
	}
	const desc = shards.slice().sort((a, b) => b.shardId - a.shardId);
	const collected = [];
	for (const shard of desc) {
		if (!shard.messages || !shard.messages.length) continue;
		for (let i = shard.messages.length - 1; i >= 0; i--) {
			collected.push(shard.messages[i]);
			if (collected.length >= limit) {
				return collected.reverse();
			}
		}
	}
	return collected.reverse();
}

export function selectShardsToEvict(shards, opts) {
	const maxPerConv = (opts && opts.maxShardsPerConv) || DEFAULT_MAX_SHARDS_PER_CONV;
	const maxTotal = (opts && opts.maxTotalShards) || DEFAULT_MAX_TOTAL_SHARDS;
	const toEvict = new Set();

	const byConv = new Map();
	const pinnedKeys = new Set();
	for (const s of shards || []) {
		let list = byConv.get(s.convKey);
		if (!list) {
			list = [];
			byConv.set(s.convKey, list);
		}
		list.push(s);
	}

	for (const list of byConv.values()) {
		list.sort((a, b) => b.shardId - a.shardId);
		if (list.length > 0) {
			pinnedKeys.add(list[0].shardKey);
		}
		if (list.length > maxPerConv) {
			const candidates = list
				.slice(1)
				.sort((a, b) => (a.lastAccessAt !== b.lastAccessAt ? a.lastAccessAt - b.lastAccessAt : a.shardId - b.shardId));
			const excess = list.length - maxPerConv;
			for (let i = 0; i < excess && i < candidates.length; i++) {
				toEvict.add(candidates[i].shardKey);
			}
		}
	}

	const remaining = (shards || []).filter((s) => !toEvict.has(s.shardKey));
	if (remaining.length > maxTotal) {
		const excess = remaining.length - maxTotal;
		const globalCandidates = remaining
			.filter((s) => !pinnedKeys.has(s.shardKey))
			.sort((a, b) => (a.lastAccessAt !== b.lastAccessAt ? a.lastAccessAt - b.lastAccessAt : a.shardId - b.shardId));
		for (let i = 0; i < excess && i < globalCandidates.length; i++) {
			toEvict.add(globalCandidates[i].shardKey);
		}
	}

	return Array.from(toEvict);
}
