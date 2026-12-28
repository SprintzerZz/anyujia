import type { ChatMessage, Conversation, MessageSyncResult, MessageTailResult, SeqRange } from '@/types';

export type MessageSource = 'realtime' | 'offline' | 'sync' | 'self';

export interface BufferedMessageEntry {
  message: ChatMessage;
  alreadyApplied: boolean;
  source: MessageSource;
  /** 进入乱序缓冲区时的时间戳（仅乱序暂存消息用于统计重排等待耗时） */
  bufferedAt?: number;
}

export interface ReorderMetricsBatch {
  platform: 'web' | 'uniapp' | 'app' | 'h5' | 'mp' | 'other';
  chatType: 'private' | 'group';
  receivedCount: number;
  outOfOrderCount: number;
  gapPullTriggered: number;
  gapPullCancelled: number;
  stormEvents: number;
  bufferOverflows: number;
  reorderWaitMsSamples: number[];
}

export interface CommittedMessageEntry {
  message: ChatMessage;
  alreadyApplied: boolean;
  source: MessageSource;
}

export interface SyncRequestParams {
  fromSeqNo?: number;
  toSeqNo?: number;
  limit: number;
  includeBaseline: boolean;
}

export interface ReorderOptions {
  /** 乱序等待最小抖动时间(ms) */
  minGapWaitMs: number;
  /** 乱序等待最大抖动时间(ms) */
  maxGapWaitMs: number;
  /** 补拉失败/未确认指数退避基准时间(ms) */
  baseBackoffMs: number;
  /** 补拉指数退避上限(ms) */
  maxBackoffMs: number;
  /** 指数退避随机抖动幅度(ms) */
  backoffJitterMs: number;
  /** 连续失败/未确认最大自动重试次数 */
  maxRetryCount: number;
  /** 单会话乱序缓冲区容量上限 */
  maxBufferSize: number;
  /** 客户端全局并发补拉上限 */
  maxGlobalConcurrentPulls: number;
  /** 同一会话两次独立补拉最小间隔(ms) */
  minPullIntervalMs: number;
  /** 单次补拉最多连续翻页次数 */
  maxPagesPerSync: number;
  /** 单会话尾部校验最小间隔(ms) */
  tailCheckMinIntervalMs: number;
  /** 可注入时间函数（便于单测） */
  now: () => number;
  /** 可注入随机函数 [0, 1)（便于单测） */
  random: () => number;
  /** 可注入定时器（便于单测） */
  scheduleTimer: (fn: () => void, delayMs: number) => ReturnType<typeof setTimeout>;
  cancelTimer: (handle: ReturnType<typeof setTimeout>) => void;
}

export interface ReorderAdapters {
  getConversation: (convKey: string) => Conversation | undefined;
  buildConvKey: (type: number, targetId: number) => string;
  onSaveConversation: (conv: Conversation) => Promise<void>;
  onCommitBatch: (convKey: string, entries: CommittedMessageEntry[]) => Promise<void>;
  onDuplicateMessage: (convKey: string, message: ChatMessage) => Promise<void>;
  onMatchLocalSending: (convKey: string, message: ChatMessage) => Promise<boolean>;
  fetchSync: (conv: Conversation, params: SyncRequestParams) => Promise<MessageSyncResult<ChatMessage>>;
  fetchTails: (friendIds: number[], groupIds: number[]) => Promise<MessageTailResult>;
  isPrivateConv: (conv: Conversation) => boolean;
  isGroupConv: (conv: Conversation) => boolean;
  /** 可选：上报客户端保序遥测指标至 Prometheus 采集接口 */
  onReportMetrics?: (batch: ReorderMetricsBatch) => Promise<void> | void;
  /** 可选：客户端平台标识（web | uniapp | app | h5 | mp） */
  metricsPlatform?: 'web' | 'uniapp' | 'app' | 'h5' | 'mp' | 'other';
  /** 可选：持久化服务端确认的合法跳过区间，减少冷启动回源补拉 */
  onSkipRangesUpdated?: (convKey: string, skipRanges: SeqRange[]) => Promise<void> | void;
}

interface ConvRuntimeState {
  buffer: Map<number, BufferedMessageEntry>;
  skipRanges: SeqRange[];
  tailPromise: Promise<void>;
  gapTimer: ReturnType<typeof setTimeout> | null;
  retryCount: number;
  inFlight: boolean;
  pendingPull: boolean;
  pendingTargetSeqNo: number;
  lastPullTime: number;
  lastTailCheckTime: number;
  baselineSynced: boolean;
  overflowed: boolean;
}

export const DEFAULT_REORDER_OPTIONS: ReorderOptions = {
  minGapWaitMs: 300,
  maxGapWaitMs: 800,
  baseBackoffMs: 500,
  maxBackoffMs: 15000,
  backoffJitterMs: 500,
  maxRetryCount: 6,
  maxBufferSize: 100,
  maxGlobalConcurrentPulls: 3,
  minPullIntervalMs: 300,
  maxPagesPerSync: 10,
  tailCheckMinIntervalMs: 15000,
  now: () => Date.now(),
  random: () => Math.random(),
  scheduleTimer: (fn, delayMs) => setTimeout(fn, delayMs),
  cancelTimer: (handle) => clearTimeout(handle)
};

/** 归一化会话连续序号字段，兼容老版本本地数据 */
export function normalizeContinuousSeqNo(conv: Conversation): number {
  const maxSeq = Number(conv.maxSeqNo || 0);
  if (conv.continuousSeqNo == null || Number.isNaN(Number(conv.continuousSeqNo))) {
    conv.continuousSeqNo = maxSeq;
  } else {
    conv.continuousSeqNo = Math.max(0, Number(conv.continuousSeqNo));
  }
  conv.maxSeqNo = Math.max(maxSeq, conv.continuousSeqNo);
  return conv.continuousSeqNo;
}

/** 合并并裁剪确认跳过区间（闭区间 [start, end]） */
export function mergeSkipRanges(existing: SeqRange[], incoming: SeqRange[] | undefined, minSeqNo = 1): SeqRange[] {
  const all: SeqRange[] = [];
  const collect = (list?: SeqRange[]) => {
    if (!list?.length) return;
    for (const r of list) {
      if (!r) continue;
      const start = Math.max(minSeqNo, Number(r.start));
      const end = Number(r.end);
      if (Number.isFinite(start) && Number.isFinite(end) && start <= end) {
        all.push({ start, end });
      }
    }
  };
  collect(existing);
  collect(incoming);
  if (!all.length) {
    return [];
  }
  all.sort((a, b) => (a.start !== b.start ? a.start - b.start : a.end - b.end));
  const merged: SeqRange[] = [all[0]];
  for (let i = 1; i < all.length; i++) {
    const prev = merged[merged.length - 1];
    const curr = all[i];
    if (curr.start <= prev.end + 1) {
      prev.end = Math.max(prev.end, curr.end);
    } else {
      merged.push(curr);
    }
  }
  return merged;
}

/** 查找包含指定 seqNo 的确认跳过区间 */
export function findSkipRange(ranges: SeqRange[], seqNo: number): SeqRange | undefined {
  for (const r of ranges) {
    if (seqNo < r.start) {
      return undefined;
    }
    if (seqNo >= r.start && seqNo <= r.end) {
      return r;
    }
  }
  return undefined;
}

/** 消息统一排序比较器：按 seqNo 升序，同 seqNo 按 sendTime / id 升序 */
export function compareMessages(a: ChatMessage, b: ChatMessage): number {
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

/** 对批量消息按 seqNo / id / localId 去重并升序排列 */
export function dedupeAndSortMessages(messages: ChatMessage[]): ChatMessage[] {
  if (!messages?.length) {
    return [];
  }
  const byKey = new Map<string, ChatMessage>();
  const keyOf = (m: ChatMessage): string => {
    if (m.seqNo && Number(m.seqNo) > 0) {
      return `seq:${Number(m.seqNo)}`;
    }
    if (m.id && Number(m.id) > 0) {
      return `id:${Number(m.id)}`;
    }
    return `loc:${String(m.localId)}`;
  };
  for (const m of messages) {
    const key = keyOf(m);
    const existing = byKey.get(key);
    if (!existing) {
      byKey.set(key, m);
    } else {
      // 保留状态更完整的副本（例如带 id / 更高状态）
      const existingId = Number(existing.id || 0);
      const nextId = Number(m.id || 0);
      const existingStatus = Number(existing.status ?? -10);
      const nextStatus = Number(m.status ?? -10);
      if (nextId > existingId || nextStatus > existingStatus) {
        byKey.set(key, Object.assign({}, existing, m));
      }
    }
  }
  return Array.from(byKey.values()).sort(compareMessages);
}

/**
 * 会话级消息保序协调器：
 * - 维护 continuousSeqNo 与每会话独立乱序缓冲区 Map
 * - 串行化单会话异步操作，防止并发乱序推进
 * - 超时随机抖动补拉、失败指数退避、全局并发与单会话单飞限流
 * - 缓冲区容量上限控制与溢出加速追赶
 * - 合法缺口 skipRanges / 有效同步起点 syncStartSeqNo 确认
 * - 断线恢复与批量尾部序号校验
 */
export class MessageReorderCoordinator {
  private readonly adapters: ReorderAdapters;
  private readonly options: ReorderOptions;
  private readonly states = new Map<string, ConvRuntimeState>();
  private activeGlobalPulls = 0;
  private readonly globalWaitQueue: Array<() => void> = [];
  private disposed = false;
  private readonly metricsBuckets: Record<'private' | 'group', ReorderMetricsBatch> = {
    private: this.createEmptyMetricsBucket('private'),
    group: this.createEmptyMetricsBucket('group')
  };
  private lastMetricsFlushAt = 0;

  constructor(adapters: ReorderAdapters, options?: Partial<ReorderOptions>) {
    this.adapters = adapters;
    this.options = { ...DEFAULT_REORDER_OPTIONS, ...(options || {}) };
    this.lastMetricsFlushAt = this.options.now();
  }

  private createEmptyMetricsBucket(chatType: 'private' | 'group'): ReorderMetricsBatch {
    return {
      platform: this.adapters?.metricsPlatform ?? 'web',
      chatType,
      receivedCount: 0,
      outOfOrderCount: 0,
      gapPullTriggered: 0,
      gapPullCancelled: 0,
      stormEvents: 0,
      bufferOverflows: 0,
      reorderWaitMsSamples: []
    };
  }

  private metricsBucketFor(conv?: Conversation): ReorderMetricsBatch {
    const chatType: 'private' | 'group' = conv && this.adapters.isPrivateConv(conv) ? 'private' : 'group';
    const bucket = this.metricsBuckets[chatType];
    bucket.platform = this.adapters.metricsPlatform ?? 'web';
    return bucket;
  }

  private maybeFlushMetrics(): void {
    if (!this.adapters.onReportMetrics || this.disposed) {
      return;
    }
    const now = this.options.now();
    const totalEvents =
      this.metricsBuckets.private.receivedCount +
      this.metricsBuckets.group.receivedCount +
      this.metricsBuckets.private.gapPullTriggered +
      this.metricsBuckets.group.gapPullTriggered +
      this.metricsBuckets.private.stormEvents +
      this.metricsBuckets.group.stormEvents;
    const sampleCount =
      this.metricsBuckets.private.reorderWaitMsSamples.length +
      this.metricsBuckets.group.reorderWaitMsSamples.length;
    if (totalEvents === 0) {
      return;
    }
    if (now - this.lastMetricsFlushAt >= 30_000 || sampleCount >= 100 || totalEvents >= 200) {
      void this.flushMetrics();
    }
  }

  private getOrCreateState(convKey: string): ConvRuntimeState {
    let state = this.states.get(convKey);
    if (!state) {
      state = {
        buffer: new Map<number, BufferedMessageEntry>(),
        skipRanges: [],
        tailPromise: Promise.resolve(),
        gapTimer: null,
        retryCount: 0,
        inFlight: false,
        pendingPull: false,
        pendingTargetSeqNo: 0,
        lastPullTime: 0,
        lastTailCheckTime: 0,
        baselineSynced: false,
        overflowed: false
      };
      this.states.set(convKey, state);
    }
    return state;
  }

  /** 按会话串行执行异步操作，避免实时推送、本地发送确认、补拉回写互相踩踏状态 */
  private runSerial(convKey: string, task: () => Promise<void>): Promise<void> {
    const state = this.getOrCreateState(convKey);
    const next = state.tailPromise.then(() => {
      if (this.disposed) {
        return;
      }
      return task();
    });
    state.tailPromise = next.catch(() => {
      // 保持队列不断链，错误交给调用方感知
    });
    return next;
  }

  private clearGapTimer(state: ConvRuntimeState): void {
    if (state.gapTimer != null) {
      this.options.cancelTimer(state.gapTimer);
      state.gapTimer = null;
    }
  }

  private computeGapWaitMs(): number {
    const span = Math.max(0, this.options.maxGapWaitMs - this.options.minGapWaitMs);
    return Math.round(this.options.minGapWaitMs + this.options.random() * span);
  }

  private computeBackoffMs(retryCount: number): number {
    const exp = this.options.baseBackoffMs * Math.pow(2, Math.max(0, retryCount - 1));
    const capped = Math.min(this.options.maxBackoffMs, exp);
    const jitter = this.options.random() * this.options.backoffJitterMs;
    return Math.round(capped + jitter);
  }

  private scheduleGapPull(convKey: string, delayMs?: number, targetSeqNo = 0): void {
    if (this.disposed) return;
    const state = this.getOrCreateState(convKey);
    if (targetSeqNo > state.pendingTargetSeqNo) {
      state.pendingTargetSeqNo = targetSeqNo;
    }
    if (state.inFlight) {
      state.pendingPull = true;
      return;
    }
    const effectiveDelay = delayMs != null ? Math.max(0, delayMs) : this.computeGapWaitMs();
    if (state.gapTimer != null) {
      // 已有定时器且本次并非要求更早执行时保留原计划，避免高频乱序消息不断重置定时器导致饿死
      if (delayMs == null) {
        return;
      }
      this.clearGapTimer(state);
    }
    state.gapTimer = this.options.scheduleTimer(() => {
      state.gapTimer = null;
      void this.executeGapPull(convKey);
    }, effectiveDelay);
  }

  private acquireGlobalSlot(conv?: Conversation): Promise<void> {
    if (this.activeGlobalPulls < this.options.maxGlobalConcurrentPulls) {
      this.activeGlobalPulls++;
      return Promise.resolve();
    }
    this.metricsBucketFor(conv).stormEvents++;
    return new Promise<void>((resolve) => {
      this.globalWaitQueue.push(() => {
        this.activeGlobalPulls++;
        resolve();
      });
    });
  }

  private releaseGlobalSlot(): void {
    this.activeGlobalPulls = Math.max(0, this.activeGlobalPulls - 1);
    const next = this.globalWaitQueue.shift();
    if (next) {
      next();
    }
  }

  /** 将消息放入乱序缓冲区并强制执行容量上限控制（超限时淘汰高序号并触发加速追赶） */
  private putIntoBuffer(
    conv: Conversation,
    state: ConvRuntimeState,
    entry: BufferedMessageEntry,
    skipEvict = false
  ): boolean {
    const seqNo = Number(entry.message.seqNo);
    const existing = state.buffer.get(seqNo);
    if (existing) {
      // 若已有本地确认条目，保留 alreadyApplied = true，同时合并较新的服务端字段
      const mergedMsg = Object.assign({}, existing.message, entry.message);
      state.buffer.set(seqNo, {
        message: mergedMsg,
        alreadyApplied: existing.alreadyApplied || entry.alreadyApplied,
        source: existing.alreadyApplied ? existing.source : entry.source
      });
      return false;
    }
    state.buffer.set(seqNo, entry);
    conv.maxSeqNo = Math.max(Number(conv.maxSeqNo || 0), seqNo);

    if (skipEvict || state.buffer.size <= this.options.maxBufferSize) {
      return false;
    }
    return this.trimBufferToCapacity(state);
  }

  /** 将缓冲区裁剪至容量上限，优先保留靠近 expectedSeqNo 的低序号 */
  private trimBufferToCapacity(state: ConvRuntimeState): boolean {
    if (state.buffer.size <= this.options.maxBufferSize) {
      return false;
    }
    const sortedSeqs = Array.from(state.buffer.keys()).sort((a, b) => a - b);
    while (state.buffer.size > this.options.maxBufferSize && sortedSeqs.length > 0) {
      const highestSeq = sortedSeqs.pop()!;
      state.buffer.delete(highestSeq);
    }
    state.overflowed = true;
    return true;
  }

  /** 从 continuousSeqNo + 1 起连续释放缓冲区与确认跳过区间 */
  private async drainContinuous(convKey: string, conv: Conversation, state: ConvRuntimeState): Promise<boolean> {
    const startContinuous = normalizeContinuousSeqNo(conv);
    const committed: CommittedMessageEntry[] = [];
    let advanced = false;

    while (true) {
      const expected = Number(conv.continuousSeqNo || 0) + 1;
      const skipRange = findSkipRange(state.skipRanges, expected);
      if (skipRange) {
        conv.continuousSeqNo = skipRange.end;
        conv.maxSeqNo = Math.max(Number(conv.maxSeqNo || 0), skipRange.end);
        // 清理已越过的跳过区间和旧缓存条目
        for (const key of Array.from(state.buffer.keys())) {
          if (key <= skipRange.end) {
            state.buffer.delete(key);
          }
        }
        state.skipRanges = mergeSkipRanges(state.skipRanges, undefined, skipRange.end + 1);
        advanced = true;
        continue;
      }
      const entry = state.buffer.get(expected);
      if (!entry) {
        break;
      }
      state.buffer.delete(expected);
      if (entry.bufferedAt != null) {
        const waitMs = Math.max(0, this.options.now() - entry.bufferedAt);
        const samples = this.metricsBucketFor(conv).reorderWaitMsSamples;
        if (samples.length < 200) {
          samples.push(waitMs);
        }
      }
      conv.continuousSeqNo = expected;
      conv.maxSeqNo = Math.max(Number(conv.maxSeqNo || 0), expected);
      if (entry.message.id && Number(entry.message.id) > 0) {
        conv.maxMessageId = Math.max(Number(conv.maxMessageId || 0), Number(entry.message.id));
      }
      committed.push({
        message: entry.message,
        alreadyApplied: entry.alreadyApplied,
        source: entry.source
      });
      advanced = true;
    }

    if (committed.length > 0) {
      await this.adapters.onCommitBatch(convKey, committed);
    } else if (advanced) {
      // 仅通过 skipRanges 推进了 continuousSeqNo 时也需要持久化会话进度
      await this.adapters.onSaveConversation(conv);
    }

    if (Number(conv.continuousSeqNo || 0) > startContinuous) {
      state.retryCount = 0;
      state.skipRanges = mergeSkipRanges(state.skipRanges, undefined, Number(conv.continuousSeqNo || 0) + 1);
    }

    const hasRemainingGap =
      state.buffer.size > 0 || Number(conv.maxSeqNo || 0) > Number(conv.continuousSeqNo || 0) || state.overflowed;
    if (!hasRemainingGap) {
      if (state.gapTimer != null) {
        this.metricsBucketFor(conv).gapPullCancelled++;
      }
      this.clearGapTimer(state);
      state.overflowed = false;
      state.pendingTargetSeqNo = 0;
    } else if (state.buffer.size === 0 && Number(conv.continuousSeqNo || 0) >= Number(conv.maxSeqNo || 0)) {
      if (state.gapTimer != null) {
        this.metricsBucketFor(conv).gapPullCancelled++;
      }
      state.overflowed = false;
      this.clearGapTimer(state);
    }

    return advanced;
  }

  /** 统一单条消息接入入口（实时 WS、本端发送确认、撤回指令均经此入口） */
  async enqueueMessage(
    convKey: string,
    message: ChatMessage,
    opts?: { alreadyApplied?: boolean; source?: MessageSource }
  ): Promise<void> {
    const source: MessageSource = opts?.source ?? 'realtime';
    let alreadyApplied = Boolean(opts?.alreadyApplied);

    return this.runSerial(convKey, async () => {
      const conv = this.adapters.getConversation(convKey);
      if (!conv) {
        return;
      }
      const seqNo = Number(message.seqNo || 0);
      const msgId = Number(message.id || 0);

      // 无服务端 id / 无有效 seqNo 的本地发送中占位消息不进入乱序缓冲，直接透传展示
      if (msgId <= 0 || seqNo <= 0) {
        await this.adapters.onCommitBatch(convKey, [{ message, alreadyApplied: false, source }]);
        return;
      }

      const state = this.getOrCreateState(convKey);
      const continuous = normalizeContinuousSeqNo(conv);
      const bucket = this.metricsBucketFor(conv);
      if (source === 'realtime') {
        bucket.receivedCount++;
      }

      // 若是 WS 回声先于 HTTP /send 响应到达，先原地更新本地发送中消息
      if (!alreadyApplied && message.localId) {
        const matchedLocal = await this.adapters.onMatchLocalSending(convKey, message);
        if (matchedLocal) {
          alreadyApplied = true;
        }
      }

      // 已在连续水位线之内：去重，仅做安全的非回退状态更新
      if (seqNo <= continuous) {
        if (alreadyApplied) {
          conv.maxMessageId = Math.max(Number(conv.maxMessageId || 0), msgId);
          await this.adapters.onSaveConversation(conv);
        } else {
          await this.adapters.onDuplicateMessage(convKey, message);
        }
        return;
      }

      // 若 continuous + 1 已处于确认跳过区间（例如冷启动恢复的合法缺口），向前推算有效期望序号
      let effectiveExpected = continuous + 1;
      while (true) {
        const skip = findSkipRange(state.skipRanges, effectiveExpected);
        if (!skip) break;
        effectiveExpected = skip.end + 1;
      }

      // 若已经处于有效连续序号下一位，直接释放并级联排空后续已缓冲消息（不触发多余淘汰）
      if (seqNo === effectiveExpected) {
        state.baselineSynced = true;
        this.putIntoBuffer(conv, state, { message, alreadyApplied, source }, true);
        await this.drainContinuous(convKey, conv, state);
        this.trimBufferToCapacity(state);
        if (state.buffer.size > 0 || Number(conv.maxSeqNo || 0) > Number(conv.continuousSeqNo || 0)) {
          this.scheduleGapPull(convKey);
        }
        this.maybeFlushMetrics();
        return;
      }

      // 乱序到达（seqNo > continuous + 1）：写入缓冲区，更新 maxSeqNo，等待抖动窗口或触发容量溢出加速补拉
      if (source === 'realtime') {
        bucket.outOfOrderCount++;
      }
      const overflowTriggered = this.putIntoBuffer(conv, state, {
        message,
        alreadyApplied,
        source,
        bufferedAt: source === 'realtime' ? this.options.now() : undefined
      });
      await this.adapters.onSaveConversation(conv);
      if (overflowTriggered) {
        bucket.bufferOverflows++;
        bucket.stormEvents++;
        this.scheduleGapPull(convKey, 0, Number(conv.maxSeqNo || 0));
      } else {
        this.scheduleGapPull(convKey, undefined, Number(conv.maxSeqNo || 0));
      }
      this.maybeFlushMetrics();
    });
  }

  /** 统一离线消息批量合并入口 */
  async mergeOfflineBatch(
    convKey: string,
    messages: ChatMessage[],
    opts?: { isNewConversation?: boolean }
  ): Promise<void> {
    if (!messages?.length) {
      return;
    }
    const sorted = dedupeAndSortMessages(messages);
    return this.runSerial(convKey, async () => {
      const conv = this.adapters.getConversation(convKey);
      if (!conv) {
        return;
      }
      const state = this.getOrCreateState(convKey);
      let continuous = normalizeContinuousSeqNo(conv);

      // 新建会话首次通过离线全量窗口拉取时，以返回的最早有效序号作为本次连续起点（minSeqNo 保持 0 以允许上翻查更早历史）
      const firstSeq = Number(sorted[0].seqNo || 0);
      if (opts?.isNewConversation && continuous === 0 && Number(conv.maxSeqNo || 0) === 0 && firstSeq > 1) {
        conv.continuousSeqNo = firstSeq - 1;
        continuous = firstSeq - 1;
        state.baselineSynced = true;
      }

      let overflowTriggered = false;
      for (const m of sorted) {
        const seqNo = Number(m.seqNo || 0);
        const msgId = Number(m.id || 0);
        if (msgId <= 0 || seqNo <= 0) {
          continue;
        }
        if (seqNo <= continuous) {
          await this.adapters.onDuplicateMessage(convKey, m);
          continue;
        }
        if (this.putIntoBuffer(conv, state, { message: m, alreadyApplied: false, source: 'offline' })) {
          overflowTriggered = true;
        }
      }

      const advanced = await this.drainContinuous(convKey, conv, state);
      if (!advanced) {
        await this.adapters.onSaveConversation(conv);
      }

      const stillMissing = state.buffer.size > 0 || Number(conv.maxSeqNo || 0) > Number(conv.continuousSeqNo || 0);
      if (stillMissing) {
        this.scheduleGapPull(convKey, overflowTriggered ? 0 : undefined, Number(conv.maxSeqNo || 0));
      }
    });
  }

  /** 显式触发会话缺口补拉 */
  async syncConversationGap(
    convKey: string,
    opts?: { expedite?: boolean; targetSeqNo?: number; includeBaseline?: boolean }
  ): Promise<void> {
    const conv = this.adapters.getConversation(convKey);
    if (!conv) {
      return;
    }
    const state = this.getOrCreateState(convKey);
    if (opts?.includeBaseline) {
      state.baselineSynced = false;
    }
    if (opts?.targetSeqNo && opts.targetSeqNo > Number(conv.maxSeqNo || 0)) {
      conv.maxSeqNo = opts.targetSeqNo;
    }
    if (opts?.expedite) {
      this.clearGapTimer(state);
      await this.executeGapPull(convKey);
    } else {
      this.scheduleGapPull(convKey, undefined, opts?.targetSeqNo || 0);
    }
  }

  /** 执行单会话单飞补拉，受全局并发池、冷却时间、分页上限和指数退避保护 */
  private async executeGapPull(convKey: string): Promise<void> {
    if (this.disposed) return;
    const conv = this.adapters.getConversation(convKey);
    if (!conv) return;
    const state = this.getOrCreateState(convKey);

    const continuous = normalizeContinuousSeqNo(conv);
    const highestBuffered = state.buffer.size > 0 ? Math.max(...Array.from(state.buffer.keys())) : 0;
    const knownTarget = Math.max(Number(conv.maxSeqNo || 0), highestBuffered, state.pendingTargetSeqNo);
    const needBaseline = continuous === 0 && !state.baselineSynced;

    if (!needBaseline && knownTarget <= continuous && !state.overflowed) {
      state.pendingTargetSeqNo = 0;
      return;
    }

    if (state.inFlight) {
      state.pendingPull = true;
      return;
    }

    const elapsed = this.options.now() - state.lastPullTime;
    if (state.lastPullTime > 0 && elapsed < this.options.minPullIntervalMs) {
      this.scheduleGapPull(convKey, this.options.minPullIntervalMs - elapsed, knownTarget);
      return;
    }

    state.inFlight = true;
    await this.acquireGlobalSlot(conv);
    let nextDelayMs: number | undefined | null = null;
    try {
      let pages = 0;
      let shouldRetryWithBackoff = false;

      while (!this.disposed && pages < this.options.maxPagesPerSync) {
        const currentConv = this.adapters.getConversation(convKey);
        if (!currentConv) break;
        const currContinuous = normalizeContinuousSeqNo(currentConv);
        const currHighBuf = state.buffer.size > 0 ? Math.max(...Array.from(state.buffer.keys())) : 0;
        const targetEnd = Math.max(Number(currentConv.maxSeqNo || 0), currHighBuf, state.pendingTargetSeqNo);
        const includeBaseline = currContinuous === 0 && !state.baselineSynced;
        const fromSeqNo = currContinuous + 1;

        if (!includeBaseline && targetEnd < fromSeqNo) {
          state.overflowed = false;
          state.pendingTargetSeqNo = 0;
          break;
        }

        pages++;
        state.lastPullTime = this.options.now();
        this.metricsBucketFor(currentConv).gapPullTriggered++;
        const res = await this.adapters.fetchSync(currentConv, {
          fromSeqNo,
          toSeqNo: targetEnd >= fromSeqNo ? targetEnd : undefined,
          limit: 100,
          includeBaseline
        });

        let progressed = false;
        const hasMore = Boolean(res?.hasMore);
        let unconfirmedBlock = false;

        await this.runSerial(convKey, async () => {
          const latestConv = this.adapters.getConversation(convKey);
          if (!latestConv) return;
          const beforeContinuous = normalizeContinuousSeqNo(latestConv);

          if (res?.serverMaxSeqNo != null && Number(res.serverMaxSeqNo) > Number(latestConv.maxSeqNo || 0)) {
            latestConv.maxSeqNo = Number(res.serverMaxSeqNo);
          }

          if (res?.syncStartSeqNo != null && Number(res.syncStartSeqNo) > 0 && res.confirmed !== false) {
            state.baselineSynced = true;
            const startSeq = Number(res.syncStartSeqNo);
            latestConv.minSeqNo = Math.max(Number(latestConv.minSeqNo || 0), startSeq);
            if (Number(latestConv.continuousSeqNo || 0) < startSeq - 1) {
              latestConv.continuousSeqNo = startSeq - 1;
              for (const key of Array.from(state.buffer.keys())) {
                if (key < startSeq) {
                  state.buffer.delete(key);
                }
              }
            }
          }

          if (res?.confirmed !== false && res?.skipRanges?.length) {
            state.skipRanges = mergeSkipRanges(
              state.skipRanges,
              res.skipRanges,
              Number(latestConv.continuousSeqNo || 0) + 1
            );
            if (this.adapters.onSkipRangesUpdated) {
              await this.adapters.onSkipRangesUpdated(convKey, res.skipRanges);
            }
          }

          const returned = dedupeAndSortMessages(res?.messages || []);
          for (const m of returned) {
            const seqNo = Number(m.seqNo || 0);
            if (seqNo <= Number(latestConv.continuousSeqNo || 0)) {
              await this.adapters.onDuplicateMessage(convKey, m);
              continue;
            }
            this.putIntoBuffer(latestConv, state, { message: m, alreadyApplied: false, source: 'sync' }, true);
          }

          await this.drainContinuous(convKey, latestConv, state);
          this.trimBufferToCapacity(state);
          const afterContinuous = normalizeContinuousSeqNo(latestConv);
          progressed = afterContinuous > beforeContinuous;

          if (!progressed) {
            const serverMax = Number(res?.serverMaxSeqNo ?? 0);
            if (res?.confirmed === false || (fromSeqNo <= serverMax && afterContinuous < serverMax)) {
              unconfirmedBlock = true;
            } else if (serverMax > 0 && afterContinuous >= serverMax) {
              // 服务端已确认无更高消息，收束本地虚高目标
              state.pendingTargetSeqNo = 0;
              state.overflowed = false;
            }
          } else {
            await this.adapters.onSaveConversation(latestConv);
          }
        });

        if (unconfirmedBlock) {
          shouldRetryWithBackoff = true;
          break;
        }
        if (!hasMore) {
          break;
        }
        if (!progressed) {
          shouldRetryWithBackoff = true;
          break;
        }
      }

      if (shouldRetryWithBackoff) {
        state.retryCount++;
        if (state.retryCount >= 2) {
          this.metricsBucketFor(conv).stormEvents++;
        }
        if (state.retryCount <= this.options.maxRetryCount) {
          nextDelayMs = this.computeBackoffMs(state.retryCount);
        }
      } else {
        // 若因单次分页上限仍未追平，继续抖动调度下一轮
        const latestConv = this.adapters.getConversation(convKey);
        if (latestConv) {
          const remaining =
            state.buffer.size > 0 ||
            Number(latestConv.maxSeqNo || 0) > normalizeContinuousSeqNo(latestConv) ||
            state.overflowed;
          if (remaining) {
            nextDelayMs = undefined;
          }
        }
      }
    } catch {
      state.retryCount++;
      if (state.retryCount >= 2) {
        this.metricsBucketFor(conv).stormEvents++;
      }
      if (state.retryCount <= this.options.maxRetryCount) {
        nextDelayMs = this.computeBackoffMs(state.retryCount);
      }
    } finally {
      this.maybeFlushMetrics();
      state.inFlight = false;
      this.releaseGlobalSlot();
      const hadPendingPull = state.pendingPull;
      state.pendingPull = false;
      if (!this.disposed) {
        if (nextDelayMs !== null) {
          this.scheduleGapPull(convKey, nextDelayMs);
        } else if (hadPendingPull) {
          const latestConv = this.adapters.getConversation(convKey);
          if (
            latestConv &&
            (state.buffer.size > 0 ||
              Number(latestConv.maxSeqNo || 0) > normalizeContinuousSeqNo(latestConv) ||
              state.pendingTargetSeqNo > normalizeContinuousSeqNo(latestConv))
          ) {
            this.scheduleGapPull(convKey);
          }
        }
      }
    }
  }

  /** P1 / P2-04 尾部消息校验：分批（每批最多 100 个）校验服务端最新序号，确保 128+ 降级提示不被截断 */
  async verifyTails(convKeys: string[], opts?: { force?: boolean }): Promise<void> {
    if (this.disposed || !convKeys?.length) {
      return;
    }
    const now = this.options.now();
    const force = Boolean(opts?.force);
    const friendIds: number[] = [];
    const groupIds: number[] = [];
    const privateKeyById = new Map<number, string>();
    const groupKeyById = new Map<number, string>();

    for (const convKey of convKeys) {
      const conv = this.adapters.getConversation(convKey);
      if (!conv || !conv.targetId) continue;
      const state = this.getOrCreateState(convKey);
      if (!force && state.lastTailCheckTime > 0 && now - state.lastTailCheckTime < this.options.tailCheckMinIntervalMs) {
        continue;
      }
      if (this.adapters.isPrivateConv(conv) && !privateKeyById.has(conv.targetId)) {
        friendIds.push(conv.targetId);
        privateKeyById.set(conv.targetId, convKey);
      } else if (this.adapters.isGroupConv(conv) && !groupKeyById.has(conv.targetId)) {
        groupIds.push(conv.targetId);
        groupKeyById.set(conv.targetId, convKey);
      }
    }

    if (!friendIds.length && !groupIds.length) {
      return;
    }

    const BATCH_LIMIT = 100;
    const totalBatches = Math.max(
      Math.ceil(friendIds.length / BATCH_LIMIT),
      Math.ceil(groupIds.length / BATCH_LIMIT)
    );

    const applyTailMap = async (
      map: Record<string, number> | undefined,
      keyById: Map<number, string>,
      checkedAt: number
    ) => {
      if (!map) return;
      for (const [idStr, rawMax] of Object.entries(map)) {
        const convKey = keyById.get(Number(idStr));
        if (!convKey) continue;
        const serverMaxSeqNo = Number(rawMax || 0);
        await this.runSerial(convKey, async () => {
          const conv = this.adapters.getConversation(convKey);
          if (!conv) return;
          const state = this.getOrCreateState(convKey);
          state.lastTailCheckTime = checkedAt;
          const continuous = normalizeContinuousSeqNo(conv);
          if (serverMaxSeqNo > Number(conv.maxSeqNo || 0)) {
            conv.maxSeqNo = serverMaxSeqNo;
            await this.adapters.onSaveConversation(conv);
          }
          if (serverMaxSeqNo > continuous || Number(conv.maxSeqNo || 0) > continuous || state.buffer.size > 0) {
            this.scheduleGapPull(convKey, undefined, Math.max(serverMaxSeqNo, Number(conv.maxSeqNo || 0)));
          }
        });
      }
    };

    for (let batchIdx = 0; batchIdx < totalBatches; batchIdx++) {
      if (this.disposed) {
        return;
      }
      const friendChunk = friendIds.slice(batchIdx * BATCH_LIMIT, (batchIdx + 1) * BATCH_LIMIT);
      const groupChunk = groupIds.slice(batchIdx * BATCH_LIMIT, (batchIdx + 1) * BATCH_LIMIT);
      if (!friendChunk.length && !groupChunk.length) {
        continue;
      }
      try {
        const tailRes = await this.adapters.fetchTails(friendChunk, groupChunk);
        const checkedAt = this.options.now();
        await applyTailMap(tailRes?.privateMaxSeqNos, privateKeyById, checkedAt);
        await applyTailMap(tailRes?.groupMaxSeqNos, groupKeyById, checkedAt);
      } catch {
        // 尾部校验属于后台兜底，单批失败不阻断其余批次
      }
    }
  }

  /** P0 断线恢复：重连后补齐未闭环缺口并强制执行尾部消息校验 */
  async recoverAfterReconnect(convKeys: string[]): Promise<void> {
    if (this.disposed) return;
    // 1. 先检查本地已有未闭合缺口或残留缓冲的会话，重置重试计数以便重新拉取
    for (const [convKey, state] of this.states.entries()) {
      const conv = this.adapters.getConversation(convKey);
      if (!conv) continue;
      state.retryCount = 0;
      const continuous = normalizeContinuousSeqNo(conv);
      if (state.buffer.size > 0 || Number(conv.maxSeqNo || 0) > continuous || state.overflowed) {
        this.scheduleGapPull(convKey, undefined, Number(conv.maxSeqNo || 0));
      }
    }
    // 也扫描传入会话中尚未建立 runtime state 但持久化记录存在 maxSeqNo > continuousSeqNo 的会话
    for (const convKey of convKeys) {
      const conv = this.adapters.getConversation(convKey);
      if (!conv) continue;
      const continuous = normalizeContinuousSeqNo(conv);
      if (Number(conv.maxSeqNo || 0) > continuous) {
        const state = this.getOrCreateState(convKey);
        state.retryCount = 0;
        this.scheduleGapPull(convKey, undefined, Number(conv.maxSeqNo || 0));
      }
    }
    // 2. 强制批量尾部校验，补齐断线期间可能遗漏的尾部消息
    await this.verifyTails(convKeys, { force: true });
  }

  /** 重置单个会话的运行态（清空消息或删除会话时调用） */
  resetConversation(convKey: string): void {
    const state = this.states.get(convKey);
    if (!state) return;
    this.clearGapTimer(state);
    state.buffer.clear();
    state.skipRanges = [];
    state.retryCount = 0;
    state.pendingPull = false;
    state.pendingTargetSeqNo = 0;
    state.overflowed = false;
    state.baselineSynced = true;
    this.states.delete(convKey);
  }

  /** 清空全部运行态（退出登录时调用） */
  clearAll(): void {
    for (const state of this.states.values()) {
      this.clearGapTimer(state);
      state.buffer.clear();
      state.skipRanges = [];
    }
    this.states.clear();
    this.globalWaitQueue.length = 0;
    this.activeGlobalPulls = 0;
  }

  /** 冷启动时从本地分片元数据恢复已确认跳过区间，减少重复补拉 */
  hydrateSkipRanges(convKey: string, skipRanges: SeqRange[]): void {
    if (!skipRanges?.length) return;
    const conv = this.adapters.getConversation(convKey);
    const state = this.getOrCreateState(convKey);
    const minSeq = conv ? Number(conv.continuousSeqNo || 0) + 1 : 1;
    state.skipRanges = mergeSkipRanges(state.skipRanges, skipRanges, minSeq);
  }

  /** 取出并清空当前窗口累积的客户端保序遥测指标 */
  drainMetrics(): ReorderMetricsBatch[] {
    const out: ReorderMetricsBatch[] = [];
    for (const chatType of ['private', 'group'] as const) {
      const b = this.metricsBuckets[chatType];
      if (
        b.receivedCount > 0 ||
        b.outOfOrderCount > 0 ||
        b.gapPullTriggered > 0 ||
        b.gapPullCancelled > 0 ||
        b.stormEvents > 0 ||
        b.bufferOverflows > 0 ||
        b.reorderWaitMsSamples.length > 0
      ) {
        out.push({
          ...b,
          reorderWaitMsSamples: b.reorderWaitMsSamples.slice()
        });
        this.metricsBuckets[chatType] = this.createEmptyMetricsBucket(chatType);
      }
    }
    this.lastMetricsFlushAt = this.options.now();
    return out;
  }

  /** 主动将累积的客户端保序指标上报至后端 Prometheus 采集接口 */
  async flushMetrics(): Promise<void> {
    if (!this.adapters.onReportMetrics || this.disposed) {
      return;
    }
    const batches = this.drainMetrics();
    for (const batch of batches) {
      try {
        await this.adapters.onReportMetrics(batch);
      } catch {
        // 遥测上报失败静默忽略，不影响主聊天链路
      }
    }
  }

  getBufferSize(convKey: string): number {
    return this.states.get(convKey)?.buffer.size ?? 0;
  }

  getStateSnapshot(convKey: string) {
    const state = this.states.get(convKey);
    if (!state) {
      return {
        bufferSeqNos: [] as number[],
        skipRanges: [] as SeqRange[],
        retryCount: 0,
        inFlight: false,
        overflowed: false,
        baselineSynced: false
      };
    }
    return {
      bufferSeqNos: Array.from(state.buffer.keys()).sort((a, b) => a - b),
      skipRanges: state.skipRanges.map((r) => ({ ...r })),
      retryCount: state.retryCount,
      inFlight: state.inFlight,
      overflowed: state.overflowed,
      baselineSynced: state.baselineSynced
    };
  }
}
