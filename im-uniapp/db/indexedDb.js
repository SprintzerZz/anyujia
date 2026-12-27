import Dexie from 'dexie';
import DB, { RECENT_EMOJI_MAX } from "./db.js";
import {
	buildShardKey,
	computeShardIdsForRange,
	extractRangeFromShards,
	extractRecentFromShards,
	groupMessagesByShard,
	mergeMessagesIntoShard,
	selectShardsToEvict
} from './shardedMessageCache.js';

const DB_NAME_PREFIX = 'im-app-';

class ImIndexedDB extends DB {
	constructor() {
		super();
		this.db = null;
	}

	open(userId) {
		super.open(userId);
		this.db = new Dexie(DB_NAME_PREFIX + userId);
		this.db.version(4).stores({
			config: 'key',
			conversations: 'key',
			messages: 'localId,id,[convKey+seqNo+sendTime]',
			friends: 'id',
			groups: 'id'
		});
		this.db.version(5).stores({
			config: 'key',
			conversations: 'key',
			messages: 'localId,id,[convKey+seqNo+sendTime]',
			friends: 'id',
			groups: 'id',
			recentEmojis: 'text,usedAt'
		});
		this.db.version(6).stores({
			config: 'key',
			conversations: 'key',
			messages: 'localId,id,[convKey+seqNo+sendTime]',
			friends: 'id',
			groups: 'id',
			recentEmojis: 'text,usedAt',
			messageShards: 'shardKey,convKey,[convKey+shardId],lastAccessAt',
			convShardMeta: 'convKey,updatedAt'
		});
	}

	close() {
		this.db && this.db.close();
	}


	async loadAllConversations() {
		return this.db.conversations.toArray();
	}

	async deleteConversationByKey(convKey) {
		return this.db.transaction('rw', [this.db.conversations, this.db.messages, this.db.messageShards, this.db.convShardMeta], async () => {
			await this.db.conversations.delete(convKey);
			await this.db.messages.where("convKey").equals(convKey).delete();
			await this.db.messageShards.where("convKey").equals(convKey).delete();
			await this.db.convShardMeta.delete(convKey);
		});
	}

	async findConversationByKey(key) {
		return this.db.conversations.get(key);
	}

	async saveConversation(conversation) {
		return this.db.conversations.put(conversation);
	}

	async saveConversationAndMessage(conversations, messages) {
		await this.db.transaction('rw', [this.db.conversations, this.db.messages, this.db.messageShards], async () => {
			await this.db.conversations.bulkPut(conversations);
			await this.db.messages.bulkPut(messages);
			await this._upsertShardsInTx(messages);
		});
		if (messages && messages.length >= 20) {
			this.pruneColdShards().catch(() => {});
		}
	}

	async _upsertShardsInTx(messages) {
		const groups = groupMessagesByShard(messages);
		if (!groups.size) return;
		const keys = Array.from(groups.keys());
		const existingList = await this.db.messageShards.bulkGet(keys);
		const now = Date.now();
		const toPut = [];
		for (let i = 0; i < keys.length; i++) {
			const bucket = groups.get(keys[i]);
			toPut.push(mergeMessagesIntoShard(bucket.convKey, bucket.shardId, existingList[i], bucket.messages, now));
		}
		await this.db.messageShards.bulkPut(toPut);
	}

	async findPageMessage(convKey, minSeqNo, maxSeqNo) {
		const shardIds = computeShardIdsForRange(minSeqNo, maxSeqNo);
		if (shardIds.length > 0 && shardIds.length <= 20) {
			const keys = shardIds.map((id) => buildShardKey(convKey, id));
			const shards = await this.db.messageShards.bulkGet(keys);
			const present = shards.filter(Boolean);
			if (present.length > 0) {
				const now = Date.now();
				this.db.messageShards.bulkPut(present.map((s) => Object.assign({}, s, { lastAccessAt: now }))).catch(() => {});
				const fromShards = extractRangeFromShards(present, minSeqNo, maxSeqNo);
				if (present.length === shardIds.length && fromShards.length > 0) {
					return fromShards;
				}
			}
		}
		const lower = [convKey, minSeqNo, 0];
		const upper = [convKey, maxSeqNo, Infinity];
		const messages = await this.db.messages
			.where('[convKey+seqNo+sendTime]')
			.between(lower, upper, true, true)
			.toArray();
		return messages;
	}

	async deleteMessageByLocalId(localId) {
		const existing = await this.db.messages.where('localId').equals(localId).first();
		await this.db.messages.update(localId, { deleted: true });
		if (existing && existing.convKey && existing.seqNo && Number(existing.seqNo) > 0) {
			await this._upsertShardsInTx([Object.assign({}, existing, { deleted: true })]);
		}
	}

	async deleteMessageByConvKey(convKey) {
		return this.db.transaction('rw', [this.db.messages, this.db.messageShards, this.db.convShardMeta], async () => {
			await this.db.messages.where("convKey").equals(convKey).delete();
			await this.db.messageShards.where("convKey").equals(convKey).delete();
			await this.db.convShardMeta.delete(convKey);
		});
	}

	async saveMessage(message) {
		return this.db.transaction('rw', [this.db.messages, this.db.messageShards], async () => {
			await this.db.messages.put(message);
			await this._upsertShardsInTx([message]);
		});
	}

	async findMessageById(convKey, messageId) {
		return await this.db.messages
			.where('convKey')
			.equals(convKey)
			.filter(m => m.id == messageId)
			.first();
	}

	async findMessageByLocalId(localId) {
		return await this.db.messages.where('localId').equals(localId).first();
	}

	async findMessageByConvKey(convKey) {
		return this.db.messages.where("convKey").equals(convKey).toArray();
	}

	async findRecentMessagesByConvKey(convKey, limit) {
		const tailShards = await this.db.messageShards
			.where('[convKey+shardId]')
			.between([convKey, Dexie.minKey], [convKey, Dexie.maxKey], true, true)
			.reverse()
			.limit(Math.max(2, Math.ceil(limit / 100) + 1))
			.toArray();
		if (tailShards.length > 0) {
			const fromShards = extractRecentFromShards(tailShards, limit);
			if (fromShards.length >= limit || tailShards.length < 2) {
				const now = Date.now();
				this.db.messageShards.bulkPut(tailShards.map((s) => Object.assign({}, s, { lastAccessAt: now }))).catch(() => {});
				return fromShards;
			}
		}
		const messages = await this.db.messages
			.where('[convKey+seqNo+sendTime]')
			.between([convKey, Dexie.minKey, 0], [convKey, Dexie.maxKey, Infinity], true, true)
			.reverse()
			.limit(limit)
			.toArray();
		return messages.reverse();
	}

	async loadConvSkipRanges(convKey) {
		const meta = await this.db.convShardMeta.get(convKey);
		return meta && meta.skipRanges ? meta.skipRanges.map((r) => ({ ...r })) : [];
	}

	async saveConvSkipRanges(convKey, skipRanges) {
		const existing = await this.db.convShardMeta.get(convKey);
		await this.db.convShardMeta.put({
			convKey,
			skipRanges: skipRanges || [],
			minCachedSeqNo: (existing && existing.minCachedSeqNo) || 0,
			maxCachedSeqNo: (existing && existing.maxCachedSeqNo) || 0,
			shardCount: (existing && existing.shardCount) || 0,
			updatedAt: Date.now()
		});
	}

	async pruneColdShards(opts) {
		const allShards = await this.db.messageShards.toArray();
		const evictKeys = selectShardsToEvict(allShards, opts);
		if (!evictKeys.length) return 0;
		await this.db.messageShards.bulkDelete(evictKeys);
		return evictKeys.length;
	}

	async findAllFriends() {
		return await this.db.friends.toArray();
	}

	async saveFriends(friends) {
		await this.db.friends.bulkPut(friends);
	}

	async saveFriend(friend) {
		return await this.db.friends.put(friend);
	}

	async syncAllFriends(friends) {
		return this.db.transaction('rw', this.db.config, this.db.friends, async () => {
			const config = {
				key: 'lastSyncFriendTime',
				val: new Date().getTime()
			}
			await this.db.config.put(config);
			await this.db.friends.clear();
			await this.db.friends.bulkAdd(friends);
		});
	}

	async findLastSyncFriendsTime(friends) {
		const config = await this.db.config.where('key').equals('lastSyncFriendTime').first();
		return config ? config.val : 0;
	}

	async findAllGroups() {
		return await this.db.groups.toArray();
	}

	async saveGroups(groups) {
		await this.db.groups.bulkPut(groups);
	}

	async saveGroup(group) {
		return await this.db.groups.put(group);
	}

	async syncAllGroups(groups) {
		return this.db.transaction('rw', this.db.config, this.db.groups, async () => {
			const config = {
				key: 'lastSyncGroupTime',
				val: new Date().getTime()
			}
			await this.db.config.put(config);
			await this.db.groups.clear();
			await this.db.groups.bulkAdd(groups);
		});
	}

	async findLastSyncGroupsTime(groups) {
		const config = await this.db.config.where('key').equals('lastSyncGroupTime').first();
		return config ? config.val : 0;
	}

	async findRecentEmojis(limit = RECENT_EMOJI_MAX) {
		const list = await this.db.recentEmojis
			.orderBy('usedAt')
			.reverse()
			.limit(limit)
			.toArray();
		return list.map(item => item.text);
	}

	async addRecentEmoji(text) {
		await this.db.recentEmojis.put({ text, usedAt: Date.now() });
		const count = await this.db.recentEmojis.count();
		if (count > RECENT_EMOJI_MAX) {
			const oldItems = await this.db.recentEmojis
				.orderBy('usedAt')
				.limit(count - RECENT_EMOJI_MAX)
				.toArray();
			await this.db.recentEmojis.bulkDelete(oldItems.map(item => item.text));
		}
	}
}


export default ImIndexedDB;