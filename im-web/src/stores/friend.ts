import { defineStore } from 'pinia';
import { ref } from 'vue';
import { listFriend, listFriendOnline } from '@/api/friend';
import type { FriendVO, UserOnlineVO } from '@/api/friend/types';
import { getDB } from '@/db';
import { TERMINAL_TYPE } from '@/utils/enums';
import { isToday } from '@/utils/date';

export const useFriendStore = defineStore('friend', () => {
  const friends = ref<FriendVO[]>([]);
  const friendMap = ref(new Map<number, FriendVO>());
  const findFriend = (userId?: number) => {
    if (userId == null) return undefined;
    return friendMap.value.get(userId);
  };

  const isFriend = (userId?: number) => {
    const f = findFriend(userId);
    return !!(f && !f.deleted);
  };

  const init = (list: FriendVO[]) => {
    friends.value = list;
    friendMap.value.clear();
    list.forEach((f) => {
      if (f.id != null) friendMap.value.set(f.id, f);
    });
  };

  // P1-07 & P2-R01：统一的好友关系版本判定规则（供实时添加/删除、增量同步 append 及持久化共用）
  const shouldAcceptFriendUpdate = (
    existing: FriendVO | undefined,
    incomingVersion?: number | null,
    incomingDeleted?: boolean
  ) => {
    if (!existing) return true;
    const curVer = existing.version;
    if (curVer != null && incomingVersion != null) {
      if (incomingVersion < curVer) return false;
      if (incomingVersion === curVer && existing.deleted && !incomingDeleted) return false;
      return true;
    }
    if (curVer != null && curVer > 0 && incomingVersion == null && !incomingDeleted) {
      return false;
    }
    return true;
  };

  const append = (list: FriendVO[]) => {
    const accepted: FriendVO[] = [];
    list.forEach((f) => {
      if (f.id == null) return;
      if (friendMap.value.has(f.id)) {
        const friend = friendMap.value.get(f.id)!;
        if (!shouldAcceptFriendUpdate(friend, f.version, !!f.deleted)) {
          return;
        }
        const mergedDeleted = f.version != null && friend.version != null && f.version === friend.version
          ? Boolean(friend.deleted || f.deleted)
          : Boolean(f.deleted);
        Object.assign(friend, f, { deleted: mergedDeleted });
        accepted.push(friend);
      } else {
        friends.value.push(f);
        friendMap.value.set(f.id, f);
        accepted.push(f);
      }
    });
    return accepted;
  };

  const resetOnline = (list: FriendVO[]) => {
    list.forEach((f) => {
      f.online = false;
      f.onlineWeb = false;
      f.onlineApp = false;
    });
  };

  const updateFriend = async (friend: FriendVO) => {
    const f = findFriend(friend.id);
    if (!f) return;
    // P1-07 & P2-R01：按好友关系版本号拒绝旧事件倒退覆盖新状态
    if (!shouldAcceptFriendUpdate(f, friend.version, !!friend.deleted)) {
      return;
    }
    friend.online = f.online;
    friend.onlineWeb = f.onlineWeb;
    friend.onlineApp = f.onlineApp;
    Object.assign(f, friend);
    await getDB().saveFriend(f);
  };

  const removeFriend = async (id?: number, version?: number) => {
    if (id == null) return;
    let friend = findFriend(id);
    if (!friend) {
      // P2-R01：本地好友不存在时仍持久化删除墓碑版本，防止迟到的旧版本添加事件复活已删除好友
      friend = { id, deleted: true, version: version ?? 0 } as FriendVO;
      friends.value.push(friend);
      friendMap.value.set(id, friend);
      await getDB().saveFriend(friend);
      return;
    }
    if (!shouldAcceptFriendUpdate(friend, version, true)) {
      return;
    }
    friend.deleted = true;
    if (version != null && (friend.version == null || version > friend.version)) {
      friend.version = version;
    }
    await getDB().saveFriend(friend);
  };

  const addFriend = async (friend: FriendVO) => {
    if (friend.id != null && friendMap.value.has(friend.id)) {
      await updateFriend(friend);
    } else if (friend.id != null) {
      friends.value.unshift(friend);
      friendMap.value.set(friend.id, friend);
      await getDB().saveFriend(friend);
    }
  };

  const updateOnlineStatus = (onlineData: UserOnlineVO) => {
    const friend = findFriend(onlineData.userId);
    if (!friend) return;
    if (onlineData.terminal == TERMINAL_TYPE.WEB) {
      friend.onlineWeb = onlineData.online;
    } else if (onlineData.terminal == TERMINAL_TYPE.APP) {
      friend.onlineApp = onlineData.online;
    }
    friend.online = !!(friend.onlineWeb || friend.onlineApp);
  };

  const setDnd = async (id: number, isDnd: boolean) => {
    const friend = findFriend(id);
    if (!friend) return;
    friend.isDnd = isDnd;
    await getDB().saveFriend(friend);
  };

  const setTop = async (id: number, isTop: boolean) => {
    const friend = findFriend(id);
    if (!friend) return;
    friend.isTop = isTop;
    await getDB().saveFriend(friend);
  };

  const clear = () => {
    friends.value = [];
    friendMap.value.clear();
  };

  const pullFriends = async () => {
    const version = Math.max(0, ...friends.value.map((f) => f.version || 0));
    const list = await listFriend(version);
    resetOnline(list);
    const accepted = append(list);
    if (accepted.length > 0) {
      await getDB().saveFriends(accepted);
    }
  };

  const refreshOnline = async () => {
    const onlines = await listFriendOnline();
    resetOnline(friends.value);
    onlines.forEach((online) => updateOnlineStatus(online));
  };

  const loadFriend = async () => {
    const lastSyncTime = await getDB().findLastSyncFriendsTime();
    if (!lastSyncTime || !isToday(new Date(lastSyncTime))) {
      const list = await listFriend();
      resetOnline(list);
      init(list);
      await getDB().syncAllFriends(list);
      console.log('全量同步好友信息');
    } else {
      const list = (await getDB().findAllFriends()) as FriendVO[];
      resetOnline(list);
      init(list);
      await pullFriends();
      console.log('增量同步好友信息');
    }
    refreshOnline();
  };
  return {
    friends,
    friendMap,
    init,
    append,
    resetOnline,
    updateFriend,
    removeFriend,
    addFriend,
    updateOnlineStatus,
    setDnd,
    setTop,
    clear,
    pullFriends,
    refreshOnline,
    loadFriend,
    findFriend,
    isFriend
  };
});
