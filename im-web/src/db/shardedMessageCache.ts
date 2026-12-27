import type { ChatMessage, SeqRange } from '@/types';

/** 超大群本地消息分片容量（按 seqNo 连续分桶：每 200 条一个分片，单次读写减少 IndexedDB/SQLite 事务放大） */
export const MESSAGE_SHARD_SIZE = 200;
/** 单会话本地分片上限（25 × 200 = 5,000 条热/温消息，防止超大群无限膨胀撑爆存储配额） */
export const DEFAULT_MAX_SHARDS_PER_CONV = 25;
/** 全局本地分片上限（200 × 200 = 40,000 条） */
export const DEFAULT_MAX_TOTAL_SHARDS = 200;

export interface MessageShardRecord {
  /** 主键：`${convKey}#${shardId}` */
  shardKey: string;
  convKey: string;
  shardId: number;
  minSeqNo: number;
  maxSeqNo: number;
  messageCount: number;
  messages: ChatMessage[];
  updatedAt: number;
  lastAccessAt: number;
}

export interface ConvShardMetaRecord {
  convKey: string;
  /** 持久化服务端确认的合法跳过区间，冷启动免重复 /sync 回源 */
  skipRanges: SeqRange[];
  minCachedSeqNo: number;
  maxCachedSeqNo: number;
  shardCount: number;
  updatedAt: number;
}

export interface ShardPruneOptions {
  maxShardsPerConv?: number;
  maxTotalShards?: number;
}

export function computeShardId(seqNo: number, shardSize = MESSAGE_SHARD_SIZE): number {
  const n = Number(seqNo || 0);
  if (!Number.isFinite(n) || n <= 0) {
    return -1;
  }
  return Math.floor((n - 1) / shardSize);
}

export function buildShardKey(convKey: string, shardId: number): string {
  return `${convKey}#${shardId}`;
}

export function computeShardIdsForRange(minSeqNo: number, maxSeqNo: number, shardSize = MESSAGE_SHARD_SIZE): number[] {
  const lo = Math.max(1, Number(minSeqNo || 1));
  const hi = Number(maxSeqNo || 0);
  if (!Number.isFinite(hi) || hi < lo) {
    return [];
  }
  const startShard = computeShardId(lo, shardSize);
  const endShard = computeShardId(hi, shardSize);
  const ids: number[] = [];
  for (let s = startShard; s <= endShard; s++) {
    ids.push(s);
  }
  return ids;
}

function compareShardMessages(a: ChatMessage, b: ChatMessage): number {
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

/** 将增量消息合并入指定分片（按 seqNo/id/localId 去重并保序） */
export function mergeMessagesIntoShard(
  convKey: string,
  shardId: number,
  existing: MessageShardRecord | undefined,
  incoming: ChatMessage[],
  now = Date.now()
): MessageShardRecord {
  const byKey = new Map<string, ChatMessage>();
  const keyOf = (m: ChatMessage) => {
    if (m.seqNo && Number(m.seqNo) > 0) return `s:${Number(m.seqNo)}`;
    if (m.id && Number(m.id) > 0) return `i:${Number(m.id)}`;
    return `l:${String(m.localId)}`;
  };
  if (existing?.messages?.length) {
    for (const m of existing.messages) {
      byKey.set(keyOf(m), m);
    }
  }
  for (const m of incoming) {
    const k = keyOf(m);
    const prev = byKey.get(k);
    if (!prev) {
      byKey.set(k, m);
    } else {
      byKey.set(k, Object.assign({}, prev, m));
    }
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
    lastAccessAt: Math.max(now, existing?.lastAccessAt || 0)
  };
}

/** 按 (convKey, shardId) 分组，仅纳入具备有效 seqNo 的消息 */
export function groupMessagesByShard(
  messages: ChatMessage[],
  shardSize = MESSAGE_SHARD_SIZE
): Map<string, { convKey: string; shardId: number; messages: ChatMessage[] }> {
  const groups = new Map<string, { convKey: string; shardId: number; messages: ChatMessage[] }>();
  for (const m of messages) {
    const convKey = m?.convKey ? String(m.convKey) : '';
    const shardId = computeShardId(Number(m?.seqNo || 0), shardSize);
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

/** 从已加载分片中提取 [minSeqNo, maxSeqNo] 范围消息（升序） */
export function extractRangeFromShards(
  shards: Array<MessageShardRecord | undefined>,
  minSeqNo: number,
  maxSeqNo: number
): ChatMessage[] {
  const out: ChatMessage[] = [];
  for (const shard of shards) {
    if (!shard?.messages?.length) continue;
    for (const m of shard.messages) {
      const s = Number(m.seqNo || 0);
      if (s >= minSeqNo && s <= maxSeqNo) {
        out.push(m);
      }
    }
  }
  return out.sort(compareShardMessages);
}

/** 从分片列表提取最新 limit 条消息（返回时间/序号升序） */
export function extractRecentFromShards(shards: MessageShardRecord[], limit: number): ChatMessage[] {
  if (!shards.length || limit <= 0) {
    return [];
  }
  const desc = shards.slice().sort((a, b) => b.shardId - a.shardId);
  const collected: ChatMessage[] = [];
  for (const shard of desc) {
    if (!shard.messages?.length) continue;
    for (let i = shard.messages.length - 1; i >= 0; i--) {
      collected.push(shard.messages[i]);
      if (collected.length >= limit) {
        return collected.reverse();
      }
    }
  }
  return collected.reverse();
}

/**
 * 计算需要淘汰的冷分片 key 列表：
 * 1. 每个会话始终固定保留最新活跃分片（最高 shardId），不淘汰当前首屏
 * 2. 超出单会话上限 maxShardsPerConv 时，按 LRU (lastAccessAt) + 最低 shardId 淘汰冷分片
 * 3. 超出全局上限 maxTotalShards 时，跨会话按 LRU 淘汰最冷的非活跃分片
 */
export function selectShardsToEvict(shards: MessageShardRecord[], opts?: ShardPruneOptions): string[] {
  const maxPerConv = opts?.maxShardsPerConv ?? DEFAULT_MAX_SHARDS_PER_CONV;
  const maxTotal = opts?.maxTotalShards ?? DEFAULT_MAX_TOTAL_SHARDS;
  const toEvict = new Set<string>();

  const byConv = new Map<string, MessageShardRecord[]>();
  const pinnedKeys = new Set<string>();
  for (const s of shards) {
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
      // 固定保留每个会话最新分片，确保冷启动首屏命中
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

  const remaining = shards.filter((s) => !toEvict.has(s.shardKey));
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
