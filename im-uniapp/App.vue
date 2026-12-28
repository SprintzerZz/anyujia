<script>
import { chatStore, friendStore, groupStore, configStore, userStore, rentStore } from '@/store/stores.js'
import { SYSTEM_NOTIFY_MSG_TYPE, NOTIFICATION_TYPE } from '@/common/house.js'
import http from './common/request';
import * as msgType from './common/messageType';
import * as enums from './common/enums';
import * as wsApi from './common/wssocket';
import { isAccessTokenExpired } from './common/auth';
import UNI_APP from '@/.env.js'

export default {
	data() {
		return {
			isExit: false, // 是否已退出
			audioTip: null,
			lastPlayAudioTime: 0,
			reconnecting: false, // 正在重连标志
			privateMessagesBuffer: [],
			groupMessagesBuffer: [],
			pushClientId: "", // uni-push 设备标识
			pendingPushPayload: null, // 点击通知启动时数据尚未加载完，暂存待跳转的会话
		}
	},
	methods: {
		init() {
			this.reconnecting = false;
			this.isExit = false;
			chatStore.setOnCommittedAudioHook((convKey, committed, source) => {
				if (source === 'offline' || chatStore.loading) {
					return;
				}
				const conv = chatStore.conversationMap.get(convKey);
				if (!conv || conv.isDnd) {
					return;
				}
				const shouldAlert = committed.some(
					m => !m.selfSend && !m.deleted && msgType.isNormal(m.type) && m.status != enums.MESSAGE_STATUS.READED
				);
				if (shouldAlert) {
					this.playAudioTip();
				}
			});
			// 加载数据
			this.loadStore().then(() => {
				// 初始化websocket
				this.initWebSocket();
				// 上报推送设备
				this.bindPushDevice();
			}).catch(e => {
				console.log(e);
				this.exit();
			})
		},
		initWebSocket() {
			let loginInfo = uni.getStorageSync("loginInfo")
			wsApi.connect(UNI_APP.WS_URL, loginInfo.accessToken);
			wsApi.onConnect(() => {
				if (this.reconnecting) {
					// 重连成功
					this.onReconnectWs();
				} else {
					// 加载离线消息
					this.pullOfflineMessage();
				}
			});
			wsApi.onMessage((cmd, msgInfo) => {
				if (cmd == 2) {
					this.handleForceLogout(msgInfo);
				} else if (cmd == 3) {
					// 收到即回执，不等处理完成：缓冲区里的消息也已经到达客户端
					if (msgInfo && msgInfo.id && msgInfo.recvId == userStore.userInfo.id) {
						wsApi.ack(msgInfo.id);
					}
					if (chatStore.loading) {
						// 如果正在拉取离线消息，先存入缓存区，等待消息拉取完成再处理，防止消息乱序
						this.privateMessagesBuffer.push(msgInfo);
					} else {
						// 插入私聊消息
						this.handlePrivateMessage(msgInfo);
					}
				} else if (cmd == 4) {
					if (chatStore.loading) {
						// 如果正在拉取离线消息，先存入缓存区，等待消息拉取完成再处理，防止消息乱序
						this.groupMessagesBuffer.push(msgInfo);
					} else {
						// 插入群聊消息
						this.handleGroupMessage(msgInfo);
					}
				} else if (cmd == 5) {
					// 系统消息
					this.handleSystemMessage(msgInfo);
				} else if (cmd == 8) {
					// P3-08 / P3-10 / P4-11 / P2-04 慢连接恢复后的尾序号核对提示：
					// 对未知对端（首条消息降级）先补齐会话，再分批触发全部群聊与私聊会话强制核对与补拉
					const groupTails = msgInfo && msgInfo.groupTails;
					const privateTails = msgInfo && msgInfo.privateTails;
					(async () => {
						const convKeys = [];
						const seen = new Set();
						if (groupTails && typeof groupTails === 'object') {
							for (const groupIdStr of Object.keys(groupTails)) {
								const gid = Number(groupIdStr);
								if (!gid) continue;
								const convKey = this.$db.buildConversationKey(this.$enums.CONVERSATION_TYPE.GROUP, gid);
								if (!chatStore.conversationMap.has(convKey)) {
									const group = this.loadGroupInfo(gid);
									await chatStore.openChat({
										type: this.$enums.CONVERSATION_TYPE.GROUP,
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
						if (privateTails && typeof privateTails === 'object') {
							for (const friendIdStr of Object.keys(privateTails)) {
								const fid = Number(friendIdStr);
								if (!fid) continue;
								const convKey = this.$db.buildConversationKey(this.$enums.CONVERSATION_TYPE.PRIVATE, fid);
								if (!chatStore.conversationMap.has(convKey)) {
									const friend = this.loadFriendInfo(fid);
									await chatStore.openChat({
										type: this.$enums.CONVERSATION_TYPE.PRIVATE,
										targetId: friend.id,
										showName: friend.showNickName,
										headImage: friend.headImage,
										companyName: friend.companyName,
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
			wsApi.onClose((res) => {
				console.log("ws断开", res);
				// 重新连接
				this.reconnectWs();
			})
		},
		async loadStore() {
			await userStore.loadUser()
			if (userStore.landlordMode) rentStore.loadPendingCount().catch(() => {});
			// 初始化数据库
			await this.$db.open(userStore.userInfo.id);
			const promises = [];
			promises.push(friendStore.loadFriend());
			promises.push(groupStore.loadGroup());
			promises.push(chatStore.loadConversations());
			promises.push(configStore.loadConfig());
			// 通知角标加载失败不影响登录
			rentStore.loadUnreadNotifyCount().catch((e) => console.log(e));
			return Promise.all(promises);
		},
		unloadStore() {
			friendStore.clear();
			groupStore.clear();
			chatStore.clear();
			configStore.clear();
			userStore.clear();
			rentStore.clear();
		},
		pullOfflineMessage() {
			let t1 = new Date().getTime();
			chatStore.setLoading(true);
			const promises = [];
			const maxPrivateMessageId = chatStore.findMaxMessageId(this.$enums.CONVERSATION_TYPE.PRIVATE);
			const maxGroupMessageId = chatStore.findMaxMessageId(this.$enums.CONVERSATION_TYPE.GROUP);
			promises.push(this.pullPrivateOfflineMessage(maxPrivateMessageId));
			promises.push(this.pullGroupOfflineMessage(maxGroupMessageId));
			Promise.all(promises).then(async (messages) => {
				let t2 = new Date().getTime();
				// 处理离线消息
				await this.handlePrivateOfflineMessage(messages[0]);
				await this.handleGroupOfflineMessage(messages[1]);
				// 处理缓冲区收到的实时消息
				for (const m of this.privateMessagesBuffer) {
					await this.handlePrivateMessage(m);
				}
				for (const m of this.groupMessagesBuffer) {
					await this.handleGroupMessage(m);
				}
				// 清空缓冲区
				this.privateMessagesBuffer = [];
				this.groupMessagesBuffer = [];
				// 关闭加载离线标记
				chatStore.setLoading(false);
				// 断线恢复与尾部消息校验：补齐未闭环缺口并核对服务端最新序号
				chatStore.recoverAfterReconnect();
				// 处理启动前点击的推送通知
				if (this.pendingPushPayload) {
					const payload = this.pendingPushPayload;
					this.pendingPushPayload = null;
					this.openChatFromPush(payload);
				}
				// 打印耗时
				let t3 = new Date().getTime();
				let size = messages[0].length + messages[1].length;
				console.log(`加载离线消息耗时:${t2 - t1},处理耗时:${t3 - t2},消息数量:${size}`)
			}).catch((e) => {
				console.log(e)
				uni.showToast({
					title: "拉取离线消息失败",
					icon: "none"
				})
				this.exit();
			})
		},
		async handlePrivateOfflineMessage(messages) {
			if (!messages || !messages.length) {
				return;
			}
			const grouped = new Map();
			for (const m of messages) {
				m.selfSend = m.sendId == this.mine.id;
				const friendId = m.selfSend ? m.recvId : m.sendId;
				let list = grouped.get(friendId);
				if (!list) {
					list = [];
					grouped.set(friendId, list);
				}
				list.push(m);
			}
			for (const [friendId, list] of grouped.entries()) {
				const convKey = this.$db.buildConversationKey(this.$enums.CONVERSATION_TYPE.PRIVATE, friendId);
				const isNew = !chatStore.conversationMap.has(convKey);
				if (isNew) {
					const friend = this.loadFriendInfo(friendId);
					await chatStore.openChat({
						type: this.$enums.CONVERSATION_TYPE.PRIVATE,
						targetId: friend.id,
						showName: friend.showNickName || friend.nickName,
						headImage: friend.headImage,
						companyName: friend.companyName,
						isDnd: friend.isDnd,
						isTop: friend.isTop
					});
				}
				await chatStore.mergeOfflineMessages(convKey, list, { isNewConversation: isNew });
			}
		},
		async handleGroupOfflineMessage(messages) {
			if (!messages || !messages.length) {
				return;
			}
			const grouped = new Map();
			for (const m of messages) {
				m.selfSend = m.sendId == this.mine.id;
				const groupId = m.groupId;
				let list = grouped.get(groupId);
				if (!list) {
					list = [];
					grouped.set(groupId, list);
				}
				list.push(m);
			}
			for (const [groupId, list] of grouped.entries()) {
				const convKey = this.$db.buildConversationKey(this.$enums.CONVERSATION_TYPE.GROUP, groupId);
				const isNew = !chatStore.conversationMap.has(convKey);
				if (isNew) {
					const group = this.loadGroupInfo(groupId);
					await chatStore.openChat({
						type: this.$enums.CONVERSATION_TYPE.GROUP,
						targetId: group.id,
						showName: group.showGroupName,
						headImage: group.headImageThumb,
						isDnd: group.isDnd,
						isTop: group.isTop
					});
				}
				await chatStore.mergeOfflineMessages(convKey, list, { isNewConversation: isNew });
			}
		},
		pullPrivateOfflineMessage(minId) {
			return this.$http({
				url: "/message/private/loadOfflineMessage?minId=" + minId,
				method: 'GET',
				timeout: 60000
			})
		},
		pullGroupOfflineMessage(minId) {
			return this.$http({
				url: "/message/group/loadOfflineMessage?minId=" + minId,
				method: 'GET',
				timeout: 60000
			})
		},
		async handlePrivateMessage(m) {
			// 标记这条消息是不是自己发的
			m.selfSend = m.sendId == userStore.userInfo.id;
			// 好友id
			const friendId = m.selfSend ? m.recvId : m.sendId;
			// 会话信息
			const convKey = this.$db.buildConversationKey(this.$enums.CONVERSATION_TYPE.PRIVATE, friendId);
			// 消息已读处理，清空已读数量
			if (m.type == this.$enums.MESSAGE_TYPE.READED) {
				await chatStore.resetUnreadCount(convKey)
				return;
			}
			// 消息回执处理,更新对方已读位置
			if (m.type == this.$enums.MESSAGE_TYPE.RECEIPT) {
				const messageId = JSON.parse(m.content).id;
				await chatStore.readedMessage(convKey, messageId)
				return;
			}
			// 消息撤回（经统一有序入口处理，避免早于原消息到达时丢失撤回）
			if (m.type == this.$enums.MESSAGE_TYPE.RECALL) {
				if (!chatStore.conversationMap.has(convKey)) {
					const friend = this.loadFriendInfo(friendId);
					await chatStore.openChat({
						type: this.$enums.CONVERSATION_TYPE.PRIVATE,
						targetId: friend.id,
						showName: friend.showNickName || friend.nickName,
						headImage: friend.headImage,
						companyName: friend.companyName,
						isDnd: friend.isDnd,
						isTop: friend.isTop
					});
				}
				await chatStore.recallMessage(convKey, m)
				return;
			}
			// 新增好友
			if (m.type == enums.MESSAGE_TYPE.FRIEND_NEW) {
				friendStore.addFriend(JSON.parse(m.content));
				return;
			}
			// 删除好友
			if (m.type == enums.MESSAGE_TYPE.FRIEND_DEL) {
				let delVersion;
				if (m.content) {
					try {
						const parsed = JSON.parse(m.content);
						if (parsed && parsed.version != null) {
							delVersion = Number(parsed.version);
						}
					} catch (e) {
						// 兼容旧服务端空内容或非 JSON 内容
					}
				}
				friendStore.removeFriend(friendId, delVersion);
				return;
			}
			// 好友在线状态更新
			if (m.type == enums.MESSAGE_TYPE.FRIEND_ONLINE) {
				friendStore.updateOnlineStatus(JSON.parse(m.content));
				return;
			}
			// 对好友设置免打扰
			if (m.type == this.$enums.MESSAGE_TYPE.FRIEND_DND) {
				friendStore.setDnd(friendId, JSON.parse(m.content));
				await chatStore.setDnd(convKey, JSON.parse(m.content));
				return;
			}
			// 对好友设置会话置顶
			if (m.type == this.$enums.MESSAGE_TYPE.FRIEND_TOP) {
				friendStore.setTop(friendId, JSON.parse(m.content));
				await chatStore.setTop(convKey, JSON.parse(m.content));
				return;
			}
			// 消息插入（去重与乱序缓冲均在 chatStore 统一入口完成）
			if (this.$msgType.isNormal(m.type) || this.$msgType.isTip(m.type) || this.$msgType.isAction(m.type)) {
				const friend = this.loadFriendInfo(friendId);
				await this.insertPrivateMessage(friend, m);
			}
		},
		async insertPrivateMessage(friend, m) {
			const convKey = this.$db.buildConversationKey(this.$enums.CONVERSATION_TYPE.PRIVATE, friend.id);
			const chatInfo = {
				type: this.$enums.CONVERSATION_TYPE.PRIVATE,
				targetId: friend.id,
				showName: friend.showNickName,
				headImage: friend.headImage,
				companyName: friend.companyName,
				isDnd: friend.isDnd,
				isTop: friend.isTop
			};
			// 打开会话
			await chatStore.openChat(chatInfo);
			// 统一入口：乱序缓冲、去重、顺序释放并自动通知 chat-box
			await chatStore.receiveMessage(convKey, m, { source: 'realtime' });
		},
		async handleGroupMessage(m) {
			// 标记这条消息是不是自己发的
			m.selfSend = m.sendId == this.mine.id;
			// 会话信息
			const convKey = this.$db.buildConversationKey(this.$enums.CONVERSATION_TYPE.GROUP, m.groupId);
			// 发送用户昵称优先显示好友备注的名字
			if (m.sendId && m.sendNickName) {
				const f = friendStore.findFriend(m.sendId);
				if (f && !f.deleted && f.remarkNickName) {
					m.sendNickName = f.remarkNickName;
				}
			}
			// 消息已读处理
			if (m.type == this.$enums.MESSAGE_TYPE.READED) {
				// 我已读对方的消息，清空已读数量
				await chatStore.resetUnreadCount(convKey)
				await chatStore.resetAtMessage(convKey)
				return;
			}
			// 消息撤回（经统一有序入口处理，避免早于原消息到达时丢失撤回）
			if (m.type == this.$enums.MESSAGE_TYPE.RECALL) {
				if (!chatStore.conversationMap.has(convKey)) {
					const group = this.loadGroupInfo(m.groupId);
					await chatStore.openChat({
						type: this.$enums.CONVERSATION_TYPE.GROUP,
						targetId: group.id,
						showName: group.showGroupName,
						headImage: group.headImageThumb,
						isDnd: group.isDnd,
						isTop: group.isTop
					});
				}
				await chatStore.recallMessage(convKey, m)
				return;
			}
			// 新增群
			if (m.type == this.$enums.MESSAGE_TYPE.GROUP_NEW) {
				groupStore.addGroup(JSON.parse(m.content));
				return;
			}
			// 删除群
			if (m.type == this.$enums.MESSAGE_TYPE.GROUP_DEL) {
				groupStore.removeGroup(m.groupId);
				return;
			}
			// 对群设置免打扰
			if (m.type == this.$enums.MESSAGE_TYPE.GROUP_DND) {
				groupStore.setDnd(m.groupId, JSON.parse(m.content));
				await chatStore.setDnd(convKey, JSON.parse(m.content));
				return;
			}
			// 对群设置会话置顶
			if (m.type == this.$enums.MESSAGE_TYPE.GROUP_TOP) {
				groupStore.setTop(m.groupId, JSON.parse(m.content));
				await chatStore.setTop(convKey, JSON.parse(m.content));
				return;
			}
			// 插入群聊消息
			if (this.$msgType.isNormal(m.type) || this.$msgType.isTip(m.type) || this.$msgType.isAction(m.type)) {
				const group = this.loadGroupInfo(m.groupId);
				await this.insertGroupMessage(group, m);
			}
		},
		async insertGroupMessage(group, m) {
			const convKey = this.$db.buildConversationKey(this.$enums.CONVERSATION_TYPE.GROUP, group.id);
			const chatInfo = {
				type: this.$enums.CONVERSATION_TYPE.GROUP,
				targetId: group.id,
				showName: group.showGroupName,
				headImage: group.headImageThumb,
				isDnd: group.isDnd,
				isTop: group.isTop
			};
			// 打开会话
			await chatStore.openChat(chatInfo);
			// 统一入口：乱序缓冲、去重、顺序释放并自动通知 chat-box
			await chatStore.receiveMessage(convKey, m, { source: 'realtime' });
		},
		handleForceLogout(data) {
			this.isExit = true;
			wsApi.close(3099);
			if (data && data.type === enums.FORCE_LOGOUT_TYPE.BANNED) {
				uni.showModal({
					content: '您的账号已被管理员封禁，原因:' + (data.reason || ''),
					showCancel: false,
				})
			} else if (data && data.type === enums.FORCE_LOGOUT_TYPE.UNREG) {
				uni.showModal({
					content: '您的账号已注销',
					showCancel: false,
				})
			} else {
				uni.showModal({
					content: '您已在其他地方登录，将被强制下线',
					showCancel: false,
				})
			}
			this.exit();
		},
		handleSystemMessage(msg) {
			if (msg.type == SYSTEM_NOTIFY_MSG_TYPE) {
				let notify = {};
				try {
					notify = JSON.parse(msg.content);
				} catch (e) {
					console.log("通知解析失败", e);
				}
				rentStore.setUnreadNotifyCount(rentStore.unreadNotifyCount + 1);
				if (userStore.landlordMode && notify.type === NOTIFICATION_TYPE.APPOINTMENT) {
					rentStore.loadPendingCount().catch(() => {});
				}
				uni.showToast({
					title: notify.title || '您有一条新通知',
					icon: 'none'
				});
			}
		},
		loadFriendInfo(id, callback) {
			let friend = friendStore.findFriend(id);
			if (!friend) {
				console.log("未知用户:", id)
				friend = {
					id: id,
					showNickName: "未知用户",
					headImage: "",
					isDnd: false,
					isTop: false
				}
			}
			return friend;
		},
		loadGroupInfo(id) {
			let group = groupStore.findGroup(id);
			if (!group) {
				group = {
					id: id,
					showGroupName: "未知群聊",
					headImageThumb: "",
					isDnd: false,
					isTop: false
				}
			}
			return group;
		},
		bindPushDevice() {
			// #ifdef APP-PLUS
			uni.getPushClientId({
				success: (res) => {
					this.pushClientId = res.cid;
					this.$http({
						url: "/push/device/bind",
						method: "POST",
						data: {
							cid: res.cid,
							platform: uni.getSystemInfoSync().platform
						}
					}).catch((e) => console.log("绑定推送设备失败", e));
				},
				fail: (e) => console.log("获取推送标识失败", e)
			});
			// #endif
		},
		unbindPushDevice() {
			const loginInfo = uni.getStorageSync("loginInfo");
			if (!this.pushClientId || !loginInfo || !loginInfo.accessToken) {
				return;
			}
			// 直接用 uni.request：退出时 token 可能已失效，不能走会触发刷新/退出的请求封装
			uni.request({
				url: UNI_APP.BASE_URL + "/push/device/unbind",
				method: "POST",
				header: {
					accessToken: loginInfo.accessToken
				},
				data: {
					cid: this.pushClientId
				}
			});
		},
		initPushListener() {
			// #ifdef APP-PLUS
			uni.onPushMessage((res) => {
				// 只处理点击通知栏；在线时服务端不会推送通知，收到的透传消息忽略
				if (res.type == 'click') {
					this.handlePushClick(res.data && res.data.payload);
				}
			});
			// #endif
		},
		handlePushClick(payload) {
			if (typeof payload == 'string') {
				try {
					payload = JSON.parse(payload);
				} catch (e) {
					return;
				}
			}
			if (!payload || !payload.targetId) {
				return;
			}
			if (chatStore.loading || !userStore.userInfo || !userStore.userInfo.id) {
				this.pendingPushPayload = payload;
				return;
			}
			this.openChatFromPush(payload);
		},
		async openChatFromPush(payload) {
			const isGroup = payload.chatType == 'GROUP';
			const type = isGroup ? this.$enums.CONVERSATION_TYPE.GROUP : this.$enums.CONVERSATION_TYPE.PRIVATE;
			let chatInfo;
			if (isGroup) {
				const group = this.loadGroupInfo(payload.targetId);
				chatInfo = {
					type: type,
					targetId: group.id,
					showName: group.showGroupName,
					headImage: group.headImageThumb,
					isDnd: group.isDnd,
					isTop: group.isTop
				};
			} else {
				const friend = this.loadFriendInfo(payload.targetId);
				chatInfo = {
					type: type,
					targetId: friend.id,
					showName: friend.showNickName,
					headImage: friend.headImage,
					isDnd: friend.isDnd,
					isTop: friend.isTop
				};
			}
			await chatStore.openChat(chatInfo);
			const convKey = this.$db.buildConversationKey(type, payload.targetId);
			uni.navigateTo({
				url: "/pages/chat/chat-box?convKey=" + convKey
			});
		},
		exit() {
			console.log("exit");
			this.isExit = true;
			chatStore.setOnCommittedAudioHook(null);
			wsApi.close(3099);
			this.unbindPushDevice();
			uni.removeStorageSync("loginInfo");
			uni.reLaunch({
				url: "/pages/login/login"
			})
			this.unloadStore();
		},
		playAudioTip() {
			// 播放间隔必须大于1s
			const interval = new Date().getTime() - this.lastPlayAudioTime;
			if (userStore.userInfo.isAudioTip && interval > 1000) {
				if (!this.audioTip) {
					this.audioTip = uni.createInnerAudioContext();
					this.audioTip.src = "/static/audio/tip.mp3";
				}
				this.lastPlayAudioTime = new Date().getTime();
				this.audioTip.play();
			}
		},
		refreshToken(loginInfo) {
			return new Promise((resolve, reject) => {
				if (!loginInfo || !loginInfo.refreshToken) {
					reject();
					return;
				}
				http({
					url: '/refreshToken',
					method: 'PUT',
					header: {
						refreshToken: loginInfo.refreshToken
					}
				}).then((newLoginInfo) => {
					uni.setStorageSync("loginInfo", newLoginInfo)
					resolve()
				}).catch((e) => {
					reject(e)
				})
			})
		},
		reconnectWs() {
			if (this.isExit) {
				return;
			}
			this.reconnecting = true;
			const loginInfo = uni.getStorageSync("loginInfo");
			if (!loginInfo || !loginInfo.accessToken) {
				this.exit();
				return;
			}
			const doReconnect = (token) => wsApi.reconnect(UNI_APP.WS_URL, token);
			if (!isAccessTokenExpired(loginInfo.accessToken)) {
				doReconnect(loginInfo.accessToken);
				return;
			}
			if (!loginInfo.refreshToken) {
				this.exit();
				return;
			}
			this.refreshToken(loginInfo).then(() => {
				doReconnect(uni.getStorageSync("loginInfo").accessToken);
			}).catch(() => {
				setTimeout(() => this.reconnectWs(), 3000);
			});
		},
		onReconnectWs() {
			this.reconnecting = false;
			// 增量同步好友和群聊
			const promises = [];
			promises.push(friendStore.pullFriends());
			promises.push(groupStore.pullGroups());
			Promise.all(promises).then(() => {
				// 加载离线消息
				this.pullOfflineMessage();
				// 刷新好友在线状态
				friendStore.refreshOnline();
			}).catch((e) => {
				console.log(e);
				this.exit();
			})
		},
		closeSplashscreen() {
			// #ifdef APP-PLUS
			// 关闭开机动画
			plus.navigator.closeSplashscreen();
			// #endif
		}
	},
	computed: {
		mine() {
			return userStore.userInfo;
		}
	},
	async onLaunch() {
		await this.$mountDb();
		this.initPushListener();
		// 登录状态校验
		let loginInfo = uni.getStorageSync("loginInfo")
		this.refreshToken(loginInfo).then(() => {
			this.closeSplashscreen();
			// #ifdef H5
			// 跳转到租房首页
			uni.switchTab({
				url: "/pages/house/house"
			})
			// #endif
			// 初始化
			this.init();
		}).catch(() => {
			// 跳转到登录页
			uni.reLaunch({
				url: "/pages/login/login",
				complete: () => this.closeSplashscreen()
			})
		})
	},
	onShow() {
		if (!chatStore.loading && !this.isExit && chatStore.conversations.length) {
			const keys = chatStore.conversations.slice(0, 30).map(c => c.key);
			if (chatStore.activeConversation && !keys.includes(chatStore.activeConversation.key)) {
				keys.unshift(chatStore.activeConversation.key);
			}
			chatStore.verifyConversationsTail(keys, false);
		}
	}
}
</script>

<style lang="scss">
@import "@/uni_modules/uview-plus/index.scss";
@import "@/im.scss";
@import url('./static/icon/iconfont.css');

page {
	background: $im-bg-linear;
}

.tab-page {
	position: relative; 
	display: flex;
	flex-direction: column;
	// #ifdef H5
	height: calc(100vh - $im-nav-bar-height);
	top: $im-nav-bar-height;
	// #endif
	// #ifdef APP
	height: calc(100vh - var(--status-bar-height) - $im-nav-bar-height); // app平台还要减去顶部手机状态栏高度
	top: calc($im-nav-bar-height + var(--status-bar-height));
	// #endif
	// #ifdef MP-WEIXIN
	height: calc(100vh - $im-nav-bar-height);
	top: $im-nav-bar-height;
	// #endif
	color: $im-text-color;
	background: $im-bg-linear;
	font-size: $im-font-size;
	font-family: $font-family;
}

.page {
	position: relative;
	// #ifdef H5
	height: calc(100vh - $im-nav-bar-height); // h5平台100vh是包含了底部高度，需要减去
	top: $im-nav-bar-height;
	// #endif
	// #ifdef APP
	height: calc(100vh - var(--status-bar-height) - $im-nav-bar-height); // app平台还要减去顶部手机状态栏高度
	top: calc($im-nav-bar-height + var(--status-bar-height));
	// #endif
	// #ifdef MP-WEIXIN
	height: calc(100vh - $im-nav-bar-height);
	top: $im-nav-bar-height;
	// #endif
	color: $im-text-color;
	background: $im-bg-linear;
	font-size: $im-font-size;
	font-family: $font-family;
}

</style>
