import Dexie, { type Table } from 'dexie';
import { toRaw } from 'vue';
import type { FriendVO } from '@/api/friend/types';
import type { GroupVO } from '@/api/group/types';
import type { ChatMessage, Conversation, SeqRange } from '@/types';
import BaseDB, { RECENT_EMOJI_MAX } from './base';
import {
  buildShardKey,
  computeShardIdsForRange,
  extractRangeFromShards,
  extractRecentFromShards,
  groupMessagesByShard,
  mergeMessagesIntoShard,
  selectShardsToEvict,
  type ConvShardMetaRecord,
  type MessageShardRecord,
  type ShardPruneOptions
} from './shardedMessageCache';

const DB_NAME_PREFIX = 'im-web-';

interface DbConfig {
  key: string;
  val: number | string;
}

interface RecentEmoji {
  text: string;
  usedAt: number;
}

/** IndexedDB structured clone 无法处理 Vue Proxy，所有写入统一在此转为纯对象 */
function cloneForIdb<T>(data: T): T {
  return JSON.parse(JSON.stringify(toRaw(data as object))) as T;
}

class ImIndexedDB extends BaseDB {
  db: Dexie | null = null;

  open(userId: number | string) {
    super.open(userId);
    this.db = new Dexie(DB_NAME_PREFIX + userId);
    this.db.version(5).stores({
      // 配置表
      config: 'key',
      // 会话信息
      conversations: 'key',
      // 消息表
      messages: 'localId,id,[convKey+seqNo+sendTime]',
      // 好友表
      friends: 'id',
      // 群表
      groups: 'id',
      // 最近使用的默认表情
      recentEmojis: 'text,usedAt'
    });
    this.db.version(6).stores({
      config: 'key',
      conversations: 'key',
      messages: 'localId,id,[convKey+seqNo+sendTime]',
      friends: 'id',
      groups: 'id',
      recentEmojis: 'text,usedAt',
      // P2 超大群本地消息分片缓存（每 200 seqNo 一个分片）与冷启动跳过区间元数据
      messageShards: 'shardKey,convKey,[convKey+shardId],lastAccessAt',
      convShardMeta: 'convKey,updatedAt'
    });
  }

  close() {
    this.db?.close();
    this.db = null;
    super.close();
  }

  private table<T>(name: string): Table<T> {
    if (!this.db) {
      throw new Error('DB 未打开');
    }
    return this.db.table(name) as Table<T>;
  }

  private putPlain<T>(name: string, data: T) {
    return this.table<T>(name).put(cloneForIdb(data));
  }

  private bulkPutPlain<T>(name: string, list: T[]) {
    return this.table<T>(name).bulkPut(list.map((item) => cloneForIdb(item)));
  }

  private bulkAddPlain<T>(name: string, list: T[]) {
    return this.table<T>(name).bulkAdd(list.map((item) => cloneForIdb(item)));
  }

  async loadAllConversations() {
    return this.table<Conversation>('conversations').toArray();
  }

  async deleteConversationByKey(convKey: string) {
    return this.db!.transaction(
      'rw',
      [this.table('conversations'), this.table('messages'), this.table('messageShards'), this.table('convShardMeta')],
      async () => {
        await this.table<Conversation>('conversations').delete(convKey);
        await this.table<ChatMessage>('messages').where('convKey').equals(convKey).delete();
        await this.table<MessageShardRecord>('messageShards').where('convKey').equals(convKey).delete();
        await this.table<ConvShardMetaRecord>('convShardMeta').delete(convKey);
      }
    );
  }

  async findConversationByKey(key: string) {
    return this.table<Conversation>('conversations').get(key);
  }

  async saveConversation(conversation: Conversation) {
    return this.putPlain('conversations', conversation);
  }

  async saveConversationAndMessage(conversations: Conversation[], messages: ChatMessage[]) {
    const plainMessages = messages.map((item) => cloneForIdb(item));
    await this.db!.transaction(
      'rw',
      [this.table('conversations'), this.table('messages'), this.table('messageShards')],
      async () => {
        await this.bulkPutPlain('conversations', conversations);
        await this.table<ChatMessage>('messages').bulkPut(plainMessages);
        await this.upsertShardsInTx(plainMessages);
      }
    );
    if (plainMessages.length >= 20) {
      void this.pruneColdShards();
    }
  }

  private async upsertShardsInTx(plainMessages: ChatMessage[]) {
    const groups = groupMessagesByShard(plainMessages);
    if (!groups.size) {
      return;
    }
    const shardTable = this.table<MessageShardRecord>('messageShards');
    const keys = Array.from(groups.keys());
    const existingList = await shardTable.bulkGet(keys);
    const now = Date.now();
    const toPut: MessageShardRecord[] = [];
    for (let i = 0; i < keys.length; i++) {
      const bucket = groups.get(keys[i])!;
      toPut.push(mergeMessagesIntoShard(bucket.convKey, bucket.shardId, existingList[i], bucket.messages, now));
    }
    await shardTable.bulkPut(toPut);
  }

  /**
   * 向上加载某个会话的历史消息（优先命中本地分片缓存，未命中时回退 messages 表）
   */
  async findPageMessage(convKey: string, minSeqNo: number, maxSeqNo: number) {
    const shardIds = computeShardIdsForRange(minSeqNo, maxSeqNo);
    if (shardIds.length > 0 && shardIds.length <= 20) {
      const shardTable = this.table<MessageShardRecord>('messageShards');
      const keys = shardIds.map((id) => buildShardKey(convKey, id));
      const shards = await shardTable.bulkGet(keys);
      const present = shards.filter((s): s is MessageShardRecord => Boolean(s));
      if (present.length > 0) {
        const now = Date.now();
        void shardTable.bulkPut(present.map((s) => ({ ...s, lastAccessAt: now }))).catch(() => {});
        const fromShards = extractRangeFromShards(present, minSeqNo, maxSeqNo);
        if (present.length === shardIds.length && fromShards.length > 0) {
          return fromShards;
        }
      }
    }
    // 兼容未分片的旧版 v5 数据或部分空洞分片
    const lower = [convKey, minSeqNo, 0];
    const upper = [convKey, maxSeqNo, Infinity];
    return this.table<ChatMessage>('messages')
      .where('[convKey+seqNo+sendTime]')
      .between(lower, upper, true, true)
      .toArray();
  }

  async deleteMessageByLocalId(localId: string | number) {
    const existing = await this.table<ChatMessage>('messages').where('localId').equals(localId).first();
    await this.table<ChatMessage>('messages').update(localId, { deleted: true });
    if (existing?.convKey && existing.seqNo && Number(existing.seqNo) > 0) {
      await this.upsertShardsInTx([cloneForIdb({ ...existing, deleted: true })]);
    }
  }

  async deleteMessageByConvKey(convKey: string) {
    await this.db!.transaction(
      'rw',
      [this.table('messages'), this.table('messageShards'), this.table('convShardMeta')],
      async () => {
        await this.table<ChatMessage>('messages').where('convKey').equals(convKey).delete();
        await this.table<MessageShardRecord>('messageShards').where('convKey').equals(convKey).delete();
        await this.table<ConvShardMetaRecord>('convShardMeta').delete(convKey);
      }
    );
  }

  async saveMessage(message: ChatMessage) {
    const plain = cloneForIdb(message);
    return this.db!.transaction('rw', [this.table('messages'), this.table('messageShards')], async () => {
      await this.table<ChatMessage>('messages').put(plain);
      await this.upsertShardsInTx([plain]);
    });
  }

  async findMessageById(messageId: number | string, convKey: string) {
    return this.table<ChatMessage>('messages')
      .where('id')
      .equals(messageId)
      .filter((m) => m.convKey === convKey)
      .first();
  }

  async findMessageByLocalId(localId: string | number) {
    return this.table<ChatMessage>('messages').where('localId').equals(localId).first();
  }

  async findMessageByConvKey(convKey: string) {
    return this.table<ChatMessage>('messages').where('convKey').equals(convKey).toArray();
  }

  /** 按 seqNo 倒序取会话最近 limit 条，优先命中尾部热分片以降低冷启动回源压力 */
  async findRecentMessagesByConvKey(convKey: string, limit: number) {
    const shardTable = this.table<MessageShardRecord>('messageShards');
    const tailShards = await shardTable
      .where('[convKey+shardId]')
      .between([convKey, Dexie.minKey], [convKey, Dexie.maxKey], true, true)
      .reverse()
      .limit(Math.max(2, Math.ceil(limit / 100) + 1))
      .toArray();
    if (tailShards.length > 0) {
      const fromShards = extractRecentFromShards(tailShards, limit);
      if (fromShards.length >= limit || tailShards.length < 2) {
        const now = Date.now();
        void shardTable.bulkPut(tailShards.map((s) => ({ ...s, lastAccessAt: now }))).catch(() => {});
        return fromShards;
      }
    }
    const messages = await this.table<ChatMessage>('messages')
      .where('[convKey+seqNo+sendTime]')
      .between([convKey, Dexie.minKey, 0], [convKey, Dexie.maxKey, Infinity], true, true)
      .reverse()
      .limit(limit)
      .toArray();
    return messages.reverse();
  }

  async loadConvSkipRanges(convKey: string): Promise<SeqRange[]> {
    const meta = await this.table<ConvShardMetaRecord>('convShardMeta').get(convKey);
    return meta?.skipRanges ? meta.skipRanges.map((r) => ({ ...r })) : [];
  }

  async saveConvSkipRanges(convKey: string, skipRanges: SeqRange[]): Promise<void> {
    const existing = await this.table<ConvShardMetaRecord>('convShardMeta').get(convKey);
    const next: ConvShardMetaRecord = {
      convKey,
      skipRanges: cloneForIdb(skipRanges || []),
      minCachedSeqNo: existing?.minCachedSeqNo ?? 0,
      maxCachedSeqNo: existing?.maxCachedSeqNo ?? 0,
      shardCount: existing?.shardCount ?? 0,
      updatedAt: Date.now()
    };
    await this.table<ConvShardMetaRecord>('convShardMeta').put(next);
  }

  async pruneColdShards(opts?: ShardPruneOptions): Promise<number> {
    const shardTable = this.table<MessageShardRecord>('messageShards');
    const allShards = await shardTable.toArray();
    const evictKeys = selectShardsToEvict(allShards, opts);
    if (!evictKeys.length) {
      return 0;
    }
    await shardTable.bulkDelete(evictKeys);
    return evictKeys.length;
  }

  async findAllFriends() {
    return this.table<FriendVO>('friends').toArray();
  }

  async saveFriends(friends: FriendVO[]) {
    await this.bulkPutPlain('friends', friends);
  }

  async saveFriend(friend: FriendVO) {
    return this.putPlain('friends', friend);
  }

  async syncAllFriends(friends: FriendVO[]) {
    return this.db!.transaction('rw', this.table('config'), this.table('friends'), async () => {
      await this.putPlain('config', {
        key: 'lastSyncFriendTime',
        val: new Date().getTime()
      } as DbConfig);
      await this.table<FriendVO>('friends').clear();
      await this.bulkAddPlain('friends', friends);
    });
  }

  async findLastSyncFriendsTime() {
    const config = await this.table<DbConfig>('config').where('key').equals('lastSyncFriendTime').first();
    return config ? Number(config.val) : 0;
  }

  async findAllGroups() {
    return this.table<GroupVO>('groups').toArray();
  }

  async saveGroups(groups: GroupVO[]) {
    await this.bulkPutPlain('groups', groups);
  }

  async saveGroup(group: GroupVO) {
    return this.putPlain('groups', group);
  }

  async syncAllGroups(groups: GroupVO[]) {
    return this.db!.transaction('rw', this.table('config'), this.table('groups'), async () => {
      await this.putPlain('config', {
        key: 'lastSyncGroupTime',
        val: new Date().getTime()
      } as DbConfig);
      await this.table<GroupVO>('groups').clear();
      await this.bulkAddPlain('groups', groups);
    });
  }

  async findLastSyncGroupsTime() {
    const config = await this.table<DbConfig>('config').where('key').equals('lastSyncGroupTime').first();
    return config ? Number(config.val) : 0;
  }

  async findRecentEmojis(limit = RECENT_EMOJI_MAX) {
    const list = await this.table<RecentEmoji>('recentEmojis').orderBy('usedAt').reverse().limit(limit).toArray();
    return list.map((item) => item.text);
  }

  async addRecentEmoji(text: string) {
    await this.putPlain('recentEmojis', { text, usedAt: Date.now() });
    const count = await this.table<RecentEmoji>('recentEmojis').count();
    if (count > RECENT_EMOJI_MAX) {
      const oldItems = await this.table<RecentEmoji>('recentEmojis')
        .orderBy('usedAt')
        .limit(count - RECENT_EMOJI_MAX)
        .toArray();
      await this.table<RecentEmoji>('recentEmojis').bulkDelete(oldItems.map((item) => item.text));
    }
  }
}

export default ImIndexedDB;
