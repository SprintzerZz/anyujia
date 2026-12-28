import { defineStore } from 'pinia';
import { ref } from 'vue';
import { historyPrivateMessage, syncPrivateMessage } from '@/api/privateMessage';
import { historyGroupMessage, syncGroupMessage } from '@/api/groupMessage';
import { checkMessageTail, reportReorderMetrics } from '@/api/messageSync';
import type { UserVO } from '@/api/user/types';
import { getDB } from '@/db';
import { useUserStore } from '@/stores/user';
import { useFriendStore } from '@/stores/friend';
import type { FriendVO } from '@/api/friend/types';
import { useGroupStore } from '@/stores/group';
import type { GroupVO } from '@/api/group/types';
import { MESSAGE_TYPE, MESSAGE_STATUS, CONVERSATION_TYPE } from '@/utils/enums';
import { previewContent, previewTip } from '@/utils/messageUtil';
import eventBus from '@/utils/eventBus';
import {
  MessageReorderCoordinator,
  compareMessages,
  findSkipRange,
  mergeSkipRanges,
  normalizeContinuousSeqNo,
  type CommittedMessageEntry,
  type MessageSource
} from '@/utils/messageReorder';
import nextSnowflakeId from '@/utils/snowflake';
import type { ChatInfo, ChatMessage, Conversation, SeqRange } from '@/types';

export const useChatStore = defineStore('chat', () => {
  const activeConversation = ref<Conversation>(); // 当前选中的会话
  const conversations = ref<Conversation[]>([]); // 全部会话列表
  const conversationMap = ref(new Map<string, Conversation>()); // 全部会话map
  const loading = ref(true); // 是否正在加载离线消息
  const loadingMessage = ref(false); // 是否正在从本地数据库拉取消息
  const messages = ref<ChatMessage[]>([]); // 当前会话展示的消息列表
  const hasMoreLastMessage = ref(true); // 当前会话是否还有更多上翻消息
  const hasMoreNextMessage = ref(false); // 当前会话是否还有更多下翻消息
  const isInBottom = ref(true); // 滚动条是否在消息底部
  const newMessageSize = ref(0); // 新消息数量
  const minSeqNo = ref(0); // 最小消息序号
  const maxSeqNo = ref(0); // 最大消息序号
  const pendingLocateMessage = ref<ChatMessage>(); // 待定位消息
  let sortTimer: ReturnType<typeof setInterval> | null = null;
  // 历史分页已确认可跳过的区间缓存，避免上翻时反复请求合法缺口
  const historySkipRangeMap = new Map<string, SeqRange[]>();
  let onCommittedAudioHook: ((convKey: string, messages: ChatMessage[], source: MessageSource) => void) | null = null;

  const setOnCommittedAudioHook = (
    hook: ((convKey: string, messages: ChatMessage[], source: MessageSource) => void) | null
  ) => {
    onCommittedAudioHook = hook;
  };

  // 兼容历史数据缺失的字段
  const normalizeConversation = (conv: Conversation) => {
    conv.showName = conv.showName ?? '';
    conv.optTime = conv.optTime ?? 0;
    conv.unreadCount = conv.unreadCount ?? 0;
    conv.lastAtMessageId = conv.lastAtMessageId ?? -1;
    conv.lastTimeTip = conv.lastTimeTip ?? 0;
    conv.maxMessageId = conv.maxMessageId ?? 0;
    conv.minSeqNo = conv.minSeqNo ?? 0;
    conv.maxSeqNo = conv.maxSeqNo ?? 0;
    normalizeContinuousSeqNo(conv);
    conv.maxReadedId = conv.maxReadedId ?? 0;
    conv.isDnd = !!conv.isDnd;
    conv.isTop = !!conv.isTop;
  };

  // P1-04 & P1-R08：按账号 + 含会话类型的 convKey + 消息 ID 隔离已撤回墓碑，防私聊/群聊同 ID 误覆盖及切换账号污染
  const recalledMessageTips = new Map<string, string>();
  const buildRecalledTipKey = (convKey: string, messageId: number, accountId?: string | number) => {
    if (!convKey || !messageId || messageId <= 0) return '';
    const uid = accountId != null && accountId !== '' ? String(accountId) : String(useUserStore().userInfo?.id ?? '');
    return `${uid}:${convKey}:${Number(messageId)}`;
  };
  const recordRecalledTip = (convKey: string, messageId: number, tip: string, accountId?: string | number) => {
    const key = buildRecalledTipKey(convKey, messageId, accountId);
    if (!key) return;
    if (recalledMessageTips.size >= 2000 && !recalledMessageTips.has(key)) {
      const oldest = recalledMessageTips.keys().next().value;
      if (oldest !== undefined) {
        recalledMessageTips.delete(oldest);
      }
    }
    recalledMessageTips.set(key, tip || '');
  };
  const applyRecalledTipIfPresent = (m: ChatMessage, convKey: string, accountId?: string | number) => {
    const key = buildRecalledTipKey(convKey, Number(m.id || 0), accountId);
    if (key && recalledMessageTips.has(key)) {
      m.type = MESSAGE_TYPE.TIP_TEXT;
      m.content = recalledMessageTips.get(key) || '';
      m.status = MESSAGE_STATUS.RECALL;
      return true;
    }
    return false;
  };

  const findIdx = (convKey: string) => {
    for (const idx in conversations.value) {
      if (conversations.value[Number(idx)].key == convKey) {
        return Number(idx);
      }
    }
    return -1;
  };

  const findTopSize = () => {
    return conversations.value.filter((conv) => conv.isTop).length;
  };

  const findMaxMessageId = (type: number) => {
    let maxId = 0;
    conversations.value.forEach((conv) => {
      if (conv.maxMessageId && conv.type == type) {
        maxId = Math.max(maxId, conv.maxMessageId);
      }
    });
    return maxId;
  };

  const findMaxSeqNo = (type: number) => {
    let max = 0;
    conversations.value.forEach((conv) => {
      if (conv.maxSeqNo && conv.type == type) {
        max = Math.max(max, conv.maxSeqNo);
      }
    });
    return max;
  };

  const findByFriend = (friendId: number) => {
    const convKey = getDB().buildConversationKey(CONVERSATION_TYPE.PRIVATE, friendId);
    return conversationMap.value.get(convKey);
  };

  const findByGroup = (groupId: number) => {
    const convKey = getDB().buildConversationKey(CONVERSATION_TYPE.GROUP, groupId);
    return conversationMap.value.get(convKey);
  };

  const isActive = (convKey: string) => {
    return !!(activeConversation.value && activeConversation.value.key == convKey);
  };

  // 更新会话置顶和免打扰状态
  const refreshTopAndDnd = () => {
    const friendStore = useFriendStore();
    const groupStore = useGroupStore();
    conversations.value.forEach((conv) => {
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
    });
  };

  const sort = () => {
    conversations.value.sort((conv1, conv2) => {
      if (conv1.isTop && !conv2.isTop) {
        return -1;
      } else if (conv2.isTop && !conv1.isTop) {
        return 1;
      } else {
        return conv2.optTime - conv1.optTime;
      }
    });
  };

  const startSortTimer = () => {
    sort();
    if (sortTimer) clearInterval(sortTimer);
    sortTimer = setInterval(() => sort(), 1000);
  };

  const init = (list: Conversation[]) => {
    list.forEach(normalizeConversation);
    conversations.value = list;
    conversationMap.value.clear();
    conversations.value.forEach((conv) => conversationMap.value.set(conv.key, conv));
    refreshTopAndDnd();
    startSortTimer();
  };

  const append = (list: Conversation[]) => {
    list.forEach((conv) => {
      normalizeConversation(conv);
      if (conversationMap.value.has(conv.key)) {
        // 更新
        const conversation = conversationMap.value.get(conv.key)!;
        Object.assign(conversation, conv);
      } else {
        // 新增
        conversations.value.push(conv);
        conversationMap.value.set(conv.key, conv);
      }
      // 当前会话拉到了新消息
      if (isActive(conv.key)) {
        hasMoreNextMessage.value = true;
      }
    });
    refreshTopAndDnd();
  };

  const setActive = (convKey: string) => {
    const conv = conversationMap.value.get(convKey);
    if (!activeConversation.value || convKey != activeConversation.value.key) {
      activeConversation.value = conv;
      messages.value = [];
      hasMoreNextMessage.value = false;
      hasMoreLastMessage.value = true;
      loadingMessage.value = false;
      minSeqNo.value = 0;
      maxSeqNo.value = 0;
    }
  };

  const setIsInBottom = (value: boolean) => {
    isInBottom.value = value;
    // 既然在底部，新消息已经显示了
    if (value) {
      newMessageSize.value = 0;
    }
  };

  const setPendingLocateMessage = (message?: ChatMessage) => {
    pendingLocateMessage.value = message;
  };

  const removePendingLocateMessage = () => {
    pendingLocateMessage.value = undefined;
  };

  const openChat = async (chatInfo: ChatInfo) => {
    const key = getDB().buildConversationKey(chatInfo.type, chatInfo.targetId);
    let conv = conversationMap.value.get(key);
    // 创建会话
    if (conv == null) {
      conv = {
        key, // 会话唯一key
        targetId: chatInfo.targetId, // 会话对象id
        type: chatInfo.type, // 会话类型 私聊|群聊|系统消息
        showName: chatInfo.showName, // 昵称
        headImage: chatInfo.headImage, // 头像
        isDnd: chatInfo.isDnd, // 会话是否开启免打扰
        isTop: chatInfo.isTop, // 会话是否置顶
        lastContent: '', // 会话最后一条消息的内容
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
      conversations.value.push(conv);
      conversationMap.value.set(key, conv);
      await getDB().saveConversation(conv);
    }
  };

  /** 检查是否已有同 id / localId / seqNo 的消息，避免展示层重复渲染 */
  const findExistingActiveIndex = (m: ChatMessage): number => {
    return messages.value.findIndex((item) => {
      if (item.type == MESSAGE_TYPE.TIP_TIME) return false;
      if (m.localId && item.localId == m.localId) return true;
      if (m.id && m.id > 0 && item.id == m.id) return true;
      if (m.seqNo && m.seqNo > 0 && item.seqNo == m.seqNo && item.id && item.id > 0) return true;
      return false;
    });
  };

  /** 将已确认消息按 seqNo 升序安全合并到当前打开的会话消息列表（统一展示合并入口） */
  const mergeIntoActiveMessages = (convKey: string, conv: Conversation, m: ChatMessage) => {
    if (!isActive(convKey) || hasMoreNextMessage.value) {
      return false;
    }
    if (m.deleted || m.status == MESSAGE_STATUS.RECALL || m.type == MESSAGE_TYPE.RECALL) {
      return false;
    }
    const existingIdx = findExistingActiveIndex(m);
    if (existingIdx >= 0) {
      Object.assign(messages.value[existingIdx], m);
      repositionActiveMessage(existingIdx);
      return false;
    }
    // 查找按 (seqNo, sendTime) 排序的插入点；普通顺序到达时直接落在末尾
    const seqNo = Number(m.seqNo || 0);
    let insertIdx = messages.value.length;
    if (seqNo > 0 && m.id && m.id > 0) {
      for (let i = messages.value.length - 1; i >= 0; i--) {
        const cur = messages.value[i];
        if (cur.type == MESSAGE_TYPE.TIP_TIME) continue;
        const curSeq = Number(cur.seqNo || 0);
        // 仍在发送中的本地消息保留在已确认消息之后或按时间戳排列，已确认消息严格按 seqNo 排序
        if (cur.id && cur.id > 0 && curSeq > 0) {
          if (curSeq > seqNo) {
            insertIdx = i;
          } else {
            break;
          }
        }
      }
    }
    if (insertIdx === messages.value.length) {
      // 间隔大于10分钟插入时间显示
      if (!conv.lastTimeTip || conv.lastTimeTip < Number(m.sendTime) - 600 * 1000) {
        conv.lastTimeTip = Number(m.sendTime);
        const timeTipMessage: ChatMessage = {
          id: 0,
          convKey: conv.key,
          localId: nextSnowflakeId(),
          sendTime: m.sendTime,
          type: MESSAGE_TYPE.TIP_TIME,
          content: ''
        };
        messages.value.push(timeTipMessage);
      }
      messages.value.push(m);
    } else {
      messages.value.splice(insertIdx, 0, m);
    }
    const committedMax = Number(conv.continuousSeqNo || conv.maxSeqNo || 0);
    if (committedMax > maxSeqNo.value) {
      maxSeqNo.value = committedMax;
    }
    return true;
  };

  /** 已更新 seqNo 的本地发送中消息若乱序位次变化，原地重排到正确序号位置 */
  const repositionActiveMessage = (idx: number) => {
    const item = messages.value[idx];
    if (!item || !item.id || !item.seqNo || item.type == MESSAGE_TYPE.TIP_TIME) {
      return;
    }
    let targetIdx = idx;
    while (targetIdx > 0) {
      const prev = messages.value[targetIdx - 1];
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
      messages.value.splice(idx, 1);
      messages.value.splice(targetIdx, 0, item);
    }
  };

  /** 安全升级重复消息状态（不重插、不重复累加未读、不覆写撤回提示） */
  const handleDuplicateMessage = async (convKey: string, m: ChatMessage) => {
    let existing: ChatMessage | undefined;
    if (m.id && m.id > 0) {
      existing = await getDB().findMessageById(m.id, convKey);
    }
    if (!existing && m.localId) {
      existing = await getDB().findMessageByLocalId(m.localId);
    }
    if (!existing) {
      return;
    }
    // 已被改写为撤回提示的消息不覆写内容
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
    if (m.readedCount != null && m.readedCount > (existing.readedCount ?? 0)) {
      existing.readedCount = m.readedCount;
      changed = true;
    }
    if (m.receiptOk && !existing.receiptOk) {
      existing.receiptOk = true;
      changed = true;
    }
    if (changed) {
      await getDB().saveMessage(existing);
      if (isActive(convKey)) {
        const idx = findExistingActiveIndex(existing);
        if (idx >= 0) {
          Object.assign(messages.value[idx], existing);
        }
      }
    }
  };

  /** 若 WS 回声早于 HTTP /send 响应到达，先原地确认本地发送中消息 */
  const matchAndConfirmLocalSending = async (convKey: string, m: ChatMessage): Promise<boolean> => {
    if (!m.localId) {
      return false;
    }
    let localMsg = messages.value.find((item) => item.localId == m.localId);
    if (!localMsg) {
      localMsg = await getDB().findMessageByLocalId(m.localId);
    }
    if (!localMsg || (localMsg.id && localMsg.id > 0 && localMsg.status != MESSAGE_STATUS.SENDING)) {
      return false;
    }
    Object.assign(localMsg, m, { convKey, selfSend: true });
    await getDB().saveMessage(localMsg);
    if (isActive(convKey)) {
      const idx = findExistingActiveIndex(localMsg);
      if (idx >= 0) {
        Object.assign(messages.value[idx], localMsg);
        repositionActiveMessage(idx);
      }
    }
    return true;
  };

  /** 统一落库与展示提交入口：严格按协调器产出的连续序号顺序批量应用 */
  const applyCommittedBatch = async (convKey: string, entries: CommittedMessageEntry[]) => {
    const conv = conversationMap.value.get(convKey);
    if (!conv || !entries.length) {
      return;
    }
    const userId = useUserStore().userInfo.id;
    const persistMessages: ChatMessage[] = [];
    const batchById = new Map<number, ChatMessage>();
    const newlyInsertedVisible: ChatMessage[] = [];
    let hasRecallOrNormal = false;
    const lastSource: MessageSource = entries[entries.length - 1].source;

    for (const entry of entries) {
      const m = entry.message;
      m.convKey = conv.key;
      if (m.selfSend == null && m.sendId != null && userId != null) {
        m.selfSend = m.sendId == userId;
      }

      if (entry.alreadyApplied) {
        // 本端已提前展示/落库的发送消息，仅维护会话摘要和最大 id，不重复插入、不累加未读
        if (!m.deleted && m.status != MESSAGE_STATUS.RECALL && m.type != MESSAGE_TYPE.RECALL) {
          conv.lastContent = previewContent(m);
          conv.lastSendTime = Number(m.sendTime || conv.lastSendTime || Date.now());
          conv.optTime = Number(m.sendTime || conv.optTime || Date.now());
          conv.sendNickName = m.selfSend ? '' : m.sendNickName;
        }
        if (m.id && m.id > 0) {
          batchById.set(m.id, m);
        }
        continue;
      }

      // 撤回指令按 seqNo 顺序统一处理，确保不会早于原消息执行
      if (m.type == MESSAGE_TYPE.RECALL) {
        hasRecallOrNormal = true;
        let recallMessageId = 0;
        let recallMessageTip = '';
        try {
          const payload = JSON.parse(String(m.content || '{}'));
          recallMessageId = Number(payload.id || 0);
          recallMessageTip = payload.tip || '';
        } catch {
          // 忽略异常撤回载荷，指令本身仍入库以保持 seqNo 连续
        }
        if (recallMessageId > 0) {
          recordRecalledTip(convKey, recallMessageId, recallMessageTip, userId);
          let recalled: ChatMessage | undefined = batchById.get(recallMessageId);
          if (!recalled) {
            recalled = await getDB().findMessageById(recallMessageId, convKey);
          }
          if (recalled) {
            recalled.status = MESSAGE_STATUS.PENDING;
            recalled.content = recallMessageTip;
            recalled.type = MESSAGE_TYPE.TIP_TEXT;
            if (!batchById.has(recallMessageId)) {
              persistMessages.push(recalled);
              batchById.set(recallMessageId, recalled);
            }
          }
          if (conv.lastAtMessageId == recallMessageId) {
            conv.atMe = false;
            conv.atAll = false;
            conv.lastAtMessageId = -1;
          }
          if (isActive(convKey)) {
            messages.value.forEach((m1) => {
              if (m1.id == recallMessageId) {
                m1.status = MESSAGE_STATUS.PENDING;
                m1.content = recallMessageTip;
                m1.type = MESSAGE_TYPE.TIP_TEXT;
              }
            });
          }
        }
        conv.lastContent = previewTip(recallMessageTip);
        conv.lastSendTime = Number(m.sendTime || Date.now());
        conv.optTime = Number(m.sendTime || Date.now());
        conv.sendNickName = '';
        if (entry.source === 'offline') {
          if (m.selfSend || m.status == MESSAGE_STATUS.READED) {
            conv.unreadCount = 0;
          } else {
            conv.unreadCount = conv.unreadCount + 1;
          }
        } else if (!m.selfSend && m.status != MESSAGE_STATUS.READED) {
          conv.unreadCount = conv.unreadCount + 1;
        }
        persistMessages.push(m);
        continue;
      }

      // P1-04 & P1-R08：在途原消息若在撤回指令之后到达，按账号+会话键+消息 ID 拦截并用撤回提示覆盖
      if (m.id) {
        applyRecalledTipIfPresent(m, convKey, userId);
      }

      // 数据库层二次去重（防止老数据/重启边界导致同一 id 重复入库或重复累加未读）
      if (m.id && m.id > 0) {
        const existedInDb = await getDB().findMessageById(m.id, convKey);
        if (existedInDb) {
          await handleDuplicateMessage(convKey, m);
          batchById.set(m.id, existedInDb);
          continue;
        }
      }

      hasRecallOrNormal = true;
      if (m.id && m.id > 0) {
        batchById.set(m.id, m);
      }

      if (!m.deleted && m.status != MESSAGE_STATUS.RECALL) {
        conv.lastContent = previewContent(m);
        conv.lastSendTime = Number(m.sendTime || Date.now());
        conv.optTime = Number(m.sendTime || Date.now());
        conv.sendNickName = m.selfSend ? '' : m.sendNickName;
      }

      // 未读计数更新
      if (entry.source === 'offline') {
        if (m.selfSend || m.status == MESSAGE_STATUS.READED) {
          conv.unreadCount = 0;
        } else if (!m.deleted && m.status != MESSAGE_STATUS.RECALL && m.type != MESSAGE_TYPE.TIP_TEXT) {
          conv.unreadCount = conv.unreadCount + 1;
        }
      } else if (
        !m.selfSend &&
        !m.deleted &&
        m.status != MESSAGE_STATUS.READED &&
        m.status != MESSAGE_STATUS.RECALL &&
        m.type != MESSAGE_TYPE.TIP_TEXT
      ) {
        conv.unreadCount = conv.unreadCount + 1;
      }

      // 是否有人@我（已读、已撤回、已删除的消息不再设置）
      if (!m.selfSend && !m.deleted && m.atUserIds && m.status != MESSAGE_STATUS.READED && m.status != MESSAGE_STATUS.RECALL) {
        if (userId != null && m.atUserIds.indexOf(userId) >= 0) {
          conv.atMe = true;
          if (m.id != null) {
            conv.lastAtMessageId = m.id;
          }
        }
        if (m.atUserIds.indexOf(-1) >= 0) {
          conv.atAll = true;
          if (m.id != null) {
            conv.lastAtMessageId = m.id;
          }
        }
      }

      persistMessages.push(m);
      const insertedToActive = mergeIntoActiveMessages(convKey, conv, m);
      if (insertedToActive) {
        newlyInsertedVisible.push(m);
        if (!isInBottom.value) {
          newMessageSize.value++;
        }
      }
    }

    if (persistMessages.length > 0) {
      await getDB().saveConversationAndMessage([conv], persistMessages);
    } else if (hasRecallOrNormal || entries.some((e) => e.alreadyApplied)) {
      await getDB().saveConversation(conv);
    }

    if (isActive(convKey)) {
      if (hasMoreNextMessage.value && persistMessages.length > 0) {
        hasMoreNextMessage.value = true;
      }
      // 积压数量过大时，主动释放掉一部分消息，避免消息堆积影响渲染效率
      if (isInBottom.value && messages.value.length > 100) {
        await resetMessages(convKey);
      }
      if (newlyInsertedVisible.length > 0) {
        eventBus.emit('newMessage', newlyInsertedVisible[newlyInsertedVisible.length - 1]);
      }
    }

    if (persistMessages.length > 0 && onCommittedAudioHook) {
      onCommittedAudioHook(convKey, persistMessages, lastSource);
    }
  };

  const coordinator = new MessageReorderCoordinator({
    getConversation: (convKey) => conversationMap.value.get(convKey),
    buildConvKey: (type, targetId) => getDB().buildConversationKey(type, targetId),
    onSaveConversation: async (conv) => {
      await getDB().saveConversation(conv);
    },
    onCommitBatch: applyCommittedBatch,
    onDuplicateMessage: handleDuplicateMessage,
    onMatchLocalSending: matchAndConfirmLocalSending,
    fetchSync: async (conv, params) => {
      const userId = useUserStore().userInfo.id;
      const res =
        conv.type == CONVERSATION_TYPE.PRIVATE
          ? await syncPrivateMessage(
              {
                friendId: conv.targetId,
                fromSeqNo: params.fromSeqNo,
                toSeqNo: params.toSeqNo,
                limit: params.limit,
                includeBaseline: params.includeBaseline
              },
              true
            )
          : await syncGroupMessage(
              {
                groupId: conv.targetId,
                fromSeqNo: params.fromSeqNo,
                toSeqNo: params.toSeqNo,
                limit: params.limit,
                includeBaseline: params.includeBaseline
              },
              true
            );
      const list = (res?.messages || []) as ChatMessage[];
      list.forEach((m) => {
        m.convKey = conv.key;
        m.selfSend = m.sendId == userId;
      });
      return {
        messages: list,
        skipRanges: res?.skipRanges || [],
        syncStartSeqNo: res?.syncStartSeqNo,
        serverMaxSeqNo: Number(res?.serverMaxSeqNo || 0),
        hasMore: Boolean(res?.hasMore),
        nextSeqNo: res?.nextSeqNo,
        confirmed: res?.confirmed !== false
      };
    },
    fetchTails: (friendIds, groupIds) => checkMessageTail({ friendIds, groupIds }, true),
    isPrivateConv: (conv) => conv.type == CONVERSATION_TYPE.PRIVATE,
    isGroupConv: (conv) => conv.type == CONVERSATION_TYPE.GROUP,
    metricsPlatform: 'web',
    onReportMetrics: (batch) => reportReorderMetrics(batch),
    onSkipRangesUpdated: async (convKey, incomingRanges) => {
      const merged = mergeSkipRanges(historySkipRangeMap.get(convKey) || [], incomingRanges, 1);
      historySkipRangeMap.set(convKey, merged);
      await getDB().saveConvSkipRanges(convKey, merged);
    }
  });

  /** 统一消息接收与合并入口（支持实时消息、本地发送中占位、撤回指令） */
  const receiveMessage = async (
    convKey: string,
    m: ChatMessage,
    opts?: { alreadyApplied?: boolean; source?: MessageSource }
  ) => {
    await coordinator.enqueueMessage(convKey, m, opts);
  };

  /** 统一离线消息批量合并入口 */
  const mergeOfflineMessages = async (
    convKey: string,
    list: ChatMessage[],
    opts?: { isNewConversation?: boolean }
  ) => {
    await coordinator.mergeOfflineBatch(convKey, list, opts);
  };

  /** 显式触发会话缺口补拉 */
  const syncConversationGap = async (
    convKey: string,
    opts?: { expedite?: boolean; targetSeqNo?: number; includeBaseline?: boolean }
  ) => {
    await coordinator.syncConversationGap(convKey, opts);
  };

  /** 校验单个或一批会话的尾部消息序号 */
  const verifyConversationsTail = async (convKeys: string[], force = false) => {
    await coordinator.verifyTails(convKeys, { force });
  };

  const verifyConversationTail = async (convKey: string, force = false) => {
    await coordinator.verifyTails([convKey], { force });
  };

  /** 断线重连后恢复未闭合缺口并强制校验尾部消息 */
  const recoverAfterReconnect = async () => {
    const recentKeys = conversations.value.slice(0, 50).map((c) => c.key);
    if (activeConversation.value && !recentKeys.includes(activeConversation.value.key)) {
      recentKeys.unshift(activeConversation.value.key);
    }
    await coordinator.recoverAfterReconnect(recentKeys);
  };

  const insertMessage = async (convKey: string, m: ChatMessage) => {
    await receiveMessage(convKey, m, { source: 'realtime' });
  };

  const updateMessage = async (convKey: string, m: ChatMessage) => {
    const conv = conversationMap.value.get(convKey);
    if (!conv) return;
    // 查询原消息
    let message: ChatMessage | undefined = messages.value.find((m1) => m.localId == m1.localId);
    if (!message && m.localId) {
      message = await getDB().findMessageByLocalId(m.localId);
    }
    if (!message && m.id && m.id > 0) {
      message = await getDB().findMessageById(m.id, convKey);
    }
    if (!message) {
      if (m.id && m.seqNo) {
        await receiveMessage(convKey, m, { source: 'self' });
      }
      return;
    }
    const wasUnconfirmed = !message.id || message.id <= 0 || message.status == MESSAGE_STATUS.SENDING;
    // 通过属性拷贝的方式对字段更新
    Object.assign(message, m);
    await getDB().saveMessage(message);
    if (isActive(convKey)) {
      const idx = findExistingActiveIndex(message);
      if (idx >= 0) {
        Object.assign(messages.value[idx], message);
        repositionActiveMessage(idx);
      }
    }
    // 发送成功拿到服务端 id 与 seqNo 后，经协调器推进连续序号并检测是否存在前置缺口
    if (m.id && m.seqNo && (wasUnconfirmed || Number(m.seqNo) > Number(conv.continuousSeqNo || 0))) {
      await receiveMessage(convKey, message, { alreadyApplied: true, source: 'self' });
    } else if (m.id && m.seqNo) {
      conv.maxMessageId = Math.max(conv.maxMessageId, m.id);
      conv.maxSeqNo = Math.max(conv.maxSeqNo, m.seqNo);
      await getDB().saveConversation(conv);
    }
  };

  const deleteMessage = async (convKey: string, m: ChatMessage) => {
    // 删除旧消息
    await getDB().deleteMessageByLocalId(m.localId!);
    if (isActive(convKey)) {
      for (const idx in messages.value) {
        // 已经发送成功的，根据id删除
        if (messages.value[Number(idx)].localId == m.localId) {
          messages.value.splice(Number(idx), 1);
          break;
        }
      }
    }
    // 清空lastContent
    const conv = conversationMap.value.get(convKey)!;
    if (m.id && m.id == conv.maxMessageId) {
      conv.lastContent = '';
      conv.sendNickName = '';
      await getDB().saveConversation(conv);
    }
  };

  // 重置消息到底部30条（以连续水位线为展示上界，避免未闭环乱序消息提前泄露）
  const resetMessages = async (convKey: string) => {
    if (!isActive(convKey)) {
      return;
    }
    setIsInBottom(true);
    const conv = conversationMap.value.get(convKey)!;
    const displayMax = conv.continuousSeqNo && conv.continuousSeqNo > 0 ? conv.continuousSeqNo : conv.maxSeqNo;
    minSeqNo.value = 0;
    maxSeqNo.value = displayMax;
    hasMoreLastMessage.value = true;
    const size = 30;
    if (isActive(convKey) && !hasMoreNextMessage.value && messages.value.length) {
      // 消息已在内存里，就不去db查询了，降低并发压力
      const nextMin = Math.max(1, conv.minSeqNo, displayMax - size + 1);
      const idx = messages.value.findIndex((m) => m.seqNo == nextMin);
      if (idx >= 0) {
        messages.value.splice(0, idx);
        minSeqNo.value = nextMin;
        return;
      }
    }
    // 多加1是为了查询时修正边界值
    if (!historySkipRangeMap.has(convKey)) {
      const cachedSkips = await getDB().loadConvSkipRanges(convKey);
      if (cachedSkips.length > 0) {
        historySkipRangeMap.set(convKey, cachedSkips);
        coordinator.hydrateSkipRanges(convKey, cachedSkips);
      }
    }
    minSeqNo.value = displayMax + 1;
    hasMoreNextMessage.value = false;
    messages.value = [];
    await loadLastPageMessage(convKey, size);
    if (conv.maxSeqNo > normalizeContinuousSeqNo(conv)) {
      void syncConversationGap(convKey);
    }
  };

  const existMissMessage = (convKey: string, list: ChatMessage[], min: number, max: number) => {
    const knownSkips = historySkipRangeMap.get(convKey) || [];
    for (let i = min; i <= max; i++) {
      if (findSkipRange(knownSkips, i)) {
        continue;
      }
      if (!list.some((m) => m.id && m.seqNo == i)) {
        return true;
      }
    }
    return false;
  };

  const filterInvalidMessage = (_convKey: string, localMessages: ChatMessage[]) => {
    // 排除已经删除或撤回的消息
    return localMessages.filter((m) => !m.deleted && m.status != MESSAGE_STATUS.RECALL && m.type != MESSAGE_TYPE.RECALL);
  };

  const appendTimeTipMessage = (convKey: string, localMessages: ChatMessage[]) => {
    const result: ChatMessage[] = [];
    let lastTimeTip = 0;
    localMessages.forEach((m) => {
      if (!m.deleted && Number(m.sendTime) - lastTimeTip > 600 * 1000) {
        const timeTipMessage: ChatMessage = {
          id: 0,
          localId: nextSnowflakeId(),
          convKey,
          sendTime: m.sendTime,
          type: MESSAGE_TYPE.TIP_TIME,
          content: ''
        };
        result.push(timeTipMessage);
        lastTimeTip = Number(m.sendTime);
      }
      result.push(m);
    });
    return result;
  };

  const resetAtMessage = async (convKey: string) => {
    const conv = conversationMap.value.get(convKey);
    if (conv) {
      conv.atAll = false;
      conv.atMe = false;
      conv.lastAtMessageId = -1;
      await getDB().saveConversation(conv);
    }
  };

  const refreshAtMessage = async (convKey: string, readedMessages: ChatMessage[]) => {
    const conv = conversationMap.value.get(convKey)!;
    if (!conv.atAll && !conv.atMe) {
      return;
    }
    if (readedMessages.some((m) => m.id == conv.lastAtMessageId)) {
      await resetAtMessage(convKey);
    }
  };

  const refreshMinSeqNo = async (convKey: string) => {
    const conv = conversationMap.value.get(convKey)!;
    for (const m of messages.value) {
      if (m.seqNo) {
        conv.minSeqNo = m.seqNo;
        await getDB().saveConversation(conv);
        break;
      }
    }
  };

  // 拉取正在发送中的消息
  const reloadSendingMessage = async (convKey: string, localMessages: ChatMessage[]) => {
    const conv = conversationMap.value.get(convKey)!;
    // 用户如果在消息发送过程中退出，消息会永远处于发送中状态，这里从服务器重新拉取这部分消息
    const sendingMessages = localMessages.filter((m) => m.status == MESSAGE_STATUS.SENDING);
    if (!sendingMessages.length) {
      return localMessages;
    }
    let remoteMessages: ChatMessage[] = [];
    const ids = sendingMessages.map((m) => m.localId!) as string[];
    if (conv.type == CONVERSATION_TYPE.PRIVATE) {
      remoteMessages = (await historyPrivateMessage({ friendId: conv.targetId, localIds: ids })) as ChatMessage[];
    } else {
      remoteMessages = (await historyGroupMessage({ groupId: conv.targetId, localIds: ids })) as ChatMessage[];
    }
    const userId = useUserStore().userInfo.id;
    remoteMessages.forEach((m) => {
      m.convKey = convKey;
      m.selfSend = m.sendId == userId;
      conv.maxMessageId = Math.max(conv.maxMessageId, m.id ?? 0);
      conv.maxSeqNo = Math.max(conv.maxSeqNo, m.seqNo ?? 0);
    });
    // 逐条更新
    const saveMessages: ChatMessage[] = [];
    for (const idx in sendingMessages) {
      const localMessage = sendingMessages[Number(idx)];
      const message = remoteMessages.find((m) => m.localId == localMessage.localId);
      if (message) {
        Object.assign(localMessage, message);
      } else {
        // 没拉取到这条消息，说明没发成功
        localMessage.status = MESSAGE_STATUS.FAILED;
      }
      saveMessages.push(localMessage);
    }
    await getDB().saveConversationAndMessage([conv], saveMessages);
    return localMessages;
  };

  // 从服务器拉取丢失的历史消息（结合服务端确认 skipRanges 与同步起点，避免重复无效补拉）
  const reloadMissMessage = async (convKey: string, min: number, max: number, localMessages: ChatMessage[]) => {
    const conv = conversationMap.value.get(convKey)!;
    // 如果没有缺失的数据直接返回
    if (conv.maxSeqNo <= 0 || !existMissMessage(convKey, localMessages, min, max)) {
      return localMessages;
    }
    const userId = useUserStore().userInfo.id;
    let remoteMessages: ChatMessage[] = [];
    try {
      const includeBaseline = !conv.minSeqNo || min <= 1;
      const syncRes =
        conv.type == CONVERSATION_TYPE.PRIVATE
          ? await syncPrivateMessage({ friendId: conv.targetId, fromSeqNo: min, toSeqNo: max, limit: 100, includeBaseline }, true)
          : await syncGroupMessage({ groupId: conv.targetId, fromSeqNo: min, toSeqNo: max, limit: 100, includeBaseline }, true);
      remoteMessages = (syncRes?.messages || []) as ChatMessage[];
      if (syncRes?.confirmed !== false && syncRes?.skipRanges?.length) {
        const merged = mergeSkipRanges(historySkipRangeMap.get(convKey) || [], syncRes.skipRanges, 1);
        historySkipRangeMap.set(convKey, merged);
        await getDB().saveConvSkipRanges(convKey, merged);
      }
      if (syncRes?.syncStartSeqNo && syncRes.syncStartSeqNo > conv.minSeqNo) {
        conv.minSeqNo = syncRes.syncStartSeqNo;
      }
      if (syncRes?.serverMaxSeqNo && syncRes.serverMaxSeqNo > conv.maxSeqNo) {
        conv.maxSeqNo = syncRes.serverMaxSeqNo;
      }
    } catch {
      // 降级兜底到旧 history 接口
      if (conv.type == CONVERSATION_TYPE.PRIVATE) {
        remoteMessages = (await historyPrivateMessage({ friendId: conv.targetId, minSeqNo: min, maxSeqNo: max })) as ChatMessage[];
      } else {
        remoteMessages = (await historyGroupMessage({ groupId: conv.targetId, minSeqNo: min, maxSeqNo: max })) as ChatMessage[];
      }
    }
    const saveMessages: ChatMessage[] = [];
    remoteMessages.forEach((m) => {
      m.convKey = convKey;
      m.selfSend = m.sendId == userId;
      conv.maxMessageId = Math.max(conv.maxMessageId, m.id ?? 0);
      conv.maxSeqNo = Math.max(conv.maxSeqNo, m.seqNo ?? 0);
      // 只保存新拉到的消息,不能直接覆盖旧消息,否则被撤回的消息提示语会被覆盖
      if (!localMessages.some((localMessage) => localMessage.id == m.id)) {
        saveMessages.push(m);
      }
    });
    if (!saveMessages.length) {
      await getDB().saveConversation(conv);
      return localMessages;
    }
    await getDB().saveConversationAndMessage([conv], saveMessages);
    // 合并消息并按 seqNo 升序去重
    const messageMap = new Map<string | number, ChatMessage>();
    localMessages.forEach((m) => {
      if (m.localId != null) messageMap.set(m.localId, m);
    });
    saveMessages.forEach((m) => {
      if (m.localId != null) messageMap.set(m.localId, m);
    });
    return Array.from(messageMap.values()).sort(compareMessages);
  };

  // 拉取上一页消息
  const loadLastPageMessage = async (convKey: string, size: number) => {
    if (!isActive(convKey)) {
      return;
    }
    // 防止滚动事件重复触发导致重复拉取
    if (loadingMessage.value || !hasMoreLastMessage.value) {
      return;
    }
    const conv = conversationMap.value.get(convKey)!;
    const nextMin = Math.max(1, conv.minSeqNo, minSeqNo.value - size);
    const nextMax = minSeqNo.value - 1;
    if (nextMax < nextMin) {
      hasMoreLastMessage.value = false;
      return;
    }
    loadingMessage.value = true;
    let pageMessages = await getDB().findPageMessage(convKey, nextMin, nextMax);
    pageMessages = await reloadSendingMessage(convKey, pageMessages);
    pageMessages = await reloadMissMessage(convKey, nextMin, nextMax, pageMessages);
    await refreshAtMessage(convKey, pageMessages);
    hasMoreLastMessage.value = nextMin > 1 && pageMessages.length > 0;
    pageMessages = filterInvalidMessage(convKey, pageMessages);
    pageMessages = appendTimeTipMessage(convKey, pageMessages);
    messages.value.unshift(...pageMessages);
    minSeqNo.value = nextMin;
    loadingMessage.value = false;
    // 如果上方已无可拉取的消息，标记最小消息序号，避免下次重复拉取
    if (!hasMoreLastMessage.value) {
      await refreshMinSeqNo(convKey);
    }
    // 防止用户删除了过多消息导致滚动条不出来
    if (messages.value.length < 20) {
      await loadLastPageMessage(convKey, 30);
    }
  };

  // 拉取下一页消息
  const loadNextPageMessage = async (convKey: string, size: number) => {
    if (!isActive(convKey)) {
      return;
    }
    // 防止滚动事件重复触发导致重复拉取
    if (loadingMessage.value || !hasMoreNextMessage.value) {
      return;
    }
    const conv = conversationMap.value.get(convKey)!;
    const nextMin = Math.min(conv.maxSeqNo, maxSeqNo.value + 1);
    const nextMax = Math.min(conv.maxSeqNo, maxSeqNo.value + size);
    loadingMessage.value = true;
    let pageMessages = await getDB().findPageMessage(convKey, nextMin, nextMax);
    pageMessages = await reloadSendingMessage(convKey, pageMessages);
    await refreshAtMessage(convKey, pageMessages);
    hasMoreNextMessage.value = nextMax < conv.maxSeqNo && pageMessages.length > 0;
    pageMessages = await reloadMissMessage(convKey, nextMin, nextMax, pageMessages);
    pageMessages = filterInvalidMessage(convKey, pageMessages);
    pageMessages = appendTimeTipMessage(convKey, pageMessages);
    messages.value.push(...pageMessages);
    maxSeqNo.value = nextMax;
    loadingMessage.value = false;
    // 防止用户删除了过多消息导致滚动条不出来
    if (messages.value.length < 20) {
      await loadNextPageMessage(convKey, 30);
    }
  };

  // 定位消息
  const locateToMessage = async (convKey: string, message: ChatMessage) => {
    if (!isActive(convKey)) {
      return;
    }
    const conv = conversationMap.value.get(convKey)!;
    // 向下取20条,向上取5条
    const nextMax = Math.min(conv.maxSeqNo, (message.seqNo ?? 0) + 20);
    const nextMin = Math.max(1, conv.minSeqNo, nextMax - 25);
    loadingMessage.value = true;
    let pageMessages = await getDB().findPageMessage(convKey, nextMin, nextMax);
    pageMessages = await reloadSendingMessage(convKey, pageMessages);
    pageMessages = await reloadMissMessage(convKey, nextMin, nextMax, pageMessages);
    await refreshAtMessage(convKey, messages.value);
    hasMoreLastMessage.value = nextMin > 1 && pageMessages.length > 0;
    hasMoreNextMessage.value = nextMax < conv.maxSeqNo && pageMessages.length > 0;
    pageMessages = filterInvalidMessage(convKey, pageMessages);
    pageMessages = appendTimeTipMessage(convKey, pageMessages);
    messages.value = pageMessages;
    maxSeqNo.value = nextMax;
    minSeqNo.value = nextMin;
    loadingMessage.value = false;
    // 防止用户删除了过多消息导致滚动条不出来
    if (messages.value.length < 20) {
      await loadLastPageMessage(convKey, 20);
      await loadNextPageMessage(convKey, 20);
    }
  };

  const recallMessage = async (convKey: string, message: ChatMessage) => {
    const conv = conversationMap.value.get(convKey);
    if (!conv) return;
    if (message.id && message.seqNo) {
      await receiveMessage(convKey, message, { source: 'realtime' });
      return;
    }
    await applyCommittedBatch(convKey, [{ message, alreadyApplied: false, source: 'realtime' }]);
  };

  const remove = async (convKey: string) => {
    coordinator.resetConversation(convKey);
    historySkipRangeMap.delete(convKey);
    const idx = findIdx(convKey);
    if (idx < 0) return;
    conversations.value.splice(idx, 1);
    conversationMap.value.delete(convKey);
    if (isActive(convKey)) {
      activeConversation.value = undefined;
      messages.value = [];
    }
    await getDB().deleteMessageByConvKey(convKey);
    await getDB().deleteConversationByKey(convKey);
  };

  const cleanMessage = async (convKey: string) => {
    coordinator.resetConversation(convKey);
    historySkipRangeMap.delete(convKey);
    const conv = conversationMap.value.get(convKey)!;
    conv.lastContent = '';
    conv.unreadCount = 0;
    conv.atMe = false;
    conv.atAll = false;
    conv.lastAtMessageId = -1;
    conv.sendNickName = '';
    conv.continuousSeqNo = Math.max(Number(conv.continuousSeqNo || 0), Number(conv.maxSeqNo || 0));
    conv.minSeqNo = conv.continuousSeqNo + 1;
    if (isActive(convKey)) {
      messages.value = [];
    }
    await getDB().deleteMessageByConvKey(convKey);
    await getDB().saveConversation(conv);
  };

  const setDnd = async (convKey: string, isDnd: boolean) => {
    const conv = conversationMap.value.get(convKey);
    if (!conv) return;
    conv.isDnd = isDnd;
    await getDB().saveConversation(conv);
  };

  const moveTop = async (convKey: string) => {
    const idx = findIdx(convKey);
    const conv = conversationMap.value.get(convKey);
    if (idx < 0 || !conv) return;
    const insertIdx = conv.isTop ? 0 : findTopSize();
    if (idx != insertIdx) {
      conversations.value.splice(idx, 1);
      conversations.value.splice(insertIdx, 0, conv);
      conv.optTime = new Date().getTime();
      await getDB().saveConversation(conv);
    }
  };

  const setTop = async (convKey: string, isTop: boolean) => {
    const conv = conversationMap.value.get(convKey);
    if (!conv) return;
    conv.isTop = isTop;
    await moveTop(convKey);
    await getDB().saveConversation(conv);
  };

  const readedMessage = async (convKey: string, messageId?: number) => {
    const conv = conversationMap.value.get(convKey);
    // 没传messageId就是整个会话已读
    const id = messageId ?? conv?.maxMessageId ?? 0;
    if (conv && conv.maxReadedId < id) {
      conv.maxReadedId = Math.min(conv.maxMessageId, id);
      await getDB().saveConversation(conv);
    }
  };

  const resetUnreadCount = async (convKey: string) => {
    const conv = conversationMap.value.get(convKey);
    if (conv) {
      conv.unreadCount = 0;
      await getDB().saveConversation(conv);
    }
  };

  const updateFromFriend = async (friend: FriendVO) => {
    const conv = findByFriend(friend.id);
    // 更新会话中的昵称和头像
    if (conv && (conv.headImage != friend.headImage || conv.showName != friend.nickName)) {
      conv.headImage = friend.headImage;
      conv.showName = friend.nickName;
      await getDB().saveConversation(conv);
    }
  };

  const updateFromUser = async (user: UserVO) => {
    const conv = findByFriend(user.id);
    // 更新会话中的昵称和头像
    if (conv && user.nickName && (conv.headImage != user.headImageThumb || conv.showName != user.nickName)) {
      conv.headImage = user.headImageThumb;
      conv.showName = user.nickName;
      await getDB().saveConversation(conv);
    }
  };

  const updateFromGroup = async (group: GroupVO) => {
    const conv = findByGroup(group.id);
    if (conv && (conv.headImage != group.headImageThumb || conv.showName != group.showGroupName)) {
      // 更新会话中的群名称和头像
      conv.headImage = group.headImageThumb;
      conv.showName = group.showGroupName;
      await getDB().saveConversation(conv);
    }
  };

  const setLoading = (value: boolean) => {
    loading.value = value;
  };

  const clear = () => {
    coordinator.clearAll();
    historySkipRangeMap.clear();
    recalledMessageTips.clear();
    activeConversation.value = undefined;
    conversations.value = [];
    conversationMap.value.clear();
    messages.value = [];
    loading.value = true;
    if (sortTimer) {
      clearInterval(sortTimer);
      sortTimer = null;
    }
  };

  const loadConversations = async () => {
    const list = await getDB().loadAllConversations();
    init(list ?? []);
  };

  return {
    activeConversation,
    conversations,
    conversationMap,
    loading,
    loadingMessage,
    messages,
    hasMoreLastMessage,
    hasMoreNextMessage,
    isInBottom,
    newMessageSize,
    minSeqNo,
    maxSeqNo,
    pendingLocateMessage,
    init,
    append,
    setActive,
    setIsInBottom,
    setPendingLocateMessage,
    removePendingLocateMessage,
    openChat,
    receiveMessage,
    mergeOfflineMessages,
    syncConversationGap,
    verifyConversationTail,
    verifyConversationsTail,
    recoverAfterReconnect,
    setOnCommittedAudioHook,
    insertMessage,
    updateMessage,
    deleteMessage,
    resetMessages,
    loadLastPageMessage,
    loadNextPageMessage,
    locateToMessage,
    reloadSendingMessage,
    reloadMissMessage,
    filterInvalidMessage,
    appendTimeTipMessage,
    recallMessage,
    remove,
    cleanMessage,
    setDnd,
    setTop,
    moveTop,
    readedMessage,
    resetUnreadCount,
    resetAtMessage,
    refreshAtMessage,
    updateFromFriend,
    updateFromUser,
    updateFromGroup,
    refreshMinSeqNo,
    setLoading,
    refreshTopAndDnd,
    startSortTimer,
    sort,
    existMissMessage,
    clear,
    loadConversations,
    findIdx,
    findTopSize,
    findMaxMessageId,
    findMaxSeqNo,
    findByFriend,
    findByGroup,
    isActive
  };
});
