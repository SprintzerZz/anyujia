<template>
  <div class="home-page" @click="closeAllBox" @contextmenu="closeAllBox">
    <div class="app-container" :class="{ fullscreen: fullScreen }">
      <div class="navi-bar">
        <div class="navi-bar-box">
          <div class="top">
            <div class="avatar" :title="mine.nickName" @click="goSetting">
              <HeadImage :id="mine.id" :name="mine.nickName" :size="42" :url="mine.headImageThumb" />
            </div>
            <nav class="menu">
              <router-link v-slot="{ isActive }" class="link" to="/home/chat">
                <div class="menu-item">
                  <span class="icon iconfont" :class="isActive ? 'icon-tab-chat-fill' : 'icon-tab-chat'" />
                  <span class="label">消息</span>
                  <div v-show="unreadCount > 0" class="unread-text">{{ formatBadge(unreadCount) }}</div>
                </div>
              </router-link>
              <router-link v-slot="{ isActive }" class="link" to="/home/friend">
                <div class="menu-item">
                  <span class="icon iconfont" :class="isActive ? 'icon-tab-contact-fill' : 'icon-tab-contact'" />
                  <span class="label">联系人</span>
                </div>
              </router-link>
              <router-link v-slot="{ isActive }" class="link" to="/home/group">
                <div class="menu-item">
                  <span class="icon iconfont" :class="isActive ? 'icon-tab-group-fill' : 'icon-tab-group'" />
                  <span class="label">群聊</span>
                </div>
              </router-link>
              <router-link v-slot="{ isActive }" class="link" to="/home/setting">
                <div class="menu-item">
                  <span class="icon iconfont" :class="isActive ? 'icon-tab-setting-fill' : 'icon-tab-setting'" />
                  <span class="label">设置</span>
                </div>
              </router-link>
              <router-link v-if="mine.isAdmin" class="link" to="/home/rent-admin">
                <div class="menu-item">
                  <el-icon class="icon"><DataAnalysis /></el-icon>
                  <span class="label">管理</span>
                </div>
              </router-link>
            </nav>
          </div>
          <div class="bottom">
            <div class="bottom-item" title="全屏" @click="onSwitchFullScreen">
              <el-icon><FullScreen /></el-icon>
            </div>
            <div class="bottom-item" title="退出" @click="onLogout">
              <span class="icon iconfont icon-exit" />
            </div>
          </div>
        </div>
      </div>
      <div class="content-box">
        <router-view v-slot="{ Component, route }">
          <keep-alive>
            <component :is="Component" v-if="route.meta.keepAlive" :key="route.name" />
          </keep-alive>
          <component :is="Component" v-if="!route.meta.keepAlive" :key="route.name" />
        </router-view>
      </div>
    </div>
    <UserInfo ref="userInfoRef" />
    <FullImage ref="fullImageRef" />
    <GroupInfo ref="groupInfoRef" />
    <RtcPrivateVideo ref="rtcPrivateVideoRef" />
    <RtcGroupVideo ref="rtcGroupVideoRef" />
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, provide, ref, watch } from 'vue';
import { useRouter } from 'vue-router';
import { storeToRefs } from 'pinia';
import { ElMessage, ElMessageBox } from 'element-plus';
import { DataAnalysis, FullScreen } from '@element-plus/icons-vue';
import HeadImage from '@/components/common/HeadImage.vue';
import UserInfo from '@/components/common/UserInfo.vue';
import FullImage from '@/components/common/FullImage.vue';
import GroupInfo from '@/components/group/GroupInfo.vue';
import RtcPrivateVideo from '@/components/rtc/RtcPrivateVideo.vue';
import type { PrivateRtcInfo } from '@/components/rtc/RtcPrivateVideo.vue';
import RtcGroupVideo from '@/components/rtc/RtcGroupVideo.vue';
import { loadPrivateOfflineMessage } from '@/api/privateMessage';
import type { PrivateMessageVO } from '@/api/privateMessage/types';
import { loadGroupOfflineMessage } from '@/api/groupMessage';
import type { GroupMessageVO } from '@/api/groupMessage/types';
import type { GroupVO } from '@/api/group/types';
import { initDB, getDB } from '@/db';
import { useChatStore } from '@/stores/chat';
import type { ChatMessage, ForceLogoutData } from '@/types';
import type { FriendVO } from '@/api/friend/types';
import { useFriendStore } from '@/stores/friend';
import { useGroupStore } from '@/stores/group';
import { useUserStore } from '@/stores/user';
import { useConfigStore } from '@/stores/config';
import * as auth from '@/utils/auth';
import eventBus, { type EventBusEvents, type FullImagePayload } from '@/utils/eventBus';
import * as wsApi from '@/utils/wssocket';
import { MESSAGE_TYPE, MESSAGE_STATUS, CONVERSATION_TYPE, FORCE_LOGOUT_TYPE } from '@/utils/enums';
import { isNormal, isTip, isAction, isRtcPrivate, isRtcGroup } from '@/utils/messageType';
import { setTitleTip } from '@/utils/title';
import tipAudioUrl from '@/assets/audio/tip.mp3';

const router = useRouter();
const chatStore = useChatStore();
const friendStore = useFriendStore();
const groupStore = useGroupStore();
const userStore = useUserStore();
const configStore = useConfigStore();
const { fullScreen } = storeToRefs(configStore);
const { userInfo } = storeToRefs(userStore);
const mine = computed(() => userInfo.value);
const reconnecting = ref(false);
const isExit = ref(false);
provide('wsReconnecting', reconnecting);
const privateMessagesBuffer = ref<ChatMessage[]>([]);
const groupMessagesBuffer = ref<ChatMessage[]>([]);
let audio: HTMLAudioElement | null = null;
let lastPlayAudioTime = Date.now() - 1000;
const rtcPrivateVideoRef = ref<InstanceType<typeof RtcPrivateVideo>>();
const rtcGroupVideoRef = ref<InstanceType<typeof RtcGroupVideo>>();
const userInfoRef = ref<InstanceType<typeof UserInfo>>();
const fullImageRef = ref<InstanceType<typeof FullImage>>();
const groupInfoRef = ref<InstanceType<typeof GroupInfo>>();

const unreadCount = computed(() => {
  let count = 0;
  chatStore.conversations.forEach((conv) => {
    if (!conv.isDnd) {
      count += conv.unreadCount;
    }
  });
  return count;
});

const formatBadge = (count: number) => (count > 99 ? '99+' : String(count));

const unloadStore = () => {
  friendStore.clear();
  groupStore.clear();
  chatStore.clear();
  userStore.clear();
};

const onExit = () => {
  isExit.value = true;
  unloadStore();
  wsApi.close(3000);
  auth.clearLoginSession(true);
  try {
    getDB().close();
  } catch {
    // DB 未初始化时忽略
  }
  void router.push('/login');
};

const onLogout = async () => {
  try {
    await ElMessageBox.confirm('确定要退出登录吗？', '退出登录', {
      confirmButtonText: '确定',
      cancelButtonText: '取消',
      type: 'warning'
    });
    onExit();
  } catch {}
};

const loadFriendInfo = (id: number): FriendVO => {
  const friend = friendStore.findFriend(id);
  if (!friend) {
    return {
      id,
      nickName: '未知用户',
      headImage: '',
      isDnd: false,
      isTop: false
    };
  }
  return friend;
};

const loadGroupInfo = (id: number): GroupVO => {
  const group = groupStore.findGroup(id);
  if (!group) {
    return {
      id,
      name: '未知群聊',
      showGroupName: '未知群聊',
      headImageThumb: '',
      isDnd: false,
      isTop: false
    };
  }
  return group;
};

const playAudioTip = () => {
  // 防止过于密集播放
  if (Date.now() - lastPlayAudioTime > 1000) {
    lastPlayAudioTime = Date.now();
    if (!audio) {
      audio = new Audio();
      audio.src = tipAudioUrl;
    }
    void audio.play();
  }
};

const handlePrivateOfflineMessage = async (messages: PrivateMessageVO[]) => {
  if (!messages?.length) {
    return;
  }
  const userId = mine.value.id;
  const grouped = new Map<number, ChatMessage[]>();
  for (const raw of messages) {
    const m = raw as ChatMessage;
    m.selfSend = m.sendId == userId;
    const friendId = m.selfSend ? m.recvId! : m.sendId!;
    let list = grouped.get(friendId);
    if (!list) {
      list = [];
      grouped.set(friendId, list);
    }
    list.push(m);
  }
  for (const [friendId, list] of grouped.entries()) {
    const convKey = getDB().buildConversationKey(CONVERSATION_TYPE.PRIVATE, friendId);
    const isNew = !chatStore.conversationMap.has(convKey);
    if (isNew) {
      const friend = loadFriendInfo(friendId);
      await chatStore.openChat({
        type: CONVERSATION_TYPE.PRIVATE,
        targetId: friend.id,
        showName: friend.nickName,
        headImage: friend.headImage,
        isDnd: friend.isDnd,
        isTop: friend.isTop
      });
    }
    await chatStore.mergeOfflineMessages(convKey, list, { isNewConversation: isNew });
  }
};

const handleGroupOfflineMessage = async (messages: GroupMessageVO[]) => {
  if (!messages?.length) {
    return;
  }
  const userId = mine.value.id;
  const grouped = new Map<number, ChatMessage[]>();
  for (const raw of messages) {
    const m = raw as ChatMessage;
    m.selfSend = m.sendId == userId;
    const groupId = m.groupId!;
    let list = grouped.get(groupId);
    if (!list) {
      list = [];
      grouped.set(groupId, list);
    }
    list.push(m);
  }
  for (const [groupId, list] of grouped.entries()) {
    const convKey = getDB().buildConversationKey(CONVERSATION_TYPE.GROUP, groupId);
    const isNew = !chatStore.conversationMap.has(convKey);
    if (isNew) {
      const group = loadGroupInfo(groupId);
      await chatStore.openChat({
        type: CONVERSATION_TYPE.GROUP,
        targetId: group.id,
        showName: group.showGroupName,
        headImage: group.headImageThumb,
        isDnd: group.isDnd,
        isTop: group.isTop
      });
    }
    await chatStore.mergeOfflineMessages(convKey, list, { isNewConversation: isNew });
  }
};

const insertPrivateMessage = async (friend: FriendVO, m: ChatMessage) => {
  const convKey = getDB().buildConversationKey(CONVERSATION_TYPE.PRIVATE, friend.id);
  // 打开会话
  await chatStore.openChat({
    type: CONVERSATION_TYPE.PRIVATE,
    targetId: friend.id,
    showName: friend.nickName,
    headImage: friend.headImage,
    isDnd: friend.isDnd,
    isTop: friend.isTop
  });
  // 统一入口：乱序缓冲、去重、顺序释放并自动通知 chat-box
  await chatStore.receiveMessage(convKey, m as ChatMessage, { source: 'realtime' });
};

const insertGroupMessage = async (group: GroupVO, m: ChatMessage) => {
  const convKey = getDB().buildConversationKey(CONVERSATION_TYPE.GROUP, group.id);
  // 打开会话
  await chatStore.openChat({
    type: CONVERSATION_TYPE.GROUP,
    targetId: group.id,
    showName: group.showGroupName,
    headImage: group.headImageThumb,
    isDnd: group.isDnd,
    isTop: group.isTop
  });
  // 统一入口：乱序缓冲、去重、顺序释放并自动通知 chat-box
  await chatStore.receiveMessage(convKey, m as ChatMessage, { source: 'realtime' });
};

const handlePrivateMessage = async (m: ChatMessage) => {
  // 标记这条消息是不是自己发的
  m.selfSend = m.sendId == mine.value.id;
  // 好友id
  const friendId = m.selfSend ? m.recvId! : m.sendId!;
  // 会话信息
  const convKey = getDB().buildConversationKey(CONVERSATION_TYPE.PRIVATE, friendId);
  // 消息已读处理，清空已读数量
  if (m.type == MESSAGE_TYPE.READED) {
    await chatStore.resetUnreadCount(convKey);
    return;
  }
  // 消息回执处理,更新对方已读位置
  if (m.type == MESSAGE_TYPE.RECEIPT) {
    const messageId = JSON.parse(m.content).id;
    if (messageId > 0) {
      await chatStore.readedMessage(convKey, messageId);
    }
    return;
  }
  // 消息撤回（经统一有序入口处理，避免早于原消息到达时丢失撤回）
  if (m.type == MESSAGE_TYPE.RECALL) {
    if (!chatStore.conversationMap.has(convKey)) {
      const friend = loadFriendInfo(friendId);
      await chatStore.openChat({
        type: CONVERSATION_TYPE.PRIVATE,
        targetId: friend.id,
        showName: friend.nickName,
        headImage: friend.headImage,
        isDnd: friend.isDnd,
        isTop: friend.isTop
      });
    }
    await chatStore.recallMessage(convKey, m as ChatMessage);
    return;
  }
  // 新增好友
  if (m.type == MESSAGE_TYPE.FRIEND_NEW) {
    await friendStore.addFriend(JSON.parse(m.content as string));
    return;
  }
  // 删除好友
  if (m.type == MESSAGE_TYPE.FRIEND_DEL) {
    let delVersion: number | undefined;
    if (m.content) {
      try {
        const parsed = JSON.parse(m.content as string);
        if (parsed && parsed.version != null) {
          delVersion = Number(parsed.version);
        }
      } catch {
        // 兼容旧服务端空内容或非 JSON 内容
      }
    }
    await friendStore.removeFriend(friendId, delVersion);
    return;
  }
  // 好友在线状态
  if (m.type == MESSAGE_TYPE.FRIEND_ONLINE) {
    friendStore.updateOnlineStatus(JSON.parse(m.content as string));
    return;
  }
  // 对好友设置免打扰
  if (m.type == MESSAGE_TYPE.FRIEND_DND) {
    const isDnd = JSON.parse(m.content as string);
    await friendStore.setDnd(friendId, isDnd);
    await chatStore.setDnd(convKey, isDnd);
    return;
  }
  // 对好友设置会话置顶
  if (m.type == MESSAGE_TYPE.FRIEND_TOP) {
    const isTop = JSON.parse(m.content as string);
    await friendStore.setTop(friendId, isTop);
    await chatStore.setTop(convKey, isTop);
    return;
  }
  // 单人webrtc 信令
  if (m.type != null && isRtcPrivate(m.type)) {
    rtcPrivateVideoRef.value?.onRTCMessage(m as never);
    return;
  }
  // 消息插入（去重与乱序缓冲均在 chatStore 统一入口完成）
  if (m.type != null && (isNormal(m.type) || isTip(m.type) || isAction(m.type))) {
    const friend = loadFriendInfo(friendId);
    await insertPrivateMessage(friend, m);
  }
};

const handleGroupMessage = async (m: ChatMessage) => {
  // 标记这条消息是不是自己发的
  m.selfSend = m.sendId == mine.value.id;
  // 会话信息
  const convKey = getDB().buildConversationKey(CONVERSATION_TYPE.GROUP, m.groupId!);
  // 消息已读处理
  if (m.type == MESSAGE_TYPE.READED) {
    // 我已读对方的消息，清空已读数量
    await chatStore.resetUnreadCount(convKey);
    await chatStore.resetAtMessage(convKey);
    return;
  }
  // 消息回执处理
  if (m.type == MESSAGE_TYPE.RECEIPT) {
    // 更新消息已读人数
    await chatStore.updateMessage(convKey, {
      localId: m.localId,
      readedCount: m.readedCount,
      receiptOk: m.receiptOk
    } as ChatMessage);
    return;
  }
  // 消息撤回（经统一有序入口处理，避免早于原消息到达时丢失撤回）
  if (m.type == MESSAGE_TYPE.RECALL) {
    if (!chatStore.conversationMap.has(convKey)) {
      const group = loadGroupInfo(m.groupId!);
      await chatStore.openChat({
        type: CONVERSATION_TYPE.GROUP,
        targetId: group.id,
        showName: group.showGroupName,
        headImage: group.headImageThumb,
        isDnd: group.isDnd,
        isTop: group.isTop
      });
    }
    await chatStore.recallMessage(convKey, m as ChatMessage);
    return;
  }
  // 新增群
  if (m.type == MESSAGE_TYPE.GROUP_NEW) {
    await groupStore.addGroup(JSON.parse(m.content as string));
    return;
  }
  // 删除群
  if (m.type == MESSAGE_TYPE.GROUP_DEL) {
    await groupStore.removeGroup(m.groupId);
    return;
  }
  // 对群设置免打扰
  if (m.type == MESSAGE_TYPE.GROUP_DND) {
    const isDnd = JSON.parse(m.content as string);
    await groupStore.setDnd(m.groupId!, isDnd);
    await chatStore.setDnd(convKey, isDnd);
    return;
  }
  // 对群设置会话置顶
  if (m.type == MESSAGE_TYPE.GROUP_TOP) {
    const isTop = JSON.parse(m.content as string);
    await groupStore.setTop(m.groupId!, isTop);
    await chatStore.setTop(convKey, isTop);
    return;
  }
  // 群视频信令（开源版仅占位，不处理）
  if (m.type != null && isRtcGroup(m.type)) {
    rtcGroupVideoRef.value?.onRTCMessage();
    return;
  }
  // 插入群聊消息
  if (m.type != null && (isNormal(m.type) || isTip(m.type) || isAction(m.type))) {
    const group = loadGroupInfo(m.groupId!);
    await insertGroupMessage(group, m);
  }
};

const pullOfflineMessage = () => {
  const timeStamp = Date.now();
  chatStore.setLoading(true);
  const maxPrivateMessageId = chatStore.findMaxMessageId(CONVERSATION_TYPE.PRIVATE);
  const maxGroupMessageId = chatStore.findMaxMessageId(CONVERSATION_TYPE.GROUP);
  Promise.all([loadPrivateOfflineMessage(maxPrivateMessageId), loadGroupOfflineMessage(maxGroupMessageId)])
    .then(async (messages) => {
      // 处理离线消息
      await handlePrivateOfflineMessage(messages[0] || []);
      await handleGroupOfflineMessage(messages[1] || []); // 处理缓冲区收到的实时消息
      for (const m of privateMessagesBuffer.value) {
        await handlePrivateMessage(m);
      }
      for (const m of groupMessagesBuffer.value) {
        await handleGroupMessage(m);
      } // 清空缓冲区
      privateMessagesBuffer.value = [];
      groupMessagesBuffer.value = []; // 关闭加载离线标记
      chatStore.setLoading(false);
      // 断线恢复与尾部消息校验：补齐未闭环缺口并核对各会话服务端最新序号
      void chatStore.recoverAfterReconnect();
      // 打印耗时
      const size = (messages[0]?.length || 0) + (messages[1]?.length || 0);
      console.log('加载离线消息耗时:', Date.now() - timeStamp, ',消息数量:', size);
    })
    .catch((e) => {
      console.log(e);
      ElMessage.error('拉取离线消息失败');
      onExit();
    });
};

const onReconnectWs = () => {
  // 重连成功
  reconnecting.value = false;
  // 重新加载群和好友
  Promise.all([friendStore.pullFriends(), groupStore.pullGroups()])
    .then(() => {
      // 拉取离线消息
      pullOfflineMessage();
      // 刷新好友在线状态
      void friendStore.refreshOnline();
    })
    .catch(() => {
      ElMessage.error('初始化失败');
      onExit();
    });
};

const reconnectWs = () => {
  if (isExit.value) {
    return;
  }
  // 记录标志
  reconnecting.value = true;
  const accessToken = sessionStorage.getItem('accessToken');
  if (!accessToken) {
    onExit();
    return;
  }
  if (!auth.isAccessTokenExpired(accessToken)) {
    wsApi.reconnect(import.meta.env.VITE_APP_WS_URL, accessToken);
    return;
  }
  if (!auth.getRefreshToken()) {
    onExit();
    return;
  }
  auth
    .refreshLogin()
    .then((data) => wsApi.reconnect(import.meta.env.VITE_APP_WS_URL, data.accessToken))
    .catch(() => {
      setTimeout(() => reconnectWs(), 3000);
    });
};

const loadStore = async () => {
  await userStore.loadUser();
  const db = await initDB();
  if (!userStore.userInfo.id) {
    throw new Error('用户信息异常');
  }
  db.open(userStore.userInfo.id);
  // 加载好友要在加载会话前面，否则好友在线状态不显示
  await friendStore.loadFriend();
  await Promise.all([groupStore.loadGroup(), configStore.loadConfig(), chatStore.loadConversations()]);
};

const initRealtime = () => {
  isExit.value = false;
  const token = sessionStorage.getItem('accessToken') || '';
  // ws初始化
  wsApi.onConnect(() => {
    if (reconnecting.value) {
      onReconnectWs();
    } else {
      // 加载离线消息
      pullOfflineMessage();
    }
  });
  wsApi.onMessage((cmd, data) => {
    const message = data as ChatMessage;
    if (cmd === 2) {
      handleForceLogout(data as ForceLogoutData);
    } else if (cmd === 3) {
      // 收到即回执，不等处理完成：缓冲区里的消息也已经到达客户端
      if (message?.id && message.recvId == mine.value.id) {
        wsApi.ack(message.id);
      }
      if (chatStore.loading) {
        // 如果正在拉取离线消息，先放进缓存区，等待消息拉取完成再处理，防止消息乱序
        privateMessagesBuffer.value.push(message);
      } else {
        // 插入私聊消息
        void handlePrivateMessage(message);
      }
    } else if (cmd === 4) {
      if (chatStore.loading) {
        // 如果正在拉取离线消息，先放进缓存区，等待消息拉取完成再处理，防止消息乱序
        groupMessagesBuffer.value.push(message);
      } else {
        // 插入群聊消息
        void handleGroupMessage(message);
      }
    } else if (cmd === 5) {
      // 处理系统消息
      handleSystemMessage(message);
    } else if (cmd === 8) {
      // P3-08 / P3-10 / P4-11 / P2-04 慢连接恢复后的尾序号核对提示：
      // 对未知对端（首条消息降级）先补齐会话，再分批触发全部群聊与私聊会话强制核对与补拉
      const hint = data as { groupTails?: Record<string, number>; privateTails?: Record<string, number> } | null;
      void (async () => {
        const convKeys: string[] = [];
        const seen = new Set<string>();
        if (hint?.groupTails && typeof hint.groupTails === 'object') {
          for (const groupIdStr of Object.keys(hint.groupTails)) {
            const gid = Number(groupIdStr);
            if (!gid) continue;
            const convKey = getDB().buildConversationKey(CONVERSATION_TYPE.GROUP, gid);
            if (!chatStore.conversationMap.has(convKey)) {
              const group = loadGroupInfo(gid);
              await chatStore.openChat({
                type: CONVERSATION_TYPE.GROUP,
                targetId: group.id,
                showName: group.showGroupName,
                headImage: group.headImageThumb,
                isDnd: group.isDnd,
                isTop: group.isTop
              });
            }
            if (!seen.has(convKey)) {
              seen.add(convKey);
              convKeys.push(convKey);
            }
          }
        }
        if (hint?.privateTails && typeof hint.privateTails === 'object') {
          for (const friendIdStr of Object.keys(hint.privateTails)) {
            const fid = Number(friendIdStr);
            if (!fid) continue;
            const convKey = getDB().buildConversationKey(CONVERSATION_TYPE.PRIVATE, fid);
            if (!chatStore.conversationMap.has(convKey)) {
              const friend = loadFriendInfo(fid);
              await chatStore.openChat({
                type: CONVERSATION_TYPE.PRIVATE,
                targetId: friend.id,
                showName: friend.showNickName,
                headImage: friend.headImage,
                isDnd: friend.isDnd,
                isTop: friend.isTop
              });
            }
            if (!seen.has(convKey)) {
              seen.add(convKey);
              convKeys.push(convKey);
            }
          }
        }
        if (convKeys.length > 0) {
          await chatStore.verifyConversationsTail(convKeys, true);
        }
      })();
    }
  });
  wsApi.onClose((e) => {
    const event = e as CloseEvent;
    if (event?.code !== 3000) {
      // 断线重连
      reconnectWs();
    }
  });
  wsApi.connect(import.meta.env.VITE_APP_WS_URL, token);
};

const goSetting = () => {
  void router.push('/home/setting');
};

const closeAllBox = () => {
  userInfoRef.value?.close();
  groupInfoRef.value?.close();
};

const onOpenUserInfo = ({ user, pos }: EventBusEvents['openUserInfo']) => {
  // 打开用户卡片
  nextTick(() => userInfoRef.value?.open(user, pos));
};

const onOpenGroupInfo = ({ group, pos }: EventBusEvents['openGroupInfo']) => {
  // 打开群卡片
  nextTick(() => groupInfoRef.value?.open(group, pos));
};

const onOpenFullImage = (payload: FullImagePayload) => {
  // 图片大图：支持单图 url，或 { convKey, url } 会话图库
  nextTick(() => fullImageRef.value?.open(payload));
};

const onOpenPrivateVideo = (rtcInfo: unknown) => {
  // 进入单人视频通话
  nextTick(() => rtcPrivateVideoRef.value?.open(rtcInfo as PrivateRtcInfo));
};

const onOpenGroupVideo = () => {
  // 开源版多人通话入口（商业版说明）
  nextTick(() => rtcGroupVideoRef.value?.open());
};

const handleForceLogout = (data: ForceLogoutData) => {
  isExit.value = true;
  wsApi.close(3000);
  if (data.type === FORCE_LOGOUT_TYPE.BANNED) {
    void ElMessageBox.alert(`您的账号已被管理员封禁,原因:${data.reason || ''}`, '账号被封禁', {
      confirmButtonText: '确定',
      callback: () => onExit()
    });
    return;
  }
  if (data.type === FORCE_LOGOUT_TYPE.UNREG) {
    void ElMessageBox.alert('您的账号已注销', '提示', {
      confirmButtonText: '确定',
      callback: () => onExit()
    });
    return;
  }
  void ElMessageBox.alert('您已在其他地方登录，将被强制下线', '强制下线通知', {
    confirmButtonText: '确定',
    callback: () => onExit()
  });
};

const handleSystemMessage = (_msg: ChatMessage) => {
  // 系统消息（封禁改走 cmd=2 FORCE_LOGOUT）
};

const onSwitchFullScreen = () => {
  configStore.setFullScreen(!fullScreen.value);
};

watch(
  unreadCount,
  (newCount) => {
    setTitleTip(newCount > 0 ? `${newCount}条未读` : '');
  },
  { immediate: true }
);

const onVisibilityChange = () => {
  if (document.visibilityState === 'visible' && !chatStore.loading && !isExit.value) {
    const keys = chatStore.conversations.slice(0, 30).map((c) => c.key);
    if (chatStore.activeConversation && !keys.includes(chatStore.activeConversation.key)) {
      keys.unshift(chatStore.activeConversation.key);
    }
    void chatStore.verifyConversationsTail(keys, false);
  }
};

onMounted(() => {
  chatStore.setOnCommittedAudioHook((convKey, committed, source) => {
    if (source === 'offline' || chatStore.loading) {
      return;
    }
    const conv = chatStore.conversationMap.get(convKey);
    if (!conv || conv.isDnd) {
      return;
    }
    const shouldAlert = committed.some(
      (m) => !m.selfSend && !m.deleted && m.type != null && isNormal(m.type) && m.status != MESSAGE_STATUS.READED
    );
    if (shouldAlert) {
      playAudioTip();
    }
  });
  document.addEventListener('visibilitychange', onVisibilityChange);
  eventBus.on('openUserInfo', onOpenUserInfo);
  eventBus.on('openGroupInfo', onOpenGroupInfo);
  eventBus.on('openFullImage', onOpenFullImage);
  eventBus.on('openPrivateVideo', onOpenPrivateVideo);
  eventBus.on('openGroupVideo', onOpenGroupVideo);
  wsApi.close();
  void loadStore()
    .then(() => {
      initRealtime();
    })
    .catch(() => {
      ElMessage.error('初始化失败');
      onExit();
    });
});

onUnmounted(() => {
  chatStore.setOnCommittedAudioHook(null);
  document.removeEventListener('visibilitychange', onVisibilityChange);
  eventBus.off('openUserInfo', onOpenUserInfo);
  eventBus.off('openGroupInfo', onOpenGroupInfo);
  eventBus.off('openFullImage', onOpenFullImage);
  eventBus.off('openPrivateVideo', onOpenPrivateVideo);
  eventBus.off('openGroupVideo', onOpenGroupVideo);
  wsApi.close();
});
</script>

<style scoped lang="scss">
.home-page {
  height: 100%;
  width: 100%;
  display: flex;
  justify-content: center;
  align-items: center;
  border-radius: 4px;
  overflow: hidden;
  background: var(--im-color-primary-light-9);

  .app-container {
    width: 62vw;
    height: 80vh;
    display: flex;
    min-height: 660px;
    min-width: 970px;
    position: absolute;
    border-radius: 4px;
    overflow: hidden;
    box-shadow: var(--im-box-shadow-dark);
    transition: 0.2s;

    &.fullscreen {
      transition: 0.2s;
      width: 100vw;
      height: 100vh;
    }
  }

  .navi-bar {
    width: 70px;
    flex-shrink: 0;
    background: linear-gradient(180deg, var(--im-color-primary-light-1) 0%, var(--im-color-primary-light-2) 100%);
    padding-top: 25px;

    .navi-bar-box {
      height: 100%;
      display: flex;
      flex-direction: column;
      justify-content: space-between;
      align-items: center;

      .bottom {
        margin-bottom: 25px;
      }
    }

    .link {
      text-decoration: none;
      outline: none;

      &.router-link-active .menu-item {
        color: #fff;
        background: rgba(255, 255, 255, 0.18);
      }

      &:not(.router-link-active) .menu-item:hover {
        color: #fff;
        background: rgba(255, 255, 255, 0.1);
      }
    }

    .menu-item {
      position: relative;
      width: 50px;
      min-height: 50px;
      padding: 6px 0;
      display: flex;
      flex-direction: column;
      justify-content: center;
      align-items: center;
      gap: 4px;
      border-radius: 10px;
      color: rgba(255, 255, 255, 0.8);
      cursor: pointer;

      .icon {
        font-size: 24px;
        line-height: 1;
      }

      .label {
        font-size: 10px;
        line-height: 1;
        white-space: nowrap;
      }

      .unread-text {
        position: absolute;
        top: 2px;
        right: 2px;
        min-width: 16px;
        height: 16px;
        padding: 0 4px;
        border-radius: 8px;
        background: var(--im-color-danger);
        color: #fff;
        font-size: 10px;
        font-weight: 600;
        line-height: 16px;
        text-align: center;
        white-space: nowrap;
        box-sizing: border-box;
      }
    }

    .avatar {
      display: flex;
      justify-content: center;
      margin-bottom: 10px;
      cursor: pointer;
    }

    .menu {
      display: flex;
      flex-direction: column;
      align-items: center;
      margin-top: 32px;
      gap: 24px;
    }

    .bottom-item {
      display: flex;
      justify-content: center;
      align-items: center;
      height: 45px;
      width: 100%;
      cursor: pointer;
      color: rgba(255, 255, 255, 0.7);
      font-size: 22px;

      .icon,
      .el-icon {
        font-size: 22px;
      }

      &:hover {
        color: #fff;
      }
    }
  }

  .content-box {
    flex: 1;
    padding: 0;
    background: var(--im-background);
    text-align: center;
    overflow: hidden;
  }
}
</style>
