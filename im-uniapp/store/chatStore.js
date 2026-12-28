import { toRaw, nextTick } from 'vue';
import { defineStore } from 'pinia';
import { MESSAGE_TYPE, MESSAGE_STATUS, CONVERSATION_TYPE } from "@/common/enums.js"
import * as messageUtil from '@/common/messageUtil.js';
import { getDB } from '@/db/index.js';
import nextSnowflakeId from '@/common/snowflake.js';
import http from '@/common/request.js'
import {
	MessageReorderCoordinator,
	compareMessages,
	findSkipRange,
	mergeSkipRanges,
	normalizeContinuousSeqNo
} from '@/common/messageReorder.js';
import pinia from './index.js'
import useUserStore from './userStore.js';
import useFriendStore from './friendStore.js';
import useGroupStore from './groupStore.js';

// 非响应式运行态：避免 Vue Proxy 包装 Map/Promise/Timer
const historySkipRangeMap = new Map();
let coordinatorInstance = null;
// P1-04 & P1-R08：按账号 + 含会话类型的 convKey + 消息 ID 隔离已撤回墓碑，防私聊/群聊同 ID 误覆盖及切换账号污染
const recalledMessageTips = new Map();
function buildRecalledTipKey(convKey, messageId, accountId) {
	if (!convKey || !messageId || Number(messageId) <= 0) return '';
	const uid = accountId != null && accountId !== '' ? String(accountId) : '';
	return `${uid}:${convKey}:${Number(messageId)}`;
}
function recordRecalledTip(convKey, messageId, tip, accountId) {
	const key = buildRecalledTipKey(convKey, messageId, accountId);
	if (!key) return;
	if (recalledMessageTips.size >= 2000 && !recalledMessageTips.has(key)) {
		const oldest = recalledMessageTips.keys().next().value;
		if (oldest !== undefined) {
			recalledMessageTips.delete(oldest);
		}
	}
	recalledMessageTips.set(key, tip || '');
}
function applyRecalledTipIfPresent(m, convKey, accountId) {
	const key = buildRecalledTipKey(convKey, Number(m && m.id ? m.id : 0), accountId);
	if (key && recalledMessageTips.has(key)) {
		m.type = MESSAGE_TYPE.TIP_TEXT;
		m.content = recalledMessageTips.get(key) || '';
		m.status = MESSAGE_STATUS.RECALL;
		return true;
	}
	return false;
}

let onCommittedAudioHook = null;

function ensureCoordinator(store) {
	if (coordinatorInstance) {
		return coordinatorInstance;
	}
	coordinatorInstance = new MessageReorderCoordinator({
		getConversation: (convKey) => store.conversationMap.get(convKey),
		buildConvKey: (type, targetId) => getDB().buildConversationKey(type, targetId),
		onSaveConversation: async (conv) => {
			await getDB().saveConversation(toRaw(conv));
		},
		onCommitBatch: (convKey, entries) => store._applyCommittedBatch(convKey, entries),
		onDuplicateMessage: (convKey, message) => store._handleDuplicateMessage(convKey, message),
		onMatchLocalSending: (convKey, message) => store._matchAndConfirmLocalSending(convKey, message),
		fetchSync: async (conv, params) => {
			const userId = useUserStore(pinia).userInfo.id;
			const isPrivate = conv.type == CONVERSATION_TYPE.PRIVATE;
			const res = await http({
				url: isPrivate ? '/message/private/sync' : '/message/group/sync',
				method: 'post',
				silent: true,
				data: isPrivate
					? {
						friendId: conv.targetId,
						fromSeqNo: params.fromSeqNo,
						toSeqNo: params.toSeqNo,
						limit: params.limit,
						includeBaseline: params.includeBaseline
					}
					: {
						groupId: conv.targetId,
						fromSeqNo: params.fromSeqNo,
						toSeqNo: params.toSeqNo,
						limit: params.limit,
						includeBaseline: params.includeBaseline
					}
			});
			const list = (res && res.messages) || [];
			list.forEach(m => {
				m.convKey = conv.key;
				m.selfSend = m.sendId == userId;
			});
			return {
				messages: list,
				skipRanges: (res && res.skipRanges) || [],
				syncStartSeqNo: res ? res.syncStartSeqNo : null,
				serverMaxSeqNo: Number((res && res.serverMaxSeqNo) || 0),
				hasMore: Boolean(res && res.hasMore),
				nextSeqNo: res ? res.nextSeqNo : undefined,
				confirmed: !res || res.confirmed !== false
			};
		},
		fetchTails: (friendIds, groupIds) => http({
			url: '/message/sync/tail',
			method: 'post',
			silent: true,
			data: { friendIds, groupIds }
		}),
		isPrivateConv: (conv) => conv.type == CONVERSATION_TYPE.PRIVATE,
		isGroupConv: (conv) => conv.type == CONVERSATION_TYPE.GROUP,
		metricsPlatform: 'uniapp',
		onReportMetrics: (batch) => http({
			url: '/message/sync/metrics',
			method: 'post',
			silent: true,
			data: batch
		}),
		onSkipRangesUpdated: async (convKey, incomingRanges) => {
			const merged = mergeSkipRanges(historySkipRangeMap.get(convKey) || [], incomingRanges, 1);
			historySkipRangeMap.set(convKey, merged);
			if (getDB().saveConvSkipRanges) {
				await getDB().saveConvSkipRanges(convKey, merged);
			}
		}
	});
	return coordinatorInstance;
}

export default defineStore('chatStore', {
	state: () => {
		return {
			activeConversation: null, // 当前选中的会话
			conversations: [], // 全部会话列表
			conversationMap: new Map(), // 全部会话map
			loading: true, // 是否正在加载离线消息
			loadingMessage: false, // 是否正在从本地数据库拉取消息
			messages: [], // 当前会话展示的消息列表
			hasMoreLastMessage: true, // 当前会话是否还有更多上翻消息
			hasMoreNextMessage: true, // 当前会话是否还有更多下翻消息,
			isInBottom: true, // 滚动条是否在消息底部
			newMessageSize: 0, // 新消息数量,
			editorDraftMap: new Map(),
			scrollMessageLocalId: '', // 滚动条位置
			minSeqNo: 0, // 最小消息序号
			maxSeqNo: 0 // 最大消息序号
		}
	},
	actions: {
		init(conversations) {
			conversations.forEach(conv => {
				conv.draftText = ''
				// 兼容历史数据缺失的字段
				if (!conv.minSeqNo) {
					conv.minSeqNo = 0;
				}
				if (!conv.maxSeqNo) {
					conv.maxSeqNo = 0;
				}
				normalizeContinuousSeqNo(conv);
			});
			this.conversations = conversations;
			this.conversationMap.clear();
			this.conversations.forEach(conv => this.conversationMap.set(conv.key, conv));
			this.refreshDnd();
			this.startSortTimer();
		},
		append(conversations) {
			conversations.forEach(conv => {
				conv.draftText = ''
				normalizeContinuousSeqNo(conv);
				if (this.conversationMap.has(conv.key)) {
					// 更新
					let conversation = this.conversationMap.get(conv.key);
					Object.assign(conversation, conv);
				} else {
					// 新增
					this.conversations.push(conv);
					this.conversationMap.set(conv.key, conv);
				}
				// 当前会话拉到了新消息
				if (this.isActive(conv.key)) {
					this.hasMoreNextMessage = true;
				}
			})
			this.refreshDnd();
		},
		setOnCommittedAudioHook(hook) {
			onCommittedAudioHook = hook;
		},
		setActive(convKey) {
			const conv = this.conversationMap.get(convKey);
			if (!this.activeConversation || convKey != this.activeConversation.key) {
				this.activeConversation = conv;
				this.messages = [];
				this.hasMoreNextMessage = true;
				this.hasMoreLastMessage = true;
				this.loadingMessage = false;
				this.minSeqNo = 0;
				this.maxSeqNo = 0;
				this.scrollMessageLocalId = '';
			}
		},
		setIsInBottom(isInBottom) {
			this.isInBottom = isInBottom;
			// 既然在底部，新消息已经显示了
			if (isInBottom) {
				this.newMessageSize = 0;
			}
		},
		async openChat(chatInfo) {
			const key = getDB().buildConversationKey(chatInfo.type, chatInfo.targetId)
			let conv = this.conversationMap.get(key);
			// 创建会话
			if (conv == null) {
				conv = {
					key: key, // 会话唯一key
					targetId: chatInfo.targetId, // 会话对象id
					type: chatInfo.type, // 会话类型 私聊|群聊|系统消息
					showName: chatInfo.showName, // 昵称
					headImage: chatInfo.headImage, // 头像
					companyName: chatInfo.companyName, // 企业标志
					isDnd: chatInfo.isDnd, // 会话是否开启免打扰
					isTop: chatInfo.isTop, // 会话是否置顶
					lastContent: "", // 会话最后一条消息的内容
					lastSendTime: new Date().getTime(), // 会话最后一条消息的发送时间
					optTime: new Date().getTime(), // 会话最后一次操作时间
					unreadCount: 0, // 会话未读消息数量
					atMe: false, // 会话是否有@我的消息
					atAll: false, // 会话是否有@所有人的消息
					lastAtMessageId: -1, // 最后一条@我的消息id
					lastTimeTip: 0, // 最后插入的时间提示
					maxMessageId: 0, // 会话最大消息id
					minSeqNo: 0, // 最小消息序号
					maxSeqNo: 0, // 最大消息序号
					continuousSeqNo: 0, // 已连续处理完成的最大序号
					maxReadedId: 0 // 已读最大消息id
				};
				this.conversations.push(conv);
				this.conversationMap.set(key, conv);
				await getDB().saveConversation(toRaw(conv));
			}
		},
		_findExistingActiveIndex(m) {
			return this.messages.findIndex(item => {
				if (item.type == MESSAGE_TYPE.TIP_TIME) return false;
				if (m.localId && item.localId == m.localId) return true;
				if (m.id && m.id > 0 && item.id == m.id) return true;
				if (m.seqNo && m.seqNo > 0 && item.seqNo == m.seqNo && item.id && item.id > 0) return true;
				return false;
			});
		},
		_repositionActiveMessage(idx) {
			const item = this.messages[idx];
			if (!item || !item.id || !item.seqNo || item.type == MESSAGE_TYPE.TIP_TIME) {
				return;
			}
			let targetIdx = idx;
			while (targetIdx > 0) {
				const prev = this.messages[targetIdx - 1];
				if (prev.type == MESSAGE_TYPE.TIP_TIME) {
					targetIdx--;
					continue;
				}
				if (prev.id && prev.id > 0 && prev.seqNo && prev.seqNo > item.seqNo) {
					targetIdx--;
				} else {
					break;
				}
			}
			if (targetIdx !== idx) {
				this.messages.splice(idx, 1);
				this.messages.splice(targetIdx, 0, item);
			}
		},
		_mergeIntoActiveMessages(convKey, conv, m) {
			if (!this.isActive(convKey) || this.hasMoreNextMessage) {
				return false;
			}
			if (m.deleted || m.status == MESSAGE_STATUS.RECALL || m.type == MESSAGE_TYPE.RECALL) {
				return false;
			}
			const existingIdx = this._findExistingActiveIndex(m);
			if (existingIdx >= 0) {
				Object.assign(this.messages[existingIdx], m);
				this._repositionActiveMessage(existingIdx);
				return false;
			}
			const seqNo = Number(m.seqNo || 0);
			let insertIdx = this.messages.length;
			if (seqNo > 0 && m.id && m.id > 0) {
				for (let i = this.messages.length - 1; i >= 0; i--) {
					const cur = this.messages[i];
					if (cur.type == MESSAGE_TYPE.TIP_TIME) continue;
					const curSeq = Number(cur.seqNo || 0);
					if (cur.id && cur.id > 0 && curSeq > 0) {
						if (curSeq > seqNo) {
							insertIdx = i;
						} else {
							break;
						}
					}
				}
			}
			if (insertIdx === this.messages.length) {
				if (!conv.lastTimeTip || (conv.lastTimeTip < m.sendTime - 600 * 1000)) {
					conv.lastTimeTip = m.sendTime;
					const timeTipMessage = {
						convKey: conv.key,
						localId: nextSnowflakeId(),
						sendTime: m.sendTime,
						type: MESSAGE_TYPE.TIP_TIME,
					};
					this.messages.push(timeTipMessage);
				}
				this.messages.push(m);
			} else {
				this.messages.splice(insertIdx, 0, m);
			}
			const committedMax = Number(conv.continuousSeqNo || conv.maxSeqNo || 0);
			if (committedMax > this.maxSeqNo) {
				this.maxSeqNo = committedMax;
			}
			return true;
		},
		async _handleDuplicateMessage(convKey, m) {
			let existing = null;
			if (m.id && m.id > 0) {
				existing = await getDB().findMessageById(convKey, m.id);
			}
			if (!existing && m.localId) {
				existing = await getDB().findMessageByLocalId(m.localId);
			}
			if (!existing) {
				return;
			}
			const isAlreadyRecalledTip = existing.type == MESSAGE_TYPE.TIP_TEXT && m.type != MESSAGE_TYPE.TIP_TEXT;
			const nextStatus = Number(m.status ?? -10);
			const curStatus = Number(existing.status ?? -10);
			let changed = false;
			if (!existing.id && m.id) {
				existing.id = m.id;
				changed = true;
			}
			if ((!existing.seqNo || existing.seqNo <= 0) && m.seqNo) {
				existing.seqNo = m.seqNo;
				changed = true;
			}
			if (!isAlreadyRecalledTip && nextStatus > curStatus) {
				existing.status = m.status;
				changed = true;
			}
			if (m.deleted && !existing.deleted) {
				existing.deleted = true;
				changed = true;
			}
			if (m.readedCount != null && m.readedCount > (existing.readedCount || 0)) {
				existing.readedCount = m.readedCount;
				changed = true;
			}
			if (m.receiptOk && !existing.receiptOk) {
				existing.receiptOk = true;
				changed = true;
			}
			if (changed) {
				await getDB().saveMessage(toRaw(existing));
				if (this.isActive(convKey)) {
					const idx = this._findExistingActiveIndex(existing);
					if (idx >= 0) {
						Object.assign(this.messages[idx], existing);
					}
				}
			}
		},
		async _matchAndConfirmLocalSending(convKey, m) {
			if (!m.localId) {
				return false;
			}
			let localMsg = this.messages.find(item => item.localId == m.localId);
			if (!localMsg) {
				localMsg = await getDB().findMessageByLocalId(m.localId);
			}
			if (!localMsg || (localMsg.id && localMsg.id > 0 && localMsg.status != MESSAGE_STATUS.SENDING)) {
				return false;
			}
			Object.assign(localMsg, m, { convKey, selfSend: true });
			await getDB().saveMessage(toRaw(localMsg));
			if (this.isActive(convKey)) {
				const idx = this._findExistingActiveIndex(localMsg);
				if (idx >= 0) {
					Object.assign(this.messages[idx], localMsg);
					this._repositionActiveMessage(idx);
				}
			}
			return true;
		},
		async _applyCommittedBatch(convKey, entries) {
			const conv = this.conversationMap.get(convKey);
			if (!conv || !entries.length) {
				return;
			}
			const userId = useUserStore(pinia).userInfo.id;
			const persistMessages = [];
			const batchById = new Map();
			const newlyInsertedVisible = [];
			let hasRecallOrNormal = false;
			const lastSource = entries[entries.length - 1].source;

			for (const entry of entries) {
				const m = entry.message;
				m.convKey = conv.key;
				if (m.selfSend == null && m.sendId != null && userId != null) {
					m.selfSend = m.sendId == userId;
				}
				if (entry.alreadyApplied) {
					if (!m.deleted && m.status != MESSAGE_STATUS.RECALL && m.type != MESSAGE_TYPE.RECALL) {
						conv.lastContent = messageUtil.previewContent(m);
						conv.lastSendTime = m.sendTime;
						conv.optTime = m.sendTime;
						conv.sendNickName = m.selfSend ? '' : m.sendNickName;
					}
					if (m.id && m.id > 0) {
						batchById.set(m.id, m);
					}
					continue;
				}

				if (m.type == MESSAGE_TYPE.RECALL) {
					hasRecallOrNormal = true;
					let recallMessageId = 0;
					let recallMessageTip = '';
					try {
						const payload = JSON.parse(m.content || '{}');
						recallMessageId = Number(payload.id || 0);
						recallMessageTip = payload.tip || '';
					} catch (e) {
						// 忽略异常载荷，撤回指令本身入库保持 seqNo 连续
					}
					if (recallMessageId > 0) {
						recordRecalledTip(convKey, recallMessageId, recallMessageTip, userId);
						let recalled = batchById.get(recallMessageId);
						if (!recalled) {
							recalled = await getDB().findMessageById(convKey, recallMessageId);
						}
						if (recalled) {
							recalled.status = MESSAGE_STATUS.PENDING;
							recalled.content = recallMessageTip;
							recalled.type = MESSAGE_TYPE.TIP_TEXT;
							if (!batchById.has(recallMessageId)) {
								persistMessages.push(toRaw(recalled));
								batchById.set(recallMessageId, recalled);
							}
						}
						if (conv.lastAtMessageId == recallMessageId) {
							conv.atMe = false;
							conv.atAll = false;
							conv.lastAtMessageId = -1;
						}
						if (this.isActive(convKey)) {
							this.messages.forEach(m1 => {
								if (m1.id == recallMessageId) {
									m1.status = MESSAGE_STATUS.PENDING;
									m1.content = recallMessageTip;
									m1.type = MESSAGE_TYPE.TIP_TEXT;
								}
							});
						}
					}
					conv.lastContent = messageUtil.previewTip(recallMessageTip);
					conv.lastSendTime = m.sendTime;
					conv.optTime = m.sendTime;
					conv.sendNickName = '';
					if (!m.selfSend && m.status != MESSAGE_STATUS.READED) {
						conv.unreadCount++;
					}
					persistMessages.push(toRaw(m));
					continue;
				}

				// P1-04 & P1-R08：在途原消息若在撤回指令之后到达，按账号+会话键+消息 ID 拦截并用撤回提示覆盖
				if (m.id) {
					applyRecalledTipIfPresent(m, convKey, userId);
				}

				if (m.id && m.id > 0) {
					const existedInDb = await getDB().findMessageById(convKey, m.id);
					if (existedInDb) {
						await this._handleDuplicateMessage(convKey, m);
						batchById.set(m.id, existedInDb);
						continue;
					}
				}

				hasRecallOrNormal = true;
				if (m.id && m.id > 0) {
					batchById.set(m.id, m);
				}

				if (!m.deleted && m.status != MESSAGE_STATUS.RECALL) {
					conv.lastContent = messageUtil.previewContent(m);
					conv.lastSendTime = m.sendTime;
					conv.optTime = m.sendTime;
					conv.sendNickName = m.selfSend ? '' : m.sendNickName;
				}

				if (!m.selfSend && !m.deleted && m.status != MESSAGE_STATUS.READED &&
					m.status != MESSAGE_STATUS.RECALL && m.type != MESSAGE_TYPE.TIP_TEXT) {
					conv.unreadCount++;
				}

				if (!m.selfSend && !m.deleted && m.atUserIds && m.status != MESSAGE_STATUS.READED
					&& m.status != MESSAGE_STATUS.RECALL) {
					if (m.atUserIds.indexOf(userId) >= 0) {
						conv.atMe = true;
						conv.lastAtMessageId = m.id;
					}
					if (m.atUserIds.indexOf(-1) >= 0) {
						conv.atAll = true;
						conv.lastAtMessageId = m.id;
					}
				}

				persistMessages.push(toRaw(m));
				const insertedToActive = this._mergeIntoActiveMessages(convKey, conv, m);
				if (insertedToActive) {
					newlyInsertedVisible.push(m);
					if (!this.isInBottom) {
						this.newMessageSize++;
					}
				}
			}

			if (persistMessages.length > 0) {
				await getDB().saveConversationAndMessage([toRaw(conv)], persistMessages);
			} else if (hasRecallOrNormal || entries.some(e => e.alreadyApplied)) {
				await getDB().saveConversation(toRaw(conv));
			}

			if (this.isActive(convKey)) {
				if (this.isInBottom && this.messages.length > 100) {
					await this.resetMessages(convKey);
				}
				if (newlyInsertedVisible.length > 0) {
					uni.$emit("newMessage", newlyInsertedVisible[newlyInsertedVisible.length - 1]);
				}
			}

			if (persistMessages.length > 0 && onCommittedAudioHook) {
				onCommittedAudioHook(convKey, persistMessages, lastSource);
			}
		},
		async receiveMessage(convKey, m, opts) {
			await ensureCoordinator(this).enqueueMessage(convKey, m, opts);
		},
		async mergeOfflineMessages(convKey, list, opts) {
			await ensureCoordinator(this).mergeOfflineBatch(convKey, list, opts);
		},
		async syncConversationGap(convKey, opts) {
			await ensureCoordinator(this).syncConversationGap(convKey, opts);
		},
		async verifyConversationsTail(convKeys, force = false) {
			await ensureCoordinator(this).verifyTails(convKeys, { force });
		},
		async verifyConversationTail(convKey, force = false) {
			await ensureCoordinator(this).verifyTails([convKey], { force });
		},
		async recoverAfterReconnect() {
			const recentKeys = this.conversations.slice(0, 50).map(c => c.key);
			if (this.activeConversation && !recentKeys.includes(this.activeConversation.key)) {
				recentKeys.unshift(this.activeConversation.key);
			}
			await ensureCoordinator(this).recoverAfterReconnect(recentKeys);
		},
		async insertMessage(convKey, m) {
			await this.receiveMessage(convKey, m, { source: 'realtime' });
		},
		async updateMessage(convKey, m) {
			const conv = this.conversationMap.get(convKey);
			if (!conv) return;
			// 查询原消息
			let message = this.messages.find(m1 => m.localId == m1.localId);
			if (!message && m.localId) {
				message = await getDB().findMessageByLocalId(m.localId);
			}
			if (!message && m.id && m.id > 0) {
				message = await getDB().findMessageById(convKey, m.id);
			}
			if (!message) {
				if (m.id && m.seqNo) {
					await this.receiveMessage(convKey, m, { source: 'self' });
				}
				return;
			}
			const wasUnconfirmed = !message.id || message.id <= 0 || message.status == MESSAGE_STATUS.SENDING;
			// 通过属性拷贝的方式对字段更新
			Object.assign(message, m);
			await getDB().saveMessage(toRaw(message));
			if (this.isActive(convKey)) {
				const idx = this._findExistingActiveIndex(message);
				if (idx >= 0) {
					Object.assign(this.messages[idx], message);
					this._repositionActiveMessage(idx);
				}
			}
			// 发送成功拿到服务端 id 与 seqNo 后，经协调器推进连续序号并检测前置缺口
			if (m.id && m.seqNo && (wasUnconfirmed || Number(m.seqNo) > Number(conv.continuousSeqNo || 0))) {
				await this.receiveMessage(convKey, message, { alreadyApplied: true, source: 'self' });
			} else if (m.id && m.seqNo) {
				conv.maxMessageId = Math.max(conv.maxMessageId, m.id);
				conv.maxSeqNo = Math.max(conv.maxSeqNo, m.seqNo);
				await getDB().saveConversation(toRaw(conv));
			}
		},
		async deleteMessage(convKey, m) {
			// 删除旧消息
			await getDB().deleteMessageByLocalId(m.localId);
			if (this.isActive(convKey)) {
				for (let idx in this.messages) {
					// 已经发送成功的，根据id删除
					if (this.messages[idx].localId == m.localId) {
						this.messages.splice(idx, 1);
						break;
					}
				}
			}
			// 清空lastContent
			const conv = this.conversationMap.get(convKey)
			if (m.id && m.id == conv.maxMessageId) {
				conv.lastContent = '';
				conv.sendNickName = '';
				await getDB().saveConversation(toRaw(conv))
			}
		},
		// 重置消息到底部30条（以连续水位线为展示上界，避免未闭环乱序消息提前泄露）
		async resetMessages(convKey) {
			this.setIsInBottom(true);
			const conv = this.conversationMap.get(convKey);
			const displayMax = conv.continuousSeqNo && conv.continuousSeqNo > 0 ? conv.continuousSeqNo : conv.maxSeqNo;
			this.minSeqNo = 0;
			this.maxSeqNo = displayMax;
			this.hasMoreLastMessage = true;
			const size = 30;
			if (this.isActive(convKey) && !this.hasMoreNextMessage && this.messages.length) {
				// 消息已在内存里，就不去db查询了，降低并发压力
				const minSeqNo = Math.max(1, conv.minSeqNo, displayMax - size + 1);
				const idx = this.messages.findIndex(m => m.seqNo == minSeqNo);
				if (idx >= 0) {
					this.messages.splice(0, idx);
					this.minSeqNo = minSeqNo;
					return;
				}
			}
			// 多加1是为了查询时修正边界值
			if (!historySkipRangeMap.has(convKey) && getDB().loadConvSkipRanges) {
				const cachedSkips = await getDB().loadConvSkipRanges(convKey);
				if (cachedSkips && cachedSkips.length) {
					historySkipRangeMap.set(convKey, cachedSkips);
					ensureCoordinator(this).hydrateSkipRanges(convKey, cachedSkips);
				}
			}
			this.minSeqNo = displayMax + 1;
			this.hasMoreNextMessage = false;
			this.messages = [];
			await this.loadLastPageMessage(convKey, size);
			if (conv.maxSeqNo > normalizeContinuousSeqNo(conv)) {
				this.syncConversationGap(convKey);
			}
		},
		// 拉取上一页消息
		async loadLastPageMessage(convKey, size) {
			if (!this.isActive(convKey)) {
				return;
			}
			// 防止滚动事件重复触发导致重复拉取
			if (this.loadingMessage || !this.hasMoreLastMessage) {
				return;
			}
			const conv = this.conversationMap.get(convKey);
			const minSeqNo = Math.max(1, conv.minSeqNo, this.minSeqNo - size);
			const maxSeqNo = this.minSeqNo - 1;
			if (maxSeqNo < minSeqNo) {
				this.hasMoreLastMessage = false;
				return;
			}
			this.loadingMessage = true;
			let messages = await getDB().findPageMessage(convKey, minSeqNo, maxSeqNo);
			messages = await this.reloadSendingMessage(convKey, messages);
			messages = await this.reloadMissMessage(convKey, minSeqNo, maxSeqNo, messages);
			this.refreshAtMessage(convKey, messages);
			this.hasMoreLastMessage = minSeqNo > 1 && messages.length > 0;
			messages = this.filterInvalidMessage(convKey, messages);
			messages = this.appendTimeTipMessage(convKey, messages);
			const scrollLocalId = this.messages.length ? this.messages[0].localId : "";
			this.messages.unshift(...messages);
			this.minSeqNo = minSeqNo;
			this.loadingMessage = false;
			// 如果上方已无可拉取的消息，标记最小消息序号，避免下次重复拉取
			if (!this.hasMoreLastMessage) {
				await this.refreshMinSeqNo(convKey);
			}
			// 防止用户删除了过多消息导致滚动条不出来
			if (this.messages.length < 20) {
				await this.loadLastPageMessage(convKey, 30);
				return;
			}
			if (scrollLocalId) {
				// 恢复滚动条的位置,防止滚动条定格在顶部，不能一直往上滚
				if (uni.getSystemInfoSync().platform == 'ios') {
					// ios需要一点延时，否则没有效果
					nextTick(() => this.scrollToMessage(scrollLocalId))
				} else {
					//  #ifndef H5
					// 安卓不加延时，否则页面会闪烁
					this.scrollToMessage(scrollLocalId);
					// #endif
				}
			}
		},
		// 拉取下一页消息
		async loadNextPageMessage(convKey, size) {
			if (!this.isActive(convKey)) {
				return;
			}
			// 防止滚动事件重复触发导致重复拉取
			if (this.loadingMessage || !this.hasMoreNextMessage) {
				return;
			}
			const conv = this.conversationMap.get(convKey);
			const minSeqNo = Math.min(conv.maxSeqNo, this.maxSeqNo + 1);
			const maxSeqNo = Math.min(conv.maxSeqNo, this.maxSeqNo + size);
			this.loadingMessage = true;
			let messages = await getDB().findPageMessage(convKey, minSeqNo, maxSeqNo);
			messages = await this.reloadSendingMessage(convKey, messages);
			messages = await this.reloadMissMessage(convKey, minSeqNo, maxSeqNo, messages);
			this.refreshAtMessage(convKey, messages);
			this.hasMoreNextMessage = maxSeqNo < conv.maxSeqNo && messages.length > 0;
			messages = this.filterInvalidMessage(convKey, messages);
			messages = this.appendTimeTipMessage(convKey, messages);
			this.messages.push(...messages);
			this.maxSeqNo = maxSeqNo;
			this.loadingMessage = false;
			// 防止用户删除了过多消息导致滚动条不出来
			if (this.messages.length < 20) {
				await this.loadNextPageMessage(convKey, 30);
			}
		},
		// 定位消息
		async locateToMessage(convKey, message) {
			if (!this.isActive(convKey)) {
				return;
			}
			const conv = this.conversationMap.get(convKey);
			// 向下取20条,向上取3条
			const maxSeqNo = Math.min(conv.maxSeqNo, message.seqNo + 20);
			const minSeqNo = Math.max(1, conv.minSeqNo, maxSeqNo - 23);
			this.loadingMessage = true;
			let messages = await getDB().findPageMessage(convKey, minSeqNo, maxSeqNo);
			messages = await this.reloadSendingMessage(convKey, messages);
			messages = await this.reloadMissMessage(convKey, minSeqNo, maxSeqNo, messages);
			this.refreshAtMessage(convKey, this.messages);
			this.hasMoreLastMessage = minSeqNo > 1 && messages.length > 0;
			this.hasMoreNextMessage = maxSeqNo < conv.maxSeqNo && messages.length > 0;
			messages = this.filterInvalidMessage(convKey, messages);
			messages = this.appendTimeTipMessage(convKey, messages);
			this.maxSeqNo = maxSeqNo;
			this.minSeqNo = minSeqNo;
			this.messages = messages;
			this.loadingMessage = false;
			// 防止用户删除了过多消息导致滚动条不出来
			if (this.messages.length < 20) {
				await this.loadLastPageMessage(convKey, 20);
				await this.loadNextPageMessage(convKey, 20);
			}
		},
		// 拉取正在发送中的消息
		async reloadSendingMessage(convKey, localMessages) {
			const conv = this.conversationMap.get(convKey);
			// 用户如果在消息发送过程中退出，消息会永远处于发送中状态，这里从服务器重新拉取这部分消息
			const sendingMessages = localMessages.filter(m => m.status == MESSAGE_STATUS.SENDING);
			if (!sendingMessages.length) {
				return localMessages;
			}
			let messages = [];
			const ids = sendingMessages.map(m => m.localId);
			if (conv.type == CONVERSATION_TYPE.PRIVATE) {
				messages = await http({
					url: '/message/private/history',
					method: 'post',
					data: {
						friendId: conv.targetId,
						localIds: ids
					}
				});
			} else {
				messages = await http({
					url: '/message/group/history',
					method: 'post',
					data: {
						groupId: conv.targetId,
						localIds: ids
					}
				});
			}
			const userId = useUserStore(pinia).userInfo.id;
			messages.forEach(m => {
				m.convKey = convKey;
				m.selfSend = m.sendId == userId;
				conv.maxMessageId = Math.max(conv.maxMessageId, m.id);
				conv.maxSeqNo = Math.max(conv.maxSeqNo, m.seqNo);
			});
			const saveMessages = []
			for (let idx in sendingMessages) {
				const localMessage = sendingMessages[idx];
				const message = messages.find(m => m.localId == localMessage.localId);
				if (message) {
					Object.assign(localMessage, message);
				} else {
					// 没拉取到这条消息，说明没发成功
					localMessage.status = MESSAGE_STATUS.FAILED;
				}
				saveMessages.push(localMessage);
			}
			await getDB().saveConversationAndMessage([toRaw(conv)], saveMessages);
			return localMessages;
		},
		// 从服务器拉取丢失的历史消息（复用 /sync 确认合法跳过区间和有效同步起点）
		async reloadMissMessage(convKey, minSeqNo, maxSeqNo, localMessages) {
			const conv = this.conversationMap.get(convKey);
			// 如果没有缺失的数据直接返回
			if (conv.maxSeqNo <= 0 || !this.existMissMessage(localMessages, minSeqNo, maxSeqNo, convKey)) {
				return localMessages;
			}
			const userId = useUserStore(pinia).userInfo.id;
			let messages = [];
			try {
				const includeBaseline = !conv.minSeqNo || minSeqNo <= 1;
				const isPrivate = conv.type == CONVERSATION_TYPE.PRIVATE;
				const syncRes = await http({
					url: isPrivate ? '/message/private/sync' : '/message/group/sync',
					method: 'post',
					silent: true,
					data: isPrivate
						? { friendId: conv.targetId, fromSeqNo: minSeqNo, toSeqNo: maxSeqNo, limit: 100, includeBaseline }
						: { groupId: conv.targetId, fromSeqNo: minSeqNo, toSeqNo: maxSeqNo, limit: 100, includeBaseline }
				});
				messages = (syncRes && syncRes.messages) || [];
				if (syncRes && syncRes.confirmed !== false && syncRes.skipRanges && syncRes.skipRanges.length) {
					const merged = mergeSkipRanges(historySkipRangeMap.get(convKey) || [], syncRes.skipRanges, 1);
					historySkipRangeMap.set(convKey, merged);
					if (getDB().saveConvSkipRanges) {
						await getDB().saveConvSkipRanges(convKey, merged);
					}
				}
				if (syncRes && syncRes.syncStartSeqNo && syncRes.syncStartSeqNo > conv.minSeqNo) {
					conv.minSeqNo = syncRes.syncStartSeqNo;
				}
				if (syncRes && syncRes.serverMaxSeqNo && syncRes.serverMaxSeqNo > conv.maxSeqNo) {
					conv.maxSeqNo = syncRes.serverMaxSeqNo;
				}
			} catch (e) {
				// 降级兜底到旧 history 接口
				if (conv.type == CONVERSATION_TYPE.PRIVATE) {
					messages = await http({
						url: '/message/private/history',
						method: 'post',
						data: {
							friendId: conv.targetId,
							minSeqNo: minSeqNo,
							maxSeqNo: maxSeqNo
						}
					});
				} else {
					messages = await http({
						url: '/message/group/history',
						method: 'post',
						data: {
							groupId: conv.targetId,
							minSeqNo: minSeqNo,
							maxSeqNo: maxSeqNo
						}
					});
				}
			}
			const saveMessages = [];
			messages.forEach(m => {
				m.convKey = convKey;
				m.selfSend = m.sendId == userId;
				conv.maxMessageId = Math.max(conv.maxMessageId, m.id);
				conv.maxSeqNo = Math.max(conv.maxSeqNo, m.seqNo);
				// 只保存新拉到的消息,不能直接覆盖旧消息,否则被撤回的消息提示语会被覆盖
				if (!localMessages.some(localMessage => localMessage.id == m.id)) {
					saveMessages.push(m);
				}
			});
			if (!saveMessages.length) {
				await getDB().saveConversation(toRaw(conv));
				return localMessages;
			}
			await getDB().saveConversationAndMessage([toRaw(conv)], saveMessages);
			// 合并消息并按 seqNo 升序排列
			const messageMap = new Map();
			localMessages.forEach(m => messageMap.set(m.localId, m));
			saveMessages.forEach(m => messageMap.set(m.localId, m));
			return Array.from(messageMap.values()).sort(compareMessages);
		},
		filterInvalidMessage(convKey, localMessages) {
			// 排除已经删除或撤回的消息
			return localMessages.filter(m => !m.deleted && m.status != MESSAGE_STATUS.RECALL &&
				m.type != MESSAGE_TYPE.RECALL);
		},
		appendTimeTipMessage(convKey, localMessages) {
			const messages = [];
			let lastTimeTip = 0;
			localMessages.forEach(m => {
				if (!m.deleted && m.sendTime - lastTimeTip > 600 * 1000) {
					const timeTipMessage = {
						localId: nextSnowflakeId(),
						convKey: convKey,
						sendTime: m.sendTime,
						type: MESSAGE_TYPE.TIP_TIME,
					};
					messages.push(timeTipMessage);
					lastTimeTip = m.sendTime;
				}
				messages.push(m);
			})
			return messages;
		},
		async recallMessage(convKey, message) {
			const conv = this.conversationMap.get(convKey);
			if (!conv) return;
			if (message.id && message.seqNo) {
				await this.receiveMessage(convKey, message, { source: 'realtime' });
				return;
			}
			await this._applyCommittedBatch(convKey, [{ message, alreadyApplied: false, source: 'realtime' }]);
		},
		async remove(convKey) {
			if (coordinatorInstance) {
				coordinatorInstance.resetConversation(convKey);
			}
			historySkipRangeMap.delete(convKey);
			const idx = this.findIdx(convKey);
			this.conversations.splice(idx, 1);
			this.conversationMap.delete(convKey);
			if (this.isActive(convKey)) {
				this.activeConversation = null;
				this.messages = []
			}
			await getDB().deleteMessageByConvKey(convKey);
			await getDB().deleteConversationByKey(convKey);
		},
		async cleanMessage(convKey) {
			if (coordinatorInstance) {
				coordinatorInstance.resetConversation(convKey);
			}
			historySkipRangeMap.delete(convKey);
			const conv = this.conversationMap.get(convKey);
			conv.lastContent = '';
			conv.unreadCount = 0;
			conv.atMe = false;
			conv.atAll = false;
			conv.lastAtMessageId = -1;
			conv.sendNickName = '';
			conv.continuousSeqNo = Math.max(Number(conv.continuousSeqNo || 0), Number(conv.maxSeqNo || 0));
			conv.minSeqNo = conv.continuousSeqNo + 1;
			if (this.isActive(convKey)) {
				this.messages = []
			}
			await getDB().deleteMessageByConvKey(convKey);
			await getDB().saveConversation(toRaw(conv));
		},
		async setDnd(convKey, isDnd) {
			const conv = this.conversationMap.get(convKey);
			if (!conv) return;
			conv.isDnd = isDnd;
			await getDB().saveConversation(toRaw(conv));
		},
		async setTop(convKey, isTop) {
			const conv = this.conversationMap.get(convKey);
			if (!conv) return;
			conv.isTop = isTop;
			await this.moveTop(convKey);
			await getDB().saveConversation(toRaw(conv));
		},
		async moveTop(convKey) {
			const idx = this.findIdx(convKey);
			const conv = this.conversationMap.get(convKey);
			const insertIdx = conv.isTop ? 0 : this.findTopSize();
			if (idx != insertIdx) {
				this.conversations.splice(idx, 1);
				this.conversations.splice(insertIdx, 0, conv);
				conv.optTime = new Date().getTime();
				await getDB().saveConversation(toRaw(conv));
			}
		},
		async readedMessage(convKey, messageId) {
			const conv = this.conversationMap.get(convKey);
			// 没传messageId就是整个会话已读
			messageId = messageId || conv.maxMessageId;
			if (conv && conv.maxReadedId < messageId) {
				conv.maxReadedId = Math.min(conv.maxMessageId, messageId);
				await getDB().saveConversation(toRaw(conv));
			}
		},
		async resetUnreadCount(convKey) {
			const conv = this.conversationMap.get(convKey);
			if (conv) {
				conv.unreadCount = 0;
				await getDB().saveConversation(toRaw(conv));
			}
		},
		async resetAtMessage(convKey) {
			const conv = this.conversationMap.get(convKey);
			if (conv) {
				conv.atAll = false;
				conv.atMe = false;
				conv.lastAtMessageId = -1;
				await getDB().saveConversation(toRaw(conv));
			}
		},
		async refreshAtMessage(convKey, readedMessages) {
			const conv = this.conversationMap.get(convKey);
			if (!conv.atAll && !conv.atMe) {
				return;
			}
			if (readedMessages.some(m => m.id == conv.lastAtMessageId)) {
				await this.resetAtMessage(convKey);
			}
		},
		async updateFromFriend(friend) {
			const conv = this.findByFriend(friend.id);
			// 更新会话中的昵称和头像
			if (conv && (conv.headImage != friend.headImage ||
					conv.showName != friend.nickName)) {
				conv.headImage = friend.headImage;
				conv.showName = friend.nickName;
				await getDB().saveConversation(toRaw(conv));
			}
		},
		async updateFromUser(user) {
			const conv = this.findByFriend(user.id);
			// 更新会话中的昵称和头像
			if (conv && (conv.headImage != user.headImageThumb ||
					conv.showName != user.nickName)) {
				conv.headImage = user.headImageThumb;
				conv.showName = user.nickName;
				await getDB().saveConversation(toRaw(conv));
			}
		},
		async updateFromGroup(group) {
			const conv = this.findByGroup(group.id);
			if (conv && (conv.headImage != group.headImageThumb ||
					conv.showName != group.showGroupName)) {
				// 更新会话中的群名称和头像
				conv.headImage = group.headImageThumb;
				conv.showName = group.showGroupName;
				await getDB().saveConversation(toRaw(conv));
			}
		},
		async refreshMinSeqNo(convKey) {
			const conv = this.conversationMap.get(convKey);
			for (const m of this.messages) {
				if (m.seqNo) {
					conv.minSeqNo = m.seqNo;
					await getDB().saveConversation(toRaw(conv));
					break;
				}
			}
		},
		setDraftText(convKey, draftText) {
			const conv = this.conversationMap.get(convKey);
			conv.draftText = draftText;
		},
		setEditorDraft(convKey, draft) {
			this.editorDraftMap.set(convKey, draft);
		},
		getEditorDraft(convKey) {
			return this.editorDraftMap.get(convKey);
		},
		setLoading(loading) {
			this.loading = loading;
		},
		refreshDnd() {
			// 更新会话置顶和免打扰状态
			const friendStore = useFriendStore(pinia);
			const groupStore = useGroupStore(pinia);
			this.conversations.forEach(conv => {
				if (conv.type == CONVERSATION_TYPE.PRIVATE) {
					const friend = friendStore.findFriend(conv.targetId);
					if (friend) {
						conv.isDnd = friend.isDnd;
						conv.isTop = friend.isTop;
					}
				} else if (conv.type == CONVERSATION_TYPE.GROUP) {
					const group = groupStore.findGroup(conv.targetId);
					if (group) {
						conv.isDnd = group.isDnd;
						conv.isTop = group.isTop;
					}
				}
			})
		},
		startSortTimer() {
			this.sort();
			this.sortTimer && clearInterval(this.sortTimer);
			this.sortTimer = setInterval(() => this.sort(), 1000)
		},
		sort() {
			this.conversations.sort((conv1, conv2) => {
				if (conv1.isTop && !conv2.isTop) {
					return -1;
				} else if (conv2.isTop && !conv1.isTop) {
					return 1;
				} else {
					return conv2.optTime - conv1.optTime
				}
			});
		},
		scrollToMessage(localId) {
			// scrollMessageLocalId放在pinia管理，是因为和messages同步处理可以减少页面闪烁的情况
			if (this.scrollMessageLocalId != localId) {
				this.scrollMessageLocalId = localId;
			} else {
				// scrollMessageLocalId的值必须要有变化，滚动条才会移动
				this.scrollMessageLocalId = "";
				nextTick(() => this.scrollMessageLocalId = localId);
			}
		},
		existMissMessage(messages, minSeqNo, maxSeqNo, convKey) {
			const knownSkips = convKey ? (historySkipRangeMap.get(convKey) || []) : [];
			for (let i = minSeqNo; i <= maxSeqNo; i++) {
				if (findSkipRange(knownSkips, i)) {
					continue;
				}
				if (!messages.some(m => m.id && m.seqNo == i)) {
					return true;
				}
			}
			return false;
		},
		clear() {
			if (coordinatorInstance) {
				coordinatorInstance.clearAll();
			}
			historySkipRangeMap.clear();
			recalledMessageTips.clear();
			this.activeConversation = null;
			this.conversations = [];
			this.conversationMap.clear();
			this.messages = [];
			this.loading = true;
		},
		async loadConversations() {
			const conversations = await getDB().loadAllConversations();
			this.init(conversations || []);
		}
	},
	getters: {
		findIdx: (state) => (convKey) => {
			for (let idx in state.conversations) {
				if (state.conversations[idx].key == convKey) {
					return idx
				}
			}
			return -1;
		},
		findTopSize: (state) => () => {
			return state.conversations.filter(conv => conv.isTop).length;
		},
		findMaxMessageId: (state) => (type) => {
			let maxId = 0;
			state.conversations.forEach(conv => {
				if (conv.maxMessageId && conv.type == type) {
					maxId = Math.max(maxId, conv.maxMessageId)
				}
			});
			return maxId;
		},
		findMaxSeqNo: (state) => (type) => {
			let maxSeqNo = 0;
			state.conversations.forEach(conv => {
				if (conv.maxSeqNo && conv.type == type) {
					maxSeqNo = Math.max(maxSeqNo, conv.maxSeqNo)
				}
			});
			return maxSeqNo;
		},
		findByFriend: (state) => (friendId) => {
			const convKey = getDB().buildConversationKey(CONVERSATION_TYPE.PRIVATE, friendId);
			return state.conversationMap.get(convKey);
		},
		findByGroup: (state) => (groupId) => {
			const convKey = getDB().buildConversationKey(CONVERSATION_TYPE.GROUP, groupId);
			return state.conversationMap.get(convKey);
		},
		isActive: (state) => (convKey) => {
			return state.activeConversation && state.activeConversation.key == convKey;
		},
		clone: (o) => {
			return JSON.parse(JSON.stringify(o));
		}
	}
});
