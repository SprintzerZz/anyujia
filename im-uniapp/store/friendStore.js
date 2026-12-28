import { defineStore } from 'pinia';
import { toRaw } from 'vue';
import http from '@/common/request';
import { TERMINAL_TYPE } from '@/common/enums.js';
import { getDB } from '@/db/index.js';
import { isToday } from '@/common/date.js';

// P1-07 & P2-R01：统一的好友关系版本判定规则（供实时添加/删除、增量同步 append 及持久化共用）
function shouldAcceptFriendUpdate(existing, incomingVersion, incomingDeleted) {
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
}

export default defineStore('friendStore', {
	state: () => {
		return {
			friends: [],
			friendMap: new Map()
		}
	},
	actions: {
		init(friends) {
			this.friends = friends;
			this.friendMap.clear();
			friends.forEach(f => this.friendMap.set(f.id, f))
		},
		append(friends) {
			const accepted = [];
			friends.forEach(f => {
				if (f == null || f.id == null) return;
				if (this.friendMap.has(f.id)) {
					const friend = this.friendMap.get(f.id);
					if (!shouldAcceptFriendUpdate(friend, f.version, !!f.deleted)) {
						return;
					}
					const mergedDeleted = f.version != null && friend.version != null && f.version === friend.version
						? Boolean(friend.deleted || f.deleted)
						: Boolean(f.deleted);
					Object.assign(friend, f, { deleted: mergedDeleted });
					accepted.push(toRaw(friend));
				} else {
					this.friends.push(f);
					this.friendMap.set(f.id, f);
					accepted.push(toRaw(f));
				}
			})
			return accepted;
		},
		resetOnline(friends) {
			friends.forEach(f => {
				f.online = false;
				f.onlineWeb = false;
				f.onlineApp = false;
			})
		},
		async updateFriend(friend) {
			const f = this.findFriend(friend.id);
			if (!f) return;
			// P1-07 & P2-R01：按好友关系版本号拒绝旧事件倒退覆盖新状态
			if (!shouldAcceptFriendUpdate(f, friend.version, !!friend.deleted)) {
				return;
			}
			friend.online = f.online;
			friend.onlineWeb = f.onlineWeb;
			friend.onlineApp = f.onlineApp;
			Object.assign(f, friend);
			await getDB().saveFriend(toRaw(f));
		},
		async removeFriend(id, version) {
			if (id == null) return;
			let friend = this.findFriend(id);
			if (!friend) {
				// P2-R01：本地好友不存在时仍持久化删除墓碑版本，防止迟到的旧版本添加事件复活已删除好友
				friend = { id, deleted: true, version: version ?? 0 };
				this.friends.push(friend);
				this.friendMap.set(id, friend);
				await getDB().saveFriend(toRaw(friend));
				return;
			}
			if (!shouldAcceptFriendUpdate(friend, version, true)) {
				return;
			}
			friend.deleted = true;
			if (version != null && (friend.version == null || version > friend.version)) {
				friend.version = version;
			}
			await getDB().saveFriend(toRaw(friend));
		},
		async addFriend(friend) {
			if (friend && friend.id != null && this.friendMap.has(friend.id)) {
				await this.updateFriend(friend)
			} else if (friend && friend.id != null) {
				this.friends.unshift(friend);
				this.friendMap.set(friend.id, friend);
				await getDB().saveFriend(toRaw(friend));
			}
		},
		updateOnlineStatus(onlineData) {
			const friend = this.findFriend(onlineData.userId);
			if (onlineData.terminal == TERMINAL_TYPE.WEB) {
				friend.onlineWeb = onlineData.online;
			} else if (onlineData.terminal == TERMINAL_TYPE.APP) {
				friend.onlineApp = onlineData.online;
			}
			friend.online = friend.onlineWeb || friend.onlineApp;
		},
		async setDnd(id, isDnd) {
			const friend = this.findFriend(id);
			friend.isDnd = isDnd;
			await getDB().saveFriend(toRaw(friend));
		},
		async setTop(id, isTop) {
			const friend = this.findFriend(id);
			friend.isTop = isTop;
			await getDB().saveFriend(toRaw(friend));
		},
		clear() {
			this.friends = [];
			this.friendMap.clear();
		},
		async pullFriends() {
			const version = Math.max(0, ...this.friends.map(f => f.version || 0));
			const friends = await http({ url: '/friend/list?version=' + version });
			this.resetOnline(friends);
			const accepted = this.append(friends);
			if (accepted.length > 0) {
				await getDB().saveFriends(accepted);
			}
		},
		async refreshOnline() {
			const onlines = await http({ url: '/friend/online' });
			this.resetOnline(this.friends);
			onlines.forEach(online => this.updateOnlineStatus(online));
		},
		async loadFriend() {
			const lastSyncTime = await getDB().findLastSyncFriendsTime();
			if (!lastSyncTime || !isToday(new Date(lastSyncTime))) {
				// 每日首次登录进行全量同步
				const friends = await http({ url: '/friend/list' });
				await getDB().syncAllFriends(friends);
				this.resetOnline(friends);
				this.init(friends);
				console.log("全量同步好友信息")
			} else {
				// 从本地数据库加载
				const friends = await getDB().findAllFriends();
				this.resetOnline(friends);
				this.init(friends);
				// 从服务器增量拉取
				await this.pullFriends();
				console.log("增量同步好友信息")
			}
			this.refreshOnline();
		}
	},
	getters: {
		findFriend: (state) => (userId) => {
			return state.friendMap.get(userId);
		},
		isFriend: (state) => (userId) => {
			let f = state.findFriend(userId)
			return f && !f.deleted
		}
	}
})