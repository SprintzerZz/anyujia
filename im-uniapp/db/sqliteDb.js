import DB, { RECENT_EMOJI_MAX } from "./db.js";
import * as sqliteDriver from './sqliteDriver.js';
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

class ImSqliteDB extends DB {
	constructor() {
		super();
		this.dbName = '';
		this.dbPath = '';
	}

	async open(userId) {
		this.userId = userId;
		this.dbName = DB_NAME_PREFIX + userId;
		this.dbPath = `_doc/${this.dbName}.db`;
		if (!this._isOpenDatabase()) {
			await this._openDatabase();
		}
		await this._executeSql(`
			CREATE TABLE IF NOT EXISTS conversations (
				"key" TEXT PRIMARY KEY,
				"data" TEXT NOT NULL
			)
		`);
		await this._executeSql(`
			CREATE TABLE IF NOT EXISTS messages (
				"localId" TEXT PRIMARY KEY,
				"id" INTEGER,
				"convKey" TEXT NOT NULL,
				"sendTime" INTEGER NOT NULL,
				"seqNo" INTEGER,
				"data" TEXT NOT NULL
			)
		`);
		await this._executeSql(`
			CREATE TABLE IF NOT EXISTS config (
				"key" TEXT PRIMARY KEY,
				"val" INTEGER
			)
		`);
		await this._executeSql(`
			CREATE TABLE IF NOT EXISTS friends (
				"id" INTEGER PRIMARY KEY,
				"data" TEXT NOT NULL
			)
		`);
		await this._executeSql(`
			CREATE TABLE IF NOT EXISTS groups (
				"id" INTEGER PRIMARY KEY,
				"data" TEXT NOT NULL
			)
		`);
		await this._executeSql(`
			CREATE TABLE IF NOT EXISTS recent_emojis (
				"text" TEXT PRIMARY KEY,
				"usedAt" INTEGER NOT NULL
			)
		`);
		await this._executeSql(`
			CREATE TABLE IF NOT EXISTS message_shards (
				"shardKey" TEXT PRIMARY KEY,
				"convKey" TEXT NOT NULL,
				"shardId" INTEGER NOT NULL,
				"minSeqNo" INTEGER NOT NULL,
				"maxSeqNo" INTEGER NOT NULL,
				"messageCount" INTEGER NOT NULL,
				"data" TEXT NOT NULL,
				"updatedAt" INTEGER NOT NULL,
				"lastAccessAt" INTEGER NOT NULL
			)
		`);
		await this._executeSql(`
			CREATE TABLE IF NOT EXISTS conv_shard_meta (
				"convKey" TEXT PRIMARY KEY,
				"data" TEXT NOT NULL,
				"updatedAt" INTEGER NOT NULL
			)
		`);
		await this._executeSql('CREATE INDEX IF NOT EXISTS idx_messages_id ON messages(id)');
		await this._executeSql('CREATE INDEX IF NOT EXISTS idx_messages_conv_key ON messages(convKey)');
		await this._executeSql(
			'CREATE INDEX IF NOT EXISTS idx_messages_conv_seq_time ON messages(convKey, seqNo, sendTime)');
		await this._executeSql('CREATE INDEX IF NOT EXISTS idx_shards_conv_shard ON message_shards(convKey, shardId)');
		await this._executeSql('CREATE INDEX IF NOT EXISTS idx_shards_lru ON message_shards(lastAccessAt)');
	}

	async close() {
		if (!this._isOpenDatabase()) {
			return;
		}
		await sqliteDriver.closeDatabase(this.dbName);
	}

	async loadAllConversations() {
		const rows = await this._selectSql('SELECT data FROM conversations');
		return rows.map((row) => JSON.parse(row.data));
	}

	async deleteConversationByKey(convKey) {
		await this._begin();
		try {
			await this._executeSql(`DELETE FROM conversations WHERE "key" = ${this._text(convKey)}`);
			await this._executeSql(`DELETE FROM messages WHERE "convKey" = ${this._text(convKey)}`);
			await this._executeSql(`DELETE FROM message_shards WHERE "convKey" = ${this._text(convKey)}`);
			await this._executeSql(`DELETE FROM conv_shard_meta WHERE "convKey" = ${this._text(convKey)}`);
			await this._commit();
		} catch (e) {
			await this._rollback();
			throw e;
		}
	}

	async findConversationByKey(key) {
		const rows = await this._selectSql(
			`SELECT data FROM conversations WHERE "key" = ${this._text(key)} LIMIT 1`);
		return rows.length ? JSON.parse(rows[0].data) : undefined;
	}

	async saveConversation(conversation) {
		await this._executeSql(`
			INSERT OR REPLACE INTO conversations("key", "data")
			VALUES(${this._text(conversation.key)}, ${this._text(JSON.stringify(conversation))})
		`);
	}

	async saveConversationAndMessage(conversations, messages) {
		const MESSAGE_BATCH_SIZE = 1000;
		await this._begin();
		try {
			if (conversations.length) {
				const convValues = conversations
					.map((c) => `(${this._text(c.key)}, ${this._text(JSON.stringify(c))})`)
					.join(',');
				await this._executeSql(`
					INSERT OR REPLACE INTO conversations("key", "data")
					VALUES ${convValues}
				`);
			}
			if (messages.length) {
				for (let i = 0; i < messages.length; i += MESSAGE_BATCH_SIZE) {
					const batch = messages.slice(i, i + MESSAGE_BATCH_SIZE);
					const msgValues = batch.map((message) => {
						return `(${this._text(message.localId)}, ${this._number(message.id)},
							${this._text(message.convKey)}, ${message.sendTime},
							${this._number(message.seqNo)}, ${this._text(JSON.stringify(message))})`;
					}).join(',');
					await this._executeSql(`
						INSERT OR REPLACE INTO messages("localId", "id", "convKey", "sendTime", "seqNo", "data")
						VALUES ${msgValues}
					`);
				}
				await this._upsertShards(messages);
			}
			await this._commit();
			if (messages.length >= 20) {
				this.pruneColdShards().catch(() => {});
			}
		} catch (e) {
			await this._rollback();
			throw e;
		}
	}

	async _upsertShards(messages) {
		const groups = groupMessagesByShard(messages);
		if (!groups.size) return;
		const keys = Array.from(groups.keys());
		const inClause = keys.map((k) => this._text(k)).join(',');
		const existingRows = await this._selectSql(
			`SELECT shardKey, convKey, shardId, minSeqNo, maxSeqNo, messageCount, data, updatedAt, lastAccessAt FROM message_shards WHERE "shardKey" IN (${inClause})`
		);
		const existingMap = new Map();
		for (const row of existingRows) {
			existingMap.set(row.shardKey, {
				shardKey: row.shardKey,
				convKey: row.convKey,
				shardId: Number(row.shardId),
				minSeqNo: Number(row.minSeqNo),
				maxSeqNo: Number(row.maxSeqNo),
				messageCount: Number(row.messageCount),
				messages: JSON.parse(row.data),
				updatedAt: Number(row.updatedAt),
				lastAccessAt: Number(row.lastAccessAt)
			});
		}
		const now = Date.now();
		const values = [];
		for (const key of keys) {
			const bucket = groups.get(key);
			const next = mergeMessagesIntoShard(bucket.convKey, bucket.shardId, existingMap.get(key), bucket.messages, now);
			values.push(
				`(${this._text(next.shardKey)}, ${this._text(next.convKey)}, ${this._number(next.shardId)}, ` +
				`${this._number(next.minSeqNo)}, ${this._number(next.maxSeqNo)}, ${this._number(next.messageCount)}, ` +
				`${this._text(JSON.stringify(next.messages))}, ${this._number(next.updatedAt)}, ${this._number(next.lastAccessAt)})`
			);
		}
		if (values.length) {
			await this._executeSql(`
				INSERT OR REPLACE INTO message_shards("shardKey", "convKey", "shardId", "minSeqNo", "maxSeqNo", "messageCount", "data", "updatedAt", "lastAccessAt")
				VALUES ${values.join(',')}
			`);
		}
	}

	/**
	 * 加载某个会话的历史消息（优先命中 SQLite 本地消息分片，未命中时回退 messages 表）
	 */
	async findPageMessage(convKey, minSeqNo, maxSeqNo) {
		const shardIds = computeShardIdsForRange(minSeqNo, maxSeqNo);
		if (shardIds.length > 0 && shardIds.length <= 20) {
			const keys = shardIds.map((id) => buildShardKey(convKey, id));
			const inClause = keys.map((k) => this._text(k)).join(',');
			const shardRows = await this._selectSql(
				`SELECT shardKey, convKey, shardId, data FROM message_shards WHERE "shardKey" IN (${inClause})`
			);
			if (shardRows.length > 0) {
				const shards = shardRows.map((r) => ({
					shardKey: r.shardKey,
					convKey: r.convKey,
					shardId: Number(r.shardId),
					messages: JSON.parse(r.data)
				}));
				const now = Date.now();
				this._executeSql(
					`UPDATE message_shards SET "lastAccessAt" = ${this._number(now)} WHERE "shardKey" IN (${inClause})`
				).catch(() => {});
				const fromShards = extractRangeFromShards(shards, minSeqNo, maxSeqNo);
				if (shardRows.length === shardIds.length && fromShards.length > 0) {
					return fromShards;
				}
			}
		}
		const rows = await this._selectSql(`
			SELECT data FROM messages
			WHERE "convKey" = ${this._text(convKey)}
			  AND "seqNo" >= ${this._number(minSeqNo)}
			  AND "seqNo" <= ${this._number(maxSeqNo)}
			ORDER BY "seqNo" ASC, "sendTime" ASC
		`);
		return rows.map((row) => JSON.parse(row.data));
	}

	async deleteMessageByLocalId(localId) {
		await this._executeSql(`DELETE FROM messages WHERE "localId" = ${this._text(localId)}`);
	}

	async deleteMessageByConvKey(convKey) {
		await this._executeSql(`DELETE FROM messages WHERE "convKey" = ${this._text(convKey)}`);
		await this._executeSql(`DELETE FROM message_shards WHERE "convKey" = ${this._text(convKey)}`);
		await this._executeSql(`DELETE FROM conv_shard_meta WHERE "convKey" = ${this._text(convKey)}`);
	}

	async saveMessage(message) {
		await this._executeSql(`
			INSERT OR REPLACE INTO messages("localId", "id", "convKey", "sendTime", "seqNo", "data")
			VALUES(
				${this._text(message.localId)},
				${this._number(message.id)},
				${this._text(message.convKey)},
				${message.sendTime},
				${this._number(message.seqNo)},
				${this._text(JSON.stringify(message))}
			)
		`);
		await this._upsertShards([message]);
	}

	async findMessageById(convKey, messageId) {
		const rows = await this._selectSql(
			`SELECT data FROM messages WHERE "convKey" = ${this._text(convKey)} AND "id" = ${this._number(messageId)} LIMIT 1`);
		return rows.length ? JSON.parse(rows[0].data) : undefined;
	}

	async findMessageByLocalId(localId) {
		const rows = await this._selectSql(
			`SELECT data FROM messages WHERE "localId" = ${this._text(localId)} LIMIT 1`);
		return rows.length ? JSON.parse(rows[0].data) : undefined;
	}

	async findMessageByConvKey(convKey) {
		const rows = await this._selectSql(`
			SELECT data FROM messages
			WHERE "convKey" = ${this._text(convKey)}
			ORDER BY "sendTime" ASC, "localId" ASC
		`);
		return rows.map((row) => JSON.parse(row.data));
	}

	async findRecentMessagesByConvKey(convKey, limit) {
		const shardLimit = Math.max(2, Math.ceil(limit / 100) + 1);
		const shardRows = await this._selectSql(`
			SELECT shardKey, convKey, shardId, data FROM message_shards
			WHERE "convKey" = ${this._text(convKey)}
			ORDER BY "shardId" DESC
			LIMIT ${this._number(shardLimit)}
		`);
		if (shardRows.length > 0) {
			const shards = shardRows.map((r) => ({
				shardKey: r.shardKey,
				convKey: r.convKey,
				shardId: Number(r.shardId),
				messages: JSON.parse(r.data)
			}));
			const fromShards = extractRecentFromShards(shards, limit);
			if (fromShards.length >= limit || shardRows.length < 2) {
				return fromShards;
			}
		}
		const rows = await this._selectSql(`
			SELECT data FROM messages
			WHERE "convKey" = ${this._text(convKey)}
			ORDER BY "seqNo" DESC, "sendTime" DESC, "localId" DESC
			LIMIT ${this._number(limit)}
		`);
		return rows.map((row) => JSON.parse(row.data)).reverse();
	}

	async loadConvSkipRanges(convKey) {
		const rows = await this._selectSql(
			`SELECT data FROM conv_shard_meta WHERE "convKey" = ${this._text(convKey)} LIMIT 1`
		);
		if (!rows.length) return [];
		const parsed = JSON.parse(rows[0].data);
		return Array.isArray(parsed.skipRanges) ? parsed.skipRanges : [];
	}

	async saveConvSkipRanges(convKey, skipRanges) {
		const now = Date.now();
		const payload = JSON.stringify({ skipRanges: skipRanges || [] });
		await this._executeSql(`
			INSERT OR REPLACE INTO conv_shard_meta("convKey", "data", "updatedAt")
			VALUES(${this._text(convKey)}, ${this._text(payload)}, ${this._number(now)})
		`);
	}

	async pruneColdShards(opts) {
		const rows = await this._selectSql(
			'SELECT shardKey, convKey, shardId, lastAccessAt FROM message_shards'
		);
		const metaList = rows.map((r) => ({
			shardKey: r.shardKey,
			convKey: r.convKey,
			shardId: Number(r.shardId),
			lastAccessAt: Number(r.lastAccessAt)
		}));
		const evictKeys = selectShardsToEvict(metaList, opts);
		if (!evictKeys.length) return 0;
		const inClause = evictKeys.map((k) => this._text(k)).join(',');
		await this._executeSql(`DELETE FROM message_shards WHERE "shardKey" IN (${inClause})`);
		return evictKeys.length;
	}

	async findAllFriends() {
		const rows = await this._selectSql('SELECT data FROM friends');
		return rows.map((row) => JSON.parse(row.data));
	}

	async saveFriends(friends) {
		if (!friends.length) {
			return;
		}
		const values = friends
			.map((friend) => `(${this._number(friend.id)}, ${this._text(JSON.stringify(friend))})`)
			.join(',');
		await this._executeSql(`
			INSERT OR REPLACE INTO friends("id", "data")
			VALUES ${values}
		`);
	}

	async saveFriend(friend) {
		await this._executeSql(`
			INSERT OR REPLACE INTO friends("id", "data")
			VALUES(${this._number(friend.id)}, ${this._text(JSON.stringify(friend))})
		`);
	}

	async syncAllFriends(friends) {
		await this._executeSql(`DELETE FROM config WHERE "key" = 'lastSyncFriendTime'`);
		await this._executeSql('DELETE FROM friends');
		if (friends.length) {
			const values = friends
				.map((friend) => `(${this._number(friend.id)}, ${this._text(JSON.stringify(friend))})`)
				.join(',');
			await this._executeSql(`
				INSERT INTO friends("id", "data")
				VALUES ${values}
			`);
		}
		await this._executeSql(`
			INSERT OR REPLACE INTO config("key", "val")
			VALUES('lastSyncFriendTime', ${Date.now()})
		`);
	}

	async findLastSyncFriendsTime() {
		const rows = await this._selectSql(
			`SELECT val FROM config WHERE "key" = 'lastSyncFriendTime' LIMIT 1`);
		return rows.length ? Number(rows[0].val) : 0;
	}

	async findAllGroups() {
		const rows = await this._selectSql('SELECT data FROM groups');
		return rows.map((row) => JSON.parse(row.data));
	}

	async saveGroups(groups) {
		if (!groups.length) {
			return;
		}
		const values = groups
			.map((group) => `(${this._number(group.id)}, ${this._text(JSON.stringify(group))})`)
			.join(',');
		await this._executeSql(`
			INSERT OR REPLACE INTO groups("id", "data")
			VALUES ${values}
		`);
	}

	async saveGroup(group) {
		await this._executeSql(`
			INSERT OR REPLACE INTO groups("id", "data")
			VALUES(${this._number(group.id)}, ${this._text(JSON.stringify(group))})
		`);
	}

	async syncAllGroups(groups) {
		await this._executeSql(`DELETE FROM config WHERE "key" = 'lastSyncGroupTime'`);
		await this._executeSql('DELETE FROM groups');
		if (groups.length) {
			const values = groups
				.map((group) => `(${this._number(group.id)}, ${this._text(JSON.stringify(group))})`)
				.join(',');
			await this._executeSql(`
				INSERT INTO groups("id", "data")
				VALUES ${values}
			`);
		}
		await this._executeSql(`
			INSERT OR REPLACE INTO config("key", "val")
			VALUES('lastSyncGroupTime', ${Date.now()})
		`);
	}

	async findLastSyncGroupsTime() {
		const rows = await this._selectSql(
			`SELECT val FROM config WHERE "key" = 'lastSyncGroupTime' LIMIT 1`);
		return rows.length ? Number(rows[0].val) : 0;
	}

	async findRecentEmojis(limit = RECENT_EMOJI_MAX) {
		const rows = await this._selectSql(`
			SELECT "text" FROM recent_emojis
			ORDER BY "usedAt" DESC
			LIMIT ${limit}
		`);
		return rows.map((row) => row.text);
	}

	async addRecentEmoji(text) {
		await this._executeSql(`
			INSERT OR REPLACE INTO recent_emojis("text", "usedAt")
			VALUES(${this._text(text)}, ${Date.now()})
		`);
		const countRows = await this._selectSql('SELECT COUNT(*) AS cnt FROM recent_emojis');
		const count = Number(countRows[0]?.cnt || 0);
		if (count > RECENT_EMOJI_MAX) {
			const oldRows = await this._selectSql(`
				SELECT "text" FROM recent_emojis
				ORDER BY "usedAt" ASC
				LIMIT ${count - RECENT_EMOJI_MAX}
			`);
			for (const row of oldRows) {
				await this._executeSql(`DELETE FROM recent_emojis WHERE "text" = ${this._text(row.text)}`);
			}
		}
	}

	_openDatabase() {
		return sqliteDriver.openDatabase(this.dbName, this.dbPath);
	}

	_isOpenDatabase() {
		return sqliteDriver.isOpenDatabase(this.dbName, this.dbPath);
	}

	_selectSql(sql) {
		return sqliteDriver.selectSql(this.dbName, sql);
	}

	_executeSql(sql) {
		return sqliteDriver.executeSql(this.dbName, sql);
	}

	_begin() {
		return this._executeSql('BEGIN');
	}

	_commit() {
		return this._executeSql('COMMIT');
	}

	_rollback() {
		return this._executeSql('ROLLBACK');
	}

	_text(value) {
		if (value === null || value === undefined) {
			return 'NULL';
		}
		return `'${String(value).replace(/'/g, "''")}'`;
	}

	_number(value) {
		if (value === null || value === undefined || value === '') {
			return 'NULL';
		}
		return Number(value);
	}
}

export default ImSqliteDB;