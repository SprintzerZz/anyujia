export const DEFAULT_REORDER_OPTIONS = {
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

/** 归一化会话连续序号字段，兼容历史本地库数据 */
export function normalizeContinuousSeqNo(conv) {
	const maxSeq = Number(conv.maxSeqNo || 0);
	if (conv.continuousSeqNo === null || conv.continuousSeqNo === undefined || Number.isNaN(Number(conv.continuousSeqNo))) {
		conv.continuousSeqNo = maxSeq;
	} else {
		conv.continuousSeqNo = Math.max(0, Number(conv.continuousSeqNo));
	}
	conv.maxSeqNo = Math.max(maxSeq, conv.continuousSeqNo);
	return conv.continuousSeqNo;
}

/** 合并并裁剪服务端确认的可跳过序号闭区间 [start, end] */
export function mergeSkipRanges(existing, incoming, minSeqNo = 1) {
	const all = [];
	const collect = (list) => {
		if (!list || !list.length) return;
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
	const merged = [all[0]];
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
export function findSkipRange(ranges, seqNo) {
	if (!ranges || !ranges.length) {
		return undefined;
	}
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
export function compareMessages(a, b) {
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
export function dedupeAndSortMessages(messages) {
	if (!messages || !messages.length) {
		return [];
	}
	const byKey = new Map();
	const keyOf = (m) => {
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
 * 会话级消息保序协调器（与 im-web 语义一致）
 */
export class MessageReorderCoordinator {
	constructor(adapters, options) {
		this.adapters = adapters;
		this.options = Object.assign({}, DEFAULT_REORDER_OPTIONS, options || {});
		this.states = new Map();
		this.activeGlobalPulls = 0;
		this.globalWaitQueue = [];
		this.disposed = false;
		this.metricsBuckets = {
			private: this._createEmptyMetricsBucket('private'),
			group: this._createEmptyMetricsBucket('group')
		};
		this.lastMetricsFlushAt = this.options.now();
	}

	_createEmptyMetricsBucket(chatType) {
		return {
			platform: (this.adapters && this.adapters.metricsPlatform) || 'uniapp',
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

	_metricsBucketFor(conv) {
		const chatType = conv && this.adapters.isPrivateConv(conv) ? 'private' : 'group';
		const bucket = this.metricsBuckets[chatType];
		bucket.platform = (this.adapters && this.adapters.metricsPlatform) || 'uniapp';
		return bucket;
	}

	_maybeFlushMetrics() {
		if (!this.adapters.onReportMetrics || this.disposed) {
			return;
		}
		const now = this.options.now();
		const p = this.metricsBuckets.private;
		const g = this.metricsBuckets.group;
		const totalEvents = p.receivedCount + g.receivedCount + p.gapPullTriggered + g.gapPullTriggered + p.stormEvents + g.stormEvents;
		const sampleCount = p.reorderWaitMsSamples.length + g.reorderWaitMsSamples.length;
		if (totalEvents === 0) {
			return;
		}
		if (now - this.lastMetricsFlushAt >= 30000 || sampleCount >= 100 || totalEvents >= 200) {
			this.flushMetrics();
		}
	}

	_getOrCreateState(convKey) {
		let state = this.states.get(convKey);
		if (!state) {
			state = {
				buffer: new Map(),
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

	_runSerial(convKey, task) {
		const state = this._getOrCreateState(convKey);
		const next = state.tailPromise.then(() => {
			if (this.disposed) {
				return;
			}
			return task();
		});
		state.tailPromise = next.catch(() => {});
		return next;
	}

	_clearGapTimer(state) {
		if (state.gapTimer != null) {
			this.options.cancelTimer(state.gapTimer);
			state.gapTimer = null;
		}
	}

	_computeGapWaitMs() {
		const span = Math.max(0, this.options.maxGapWaitMs - this.options.minGapWaitMs);
		return Math.round(this.options.minGapWaitMs + this.options.random() * span);
	}

	_computeBackoffMs(retryCount) {
		const exp = this.options.baseBackoffMs * Math.pow(2, Math.max(0, retryCount - 1));
		const capped = Math.min(this.options.maxBackoffMs, exp);
		const jitter = this.options.random() * this.options.backoffJitterMs;
		return Math.round(capped + jitter);
	}

	_scheduleGapPull(convKey, delayMs, targetSeqNo = 0) {
		if (this.disposed) return;
		const state = this._getOrCreateState(convKey);
		if (targetSeqNo > state.pendingTargetSeqNo) {
			state.pendingTargetSeqNo = targetSeqNo;
		}
		if (state.inFlight) {
			state.pendingPull = true;
			return;
		}
		const effectiveDelay = delayMs != null ? Math.max(0, delayMs) : this._computeGapWaitMs();
		if (state.gapTimer != null) {
			if (delayMs == null) {
				return;
			}
			this._clearGapTimer(state);
		}
		state.gapTimer = this.options.scheduleTimer(() => {
			state.gapTimer = null;
			this._executeGapPull(convKey);
		}, effectiveDelay);
	}

	_acquireGlobalSlot(conv) {
		if (this.activeGlobalPulls < this.options.maxGlobalConcurrentPulls) {
			this.activeGlobalPulls++;
			return Promise.resolve();
		}
		this._metricsBucketFor(conv).stormEvents++;
		return new Promise((resolve) => {
			this.globalWaitQueue.push(() => {
				this.activeGlobalPulls++;
				resolve();
			});
		});
	}

	_releaseGlobalSlot() {
		this.activeGlobalPulls = Math.max(0, this.activeGlobalPulls - 1);
		const next = this.globalWaitQueue.shift();
		if (next) {
			next();
		}
	}

	_putIntoBuffer(conv, state, entry, skipEvict = false) {
		const seqNo = Number(entry.message.seqNo);
		const existing = state.buffer.get(seqNo);
		if (existing) {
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
		return this._trimBufferToCapacity(state);
	}

	_trimBufferToCapacity(state) {
		if (state.buffer.size <= this.options.maxBufferSize) {
			return false;
		}
		const sortedSeqs = Array.from(state.buffer.keys()).sort((a, b) => a - b);
		while (state.buffer.size > this.options.maxBufferSize && sortedSeqs.length > 0) {
			const highestSeq = sortedSeqs.pop();
			state.buffer.delete(highestSeq);
		}
		state.overflowed = true;
		return true;
	}

	async _drainContinuous(convKey, conv, state) {
		const startContinuous = normalizeContinuousSeqNo(conv);
		const committed = [];
		let advanced = false;

		while (true) {
			const expected = Number(conv.continuousSeqNo || 0) + 1;
			const skipRange = findSkipRange(state.skipRanges, expected);
			if (skipRange) {
				conv.continuousSeqNo = skipRange.end;
				conv.maxSeqNo = Math.max(Number(conv.maxSeqNo || 0), skipRange.end);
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
				const samples = this._metricsBucketFor(conv).reorderWaitMsSamples;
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
				this._metricsBucketFor(conv).gapPullCancelled++;
			}
			this._clearGapTimer(state);
			state.overflowed = false;
			state.pendingTargetSeqNo = 0;
		} else if (state.buffer.size === 0 && Number(conv.continuousSeqNo || 0) >= Number(conv.maxSeqNo || 0)) {
			if (state.gapTimer != null) {
				this._metricsBucketFor(conv).gapPullCancelled++;
			}
			state.overflowed = false;
			this._clearGapTimer(state);
		}

		return advanced;
	}

	async enqueueMessage(convKey, message, opts) {
		const source = (opts && opts.source) || 'realtime';
		let alreadyApplied = Boolean(opts && opts.alreadyApplied);

		return this._runSerial(convKey, async () => {
			const conv = this.adapters.getConversation(convKey);
			if (!conv) {
				return;
			}
			const seqNo = Number(message.seqNo || 0);
			const msgId = Number(message.id || 0);

			if (msgId <= 0 || seqNo <= 0) {
				await this.adapters.onCommitBatch(convKey, [{ message, alreadyApplied: false, source }]);
				return;
			}

			const state = this._getOrCreateState(convKey);
			const continuous = normalizeContinuousSeqNo(conv);
			const bucket = this._metricsBucketFor(conv);
			if (source === 'realtime') {
				bucket.receivedCount++;
			}

			if (!alreadyApplied && message.localId) {
				const matchedLocal = await this.adapters.onMatchLocalSending(convKey, message);
				if (matchedLocal) {
					alreadyApplied = true;
				}
			}

			if (seqNo <= continuous) {
				if (alreadyApplied) {
					conv.maxMessageId = Math.max(Number(conv.maxMessageId || 0), msgId);
					await this.adapters.onSaveConversation(conv);
				} else {
					await this.adapters.onDuplicateMessage(convKey, message);
				}
				return;
			}

			let effectiveExpected = continuous + 1;
			while (true) {
				const skip = findSkipRange(state.skipRanges, effectiveExpected);
				if (!skip) break;
				effectiveExpected = skip.end + 1;
			}

			if (seqNo === effectiveExpected) {
				state.baselineSynced = true;
				this._putIntoBuffer(conv, state, { message, alreadyApplied, source }, true);
				await this._drainContinuous(convKey, conv, state);
				this._trimBufferToCapacity(state);
				if (state.buffer.size > 0 || Number(conv.maxSeqNo || 0) > Number(conv.continuousSeqNo || 0)) {
					this._scheduleGapPull(convKey);
				}
				this._maybeFlushMetrics();
				return;
			}

			if (source === 'realtime') {
				bucket.outOfOrderCount++;
			}
			const overflowTriggered = this._putIntoBuffer(conv, state, {
				message,
				alreadyApplied,
				source,
				bufferedAt: source === 'realtime' ? this.options.now() : undefined
			});
			await this.adapters.onSaveConversation(conv);
			if (overflowTriggered) {
				bucket.bufferOverflows++;
				bucket.stormEvents++;
				this._scheduleGapPull(convKey, 0, Number(conv.maxSeqNo || 0));
			} else {
				this._scheduleGapPull(convKey, undefined, Number(conv.maxSeqNo || 0));
			}
			this._maybeFlushMetrics();
		});
	}

	async mergeOfflineBatch(convKey, messages, opts) {
		if (!messages || !messages.length) {
			return;
		}
		const sorted = dedupeAndSortMessages(messages);
		return this._runSerial(convKey, async () => {
			const conv = this.adapters.getConversation(convKey);
			if (!conv) {
				return;
			}
			const state = this._getOrCreateState(convKey);
			let continuous = normalizeContinuousSeqNo(conv);

			const firstSeq = Number(sorted[0].seqNo || 0);
			if (opts && opts.isNewConversation && continuous === 0 && Number(conv.maxSeqNo || 0) === 0 && firstSeq > 1) {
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
				if (this._putIntoBuffer(conv, state, { message: m, alreadyApplied: false, source: 'offline' })) {
					overflowTriggered = true;
				}
			}

			const advanced = await this._drainContinuous(convKey, conv, state);
			if (!advanced) {
				await this.adapters.onSaveConversation(conv);
			}

			const stillMissing = state.buffer.size > 0 || Number(conv.maxSeqNo || 0) > Number(conv.continuousSeqNo || 0);
			if (stillMissing) {
				this._scheduleGapPull(convKey, overflowTriggered ? 0 : undefined, Number(conv.maxSeqNo || 0));
			}
		});
	}

	async syncConversationGap(convKey, opts) {
		const conv = this.adapters.getConversation(convKey);
		if (!conv) {
			return;
		}
		const state = this._getOrCreateState(convKey);
		if (opts && opts.includeBaseline) {
			state.baselineSynced = false;
		}
		if (opts && opts.targetSeqNo && opts.targetSeqNo > Number(conv.maxSeqNo || 0)) {
			conv.maxSeqNo = opts.targetSeqNo;
		}
		if (opts && opts.expedite) {
			this._clearGapTimer(state);
			await this._executeGapPull(convKey);
		} else {
			this._scheduleGapPull(convKey, undefined, (opts && opts.targetSeqNo) || 0);
		}
	}

	async _executeGapPull(convKey) {
		if (this.disposed) return;
		const conv = this.adapters.getConversation(convKey);
		if (!conv) return;
		const state = this._getOrCreateState(convKey);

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
			this._scheduleGapPull(convKey, this.options.minPullIntervalMs - elapsed, knownTarget);
			return;
		}

		state.inFlight = true;
		await this._acquireGlobalSlot(conv);
		let nextDelayMs = null;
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
				this._metricsBucketFor(currentConv).gapPullTriggered++;
				const res = await this.adapters.fetchSync(currentConv, {
					fromSeqNo,
					toSeqNo: targetEnd >= fromSeqNo ? targetEnd : undefined,
					limit: 100,
					includeBaseline
				});

				let progressed = false;
				const hasMore = Boolean(res && res.hasMore);
				let unconfirmedBlock = false;

				await this._runSerial(convKey, async () => {
					const latestConv = this.adapters.getConversation(convKey);
					if (!latestConv) return;
					const beforeContinuous = normalizeContinuousSeqNo(latestConv);

					if (res && res.serverMaxSeqNo != null && Number(res.serverMaxSeqNo) > Number(latestConv.maxSeqNo || 0)) {
						latestConv.maxSeqNo = Number(res.serverMaxSeqNo);
					}

					if (res && res.syncStartSeqNo != null && Number(res.syncStartSeqNo) > 0 && res.confirmed !== false) {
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

					if (res && res.confirmed !== false && res.skipRanges && res.skipRanges.length) {
						state.skipRanges = mergeSkipRanges(
							state.skipRanges,
							res.skipRanges,
							Number(latestConv.continuousSeqNo || 0) + 1
						);
						if (this.adapters.onSkipRangesUpdated) {
							await this.adapters.onSkipRangesUpdated(convKey, res.skipRanges);
						}
					}

					const returned = dedupeAndSortMessages((res && res.messages) || []);
					for (const m of returned) {
						const seqNo = Number(m.seqNo || 0);
						if (seqNo <= Number(latestConv.continuousSeqNo || 0)) {
							await this.adapters.onDuplicateMessage(convKey, m);
							continue;
						}
						this._putIntoBuffer(latestConv, state, { message: m, alreadyApplied: false, source: 'sync' }, true);
					}

					await this._drainContinuous(convKey, latestConv, state);
					this._trimBufferToCapacity(state);
					const afterContinuous = normalizeContinuousSeqNo(latestConv);
					progressed = afterContinuous > beforeContinuous;

					if (!progressed) {
						const serverMax = Number((res && res.serverMaxSeqNo) || 0);
						if ((res && res.confirmed === false) || (fromSeqNo <= serverMax && afterContinuous < serverMax)) {
							unconfirmedBlock = true;
						} else if (serverMax > 0 && afterContinuous >= serverMax) {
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
					this._metricsBucketFor(conv).stormEvents++;
				}
				if (state.retryCount <= this.options.maxRetryCount) {
					nextDelayMs = this._computeBackoffMs(state.retryCount);
				}
			} else {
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
		} catch (e) {
			state.retryCount++;
			if (state.retryCount >= 2) {
				this._metricsBucketFor(conv).stormEvents++;
			}
			if (state.retryCount <= this.options.maxRetryCount) {
				nextDelayMs = this._computeBackoffMs(state.retryCount);
			}
		} finally {
			this._maybeFlushMetrics();
			state.inFlight = false;
			this._releaseGlobalSlot();
			const hadPendingPull = state.pendingPull;
			state.pendingPull = false;
			if (!this.disposed) {
				if (nextDelayMs !== null) {
					this._scheduleGapPull(convKey, nextDelayMs);
				} else if (hadPendingPull) {
					const latestConv = this.adapters.getConversation(convKey);
					if (
						latestConv &&
						(state.buffer.size > 0 ||
							Number(latestConv.maxSeqNo || 0) > normalizeContinuousSeqNo(latestConv) ||
							state.pendingTargetSeqNo > normalizeContinuousSeqNo(latestConv))
					) {
						this._scheduleGapPull(convKey);
					}
				}
			}
		}
	}

	async verifyTails(convKeys, opts) {
		if (this.disposed || !convKeys || !convKeys.length) {
			return;
		}
		const now = this.options.now();
		const force = Boolean(opts && opts.force);
		const friendIds = [];
		const groupIds = [];
		const privateKeyById = new Map();
		const groupKeyById = new Map();

		for (const convKey of convKeys) {
			const conv = this.adapters.getConversation(convKey);
			if (!conv || !conv.targetId) continue;
			const state = this._getOrCreateState(convKey);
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

		const applyTailMap = async (map, keyById, checkedAt) => {
			if (!map) return;
			for (const [idStr, rawMax] of Object.entries(map)) {
				const convKey = keyById.get(Number(idStr));
				if (!convKey) continue;
				const serverMaxSeqNo = Number(rawMax || 0);
				await this._runSerial(convKey, async () => {
					const conv = this.adapters.getConversation(convKey);
					if (!conv) return;
					const state = this._getOrCreateState(convKey);
					state.lastTailCheckTime = checkedAt;
					const continuous = normalizeContinuousSeqNo(conv);
					if (serverMaxSeqNo > Number(conv.maxSeqNo || 0)) {
						conv.maxSeqNo = serverMaxSeqNo;
						await this.adapters.onSaveConversation(conv);
					}
					if (serverMaxSeqNo > continuous || Number(conv.maxSeqNo || 0) > continuous || state.buffer.size > 0) {
						this._scheduleGapPull(convKey, undefined, Math.max(serverMaxSeqNo, Number(conv.maxSeqNo || 0)));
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
				await applyTailMap(tailRes && tailRes.privateMaxSeqNos, privateKeyById, checkedAt);
				await applyTailMap(tailRes && tailRes.groupMaxSeqNos, groupKeyById, checkedAt);
			} catch (e) {
				// 尾部校验失败静默忽略，单批失败不阻断后续批次
			}
		}
	}

	async recoverAfterReconnect(convKeys) {
		if (this.disposed) return;
		for (const [convKey, state] of this.states.entries()) {
			const conv = this.adapters.getConversation(convKey);
			if (!conv) continue;
			state.retryCount = 0;
			const continuous = normalizeContinuousSeqNo(conv);
			if (state.buffer.size > 0 || Number(conv.maxSeqNo || 0) > continuous || state.overflowed) {
				this._scheduleGapPull(convKey, undefined, Number(conv.maxSeqNo || 0));
			}
		}
		for (const convKey of convKeys) {
			const conv = this.adapters.getConversation(convKey);
			if (!conv) continue;
			const continuous = normalizeContinuousSeqNo(conv);
			if (Number(conv.maxSeqNo || 0) > continuous) {
				const state = this._getOrCreateState(convKey);
				state.retryCount = 0;
				this._scheduleGapPull(convKey, undefined, Number(conv.maxSeqNo || 0));
			}
		}
		await this.verifyTails(convKeys, { force: true });
	}

	resetConversation(convKey) {
		const state = this.states.get(convKey);
		if (!state) return;
		this._clearGapTimer(state);
		state.buffer.clear();
		state.skipRanges = [];
		state.retryCount = 0;
		state.pendingPull = false;
		state.pendingTargetSeqNo = 0;
		state.overflowed = false;
		state.baselineSynced = true;
		this.states.delete(convKey);
	}

	clearAll() {
		for (const state of this.states.values()) {
			this._clearGapTimer(state);
			state.buffer.clear();
			state.skipRanges = [];
		}
		this.states.clear();
		this.globalWaitQueue.length = 0;
		this.activeGlobalPulls = 0;
	}

	hydrateSkipRanges(convKey, skipRanges) {
		if (!skipRanges || !skipRanges.length) return;
		const conv = this.adapters.getConversation(convKey);
		const state = this._getOrCreateState(convKey);
		const minSeq = conv ? Number(conv.continuousSeqNo || 0) + 1 : 1;
		state.skipRanges = mergeSkipRanges(state.skipRanges, skipRanges, minSeq);
	}

	drainMetrics() {
		const out = [];
		for (const chatType of ['private', 'group']) {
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
				out.push(Object.assign({}, b, { reorderWaitMsSamples: b.reorderWaitMsSamples.slice() }));
				this.metricsBuckets[chatType] = this._createEmptyMetricsBucket(chatType);
			}
		}
		this.lastMetricsFlushAt = this.options.now();
		return out;
	}

	async flushMetrics() {
		if (!this.adapters.onReportMetrics || this.disposed) {
			return;
		}
		const batches = this.drainMetrics();
		for (const batch of batches) {
			try {
				await this.adapters.onReportMetrics(batch);
			} catch (e) {
				// 遥测上报失败静默忽略，不影响主链路
			}
		}
	}

	getBufferSize(convKey) {
		const state = this.states.get(convKey);
		return state ? state.buffer.size : 0;
	}

	getStateSnapshot(convKey) {
		const state = this.states.get(convKey);
		if (!state) {
			return {
				bufferSeqNos: [],
				skipRanges: [],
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
