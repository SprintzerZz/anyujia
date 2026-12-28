import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(__dirname, '../..');

test('P4-05 Web ChatBox onResendMessage preserves original localId for idempotent retry', () => {
  const webChatBox = fs.readFileSync(
    path.join(repoRoot, 'im-web/src/components/chat/ChatBox.vue'),
    'utf8'
  );
  const resendBlock = webChatBox.slice(
    webChatBox.indexOf('const onResendMessage'),
    webChatBox.indexOf('const onCopyMessage')
  );
  assert.match(resendBlock, /sendMessage\.localId\s*=\s*message\.localId\s*\|\|\s*nextSnowflakeId\(\)/);
  assert.doesNotMatch(resendBlock, /sendMessage\.localId\s*=\s*nextSnowflakeId\(\)/);
});

test('P4-05 UniApp chat-box onResendMessage preserves original localId for idempotent retry', () => {
  const uniChatBox = fs.readFileSync(
    path.join(repoRoot, 'im-uniapp/pages/chat/chat-box.vue'),
    'utf8'
  );
  const start = uniChatBox.indexOf('async onResendMessage');
  const resendBlock = uniChatBox.slice(
    start,
    uniChatBox.indexOf('onShowMessageMenu(', start)
  );
  assert.match(resendBlock, /sendMessage\.localId\s*=\s*message\.localId\s*\|\|\s*this\.\$nextSnowflakeId\(\)/);
  assert.doesNotMatch(resendBlock, /sendMessage\.localId\s*=\s*this\.\$nextSnowflakeId\(\)/);
});

test('P4-11 & P2-04 Web HomeView cmd=8 opens unknown conversations and handles privateTails alongside groupTails', () => {
  const homeView = fs.readFileSync(
    path.join(repoRoot, 'im-web/src/views/HomeView.vue'),
    'utf8'
  );
  const start = homeView.indexOf('} else if (cmd === 8)');
  const block = homeView.slice(start, start + 2600);
  assert.match(block, /privateTails/);
  assert.match(block, /CONVERSATION_TYPE\.PRIVATE/);
  assert.match(block, /openChat/);
  assert.match(block, /loadFriendInfo/);
  assert.match(block, /verifyConversationsTail/);
});

test('P4-11 & P2-04 UniApp App.vue cmd=8 opens unknown conversations and handles privateTails alongside groupTails', () => {
  const appVue = fs.readFileSync(
    path.join(repoRoot, 'im-uniapp/App.vue'),
    'utf8'
  );
  const start = appVue.indexOf('} else if (cmd == 8)');
  const block = appVue.slice(start, start + 2600);
  assert.match(block, /privateTails/);
  assert.match(block, /CONVERSATION_TYPE\.PRIVATE/);
  assert.match(block, /openChat/);
  assert.match(block, /loadFriendInfo/);
  assert.match(block, /verifyConversationsTail/);
});

test('P2-04 UniApp MessageReorderCoordinator batches 128 private conversations across 2 fetchTails requests without dropping 101..128', async () => {
  const { MessageReorderCoordinator } = await import('../../im-uniapp/common/messageReorder.js');
  const convMap = new Map();
  const convKeys = [];
  for (let i = 1; i <= 128; i++) {
    const key = `PRIVATE_${i}`;
    convKeys.push(key);
    convMap.set(key, {
      key,
      type: 1,
      targetId: i,
      continuousSeqNo: 0,
      maxSeqNo: 0,
      maxMessageId: 0
    });
  }
  const fetchBatches = [];
  const pulledConvs = new Set();
  const coordinator = new MessageReorderCoordinator({
    getConversation: (k) => convMap.get(k),
    isPrivateConv: (c) => c.type === 1,
    isGroupConv: (c) => c.type === 2,
    onSaveConversation: async () => {},
    onCommitBatch: async () => {},
    pullRange: async (conv) => {
      pulledConvs.add(conv.targetId);
      return {
        messages: [],
        skipRanges: [{ start: 1, end: 5 }],
        syncStartSeqNo: 1,
        serverMaxSeqNo: 5,
        hasMore: false,
        nextSeqNo: 5,
        confirmed: true
      };
    },
    fetchTails: async (friendIds, groupIds) => {
      fetchBatches.push({ friendCount: friendIds.length, groupCount: groupIds.length, ids: [...friendIds] });
      const privateMaxSeqNos = {};
      for (const fid of friendIds) {
        privateMaxSeqNos[String(fid)] = 5;
      }
      return { privateMaxSeqNos, groupMaxSeqNos: {} };
    }
  }, {
    gapPullDebounceMs: 1,
    gapPullJitterMaxMs: 0
  });

  await coordinator.verifyTails(convKeys, { force: true });

  assert.equal(fetchBatches.length, 2, '128 private hints must be chunked into 100 + 28');
  assert.equal(fetchBatches[0].friendCount, 100);
  assert.equal(fetchBatches[1].friendCount, 28);
  assert.equal(convMap.get('PRIVATE_128').maxSeqNo, 5, '128th conversation must not be truncated');
  coordinator.clearAll();
});

test('P1-R08 Web and UniApp recalledMessageTips isolate by account + convKey + messageId and clear on account switch', async () => {
  const ts = await import('../node_modules/typescript/lib/typescript.js');
  const transpile = (code) => ts.default.transpileModule(code, {
    compilerOptions: { target: ts.default.ScriptTarget.ES2020 }
  }).outputText;

  for (const isWeb of [true, false]) {
    const filePath = path.join(repoRoot, isWeb ? 'im-web/src/stores/chat.ts' : 'im-uniapp/store/chatStore.js');
    const src = fs.readFileSync(filePath, 'utf8');
    const startMarker = 'const recalledMessageTips = new Map';
    const endMarker = isWeb ? 'const findIdx =' : 'let onCommittedAudioHook =';
    const helperCode = src.slice(src.indexOf(startMarker), src.indexOf(endMarker));
    const harness = new Function(
      'MESSAGE_TYPE',
      'MESSAGE_STATUS',
      'useUserStore',
      `${transpile(helperCode)}
       return {
         recalledMessageTips,
         recordRecalledTip,
         applyRecalledTipIfPresent,
         clear: () => recalledMessageTips.clear()
       };`
    );
    let currentAccount = 1001;
    const ctx = harness({ TIP_TEXT: 80 }, { RECALL: 9 }, () => ({ userInfo: { id: currentAccount } }));

    // 1. Private recall msg #7 MUST NOT corrupt Group msg #7
    ctx.recordRecalledTip('PRIVATE_50', 7, 'Alice 撤回了一条消息', currentAccount);
    const groupMsg7 = { id: 7, convKey: 'GROUP_32', content: 'group body', type: 0, status: 1 };
    assert.equal(ctx.applyRecalledTipIfPresent(groupMsg7, 'GROUP_32', currentAccount), false);
    assert.equal(groupMsg7.content, 'group body');
    assert.equal(groupMsg7.type, 0);

    // 2. Same conversation late in-flight msg #7 IS replaced by recall tip
    const latePrivateMsg7 = { id: 7, convKey: 'PRIVATE_50', content: 'secret body', type: 0, status: 1 };
    assert.equal(ctx.applyRecalledTipIfPresent(latePrivateMsg7, 'PRIVATE_50', currentAccount), true);
    assert.equal(latePrivateMsg7.content, 'Alice 撤回了一条消息');
    assert.equal(latePrivateMsg7.type, 80);
    assert.equal(latePrivateMsg7.status, 9);

    // 3. Reverse: Group recall msg #9 MUST NOT corrupt Private msg #9
    ctx.recordRecalledTip('GROUP_32', 9, 'Bob 撤回了一条消息', currentAccount);
    const privateMsg9 = { id: 9, convKey: 'PRIVATE_50', content: 'private body', type: 0, status: 1 };
    assert.equal(ctx.applyRecalledTipIfPresent(privateMsg9, 'PRIVATE_50', currentAccount), false);
    assert.equal(privateMsg9.content, 'private body');

    // 4. Different account (2002) MUST NOT hit account 1001 tombstone, and clear() empties cache
    const acctBMsg7 = { id: 7, convKey: 'PRIVATE_50', content: 'acct B body', type: 0, status: 1 };
    assert.equal(ctx.applyRecalledTipIfPresent(acctBMsg7, 'PRIVATE_50', 2002), false);
    assert.equal(acctBMsg7.content, 'acct B body');
    ctx.clear();
    assert.equal(ctx.recalledMessageTips.size, 0);
    assert.match(src, /recalledMessageTips\.clear\(\)/);
  }
});

test('P2-R01 Web and UniApp friend stores persist delete tombstone on empty list, reject stale v21 add/pull, and allow v23 restore', async () => {
  const ts = await import('../node_modules/typescript/lib/typescript.js');
  const transpile = (code) => ts.default.transpileModule(code, {
    compilerOptions: { target: ts.default.ScriptTarget.ES2020 }
  }).outputText;

  for (const isWeb of [true, false]) {
    const filePath = path.join(repoRoot, isWeb ? 'im-web/src/stores/friend.ts' : 'im-uniapp/store/friendStore.js');
    const src = fs.readFileSync(filePath, 'utf8');
    const savedSingle = [];
    const savedBulk = [];
    const db = {
      saveFriend: async (f) => savedSingle.push({ ...f }),
      saveFriends: async (list) => savedBulk.push(list.map((x) => ({ ...x })))
    };

    let store;
    if (isWeb) {
      const bodyStart = src.indexOf('const friends = ref');
      const bodyEnd = src.indexOf('const updateOnlineStatus =');
      const snippet = src.slice(bodyStart, bodyEnd);
      const factory = new Function(
        'ref',
        'getDB',
        `${transpile(snippet)}
         return { friends, friendMap, findFriend, isFriend, append, updateFriend, removeFriend, addFriend };`
      );
      store = factory((v) => ({ value: v }), () => db);
    } else {
      const helperEnd = src.indexOf('export default defineStore');
      const helperSnippet = src.slice(src.indexOf('function shouldAcceptFriendUpdate'), helperEnd);
      const actionsStart = src.indexOf('append(friends)');
      const actionsEnd = src.indexOf('updateOnlineStatus(onlineData)');
      const actionsSnippet = src.slice(actionsStart, actionsEnd);
      const factory = new Function(
        'getDB',
        'toRaw',
        `${helperSnippet}
         return {
           friends: [],
           friendMap: new Map(),
           findFriend(id) { return this.friendMap.get(id); },
           isFriend(id) { const f = this.findFriend(id); return !!(f && !f.deleted); },
           ${actionsSnippet}
         };`
      );
      store = factory(() => db, (x) => x);
    }

    // 1. Empty store receives delete v22 FIRST -> creates & persists tombstone
    await store.removeFriend(38, 22);
    assert.equal(store.findFriend(38).deleted, true);
    assert.equal(store.findFriend(38).version, 22);
    assert.equal(savedSingle.length, 1);

    // 2. Stale add v21 arrives -> MUST be rejected (no resurrection, no DB overwrite!)
    await store.addFriend({ id: 38, version: 21, deleted: false, nickName: 'stale' });
    assert.equal(store.findFriend(38).deleted, true);
    assert.equal(store.findFriend(38).version, 22);
    assert.equal(savedSingle.length, 1);

    // 3. Same-version redelivery v22 with deleted=false -> MUST NOT resurrect
    await store.addFriend({ id: 38, version: 22, deleted: false });
    assert.equal(store.findFriend(38).deleted, true);

    // 4. Incremental append with stale v21 -> returns empty accepted list (won't overwrite local DB!)
    const acceptedStale = store.append([{ id: 38, version: 21, deleted: false }]);
    assert.equal(acceptedStale.length, 0);
    assert.equal(store.findFriend(38).deleted, true);

    // 5. Newer add v23 arrives -> MUST restore friend cleanly!
    await store.addFriend({ id: 38, version: 23, deleted: false, nickName: 'restored' });
    assert.equal(store.findFriend(38).deleted, false);
    assert.equal(store.findFriend(38).version, 23);
    assert.equal(savedSingle.length, 2);
  }
});

test('P1-R01 UniApp MessageReorderCoordinator holds continuousSeqNo before unconfirmed DLQ gap 101 and recovers 101 & 102 once each after replay', async () => {
  const { MessageReorderCoordinator } = await import('../../im-uniapp/common/messageReorder.js');
  const conv = {
    key: 'PRIVATE_202',
    type: 1,
    targetId: 202,
    continuousSeqNo: 100,
    maxSeqNo: 102,
    maxMessageId: 1000
  };
  const committed = [];
  let replayed = false;
  let nowMs = 1000;
  const coordinator = new MessageReorderCoordinator({
    getConversation: () => conv,
    isPrivateConv: () => true,
    isGroupConv: () => false,
    onSaveConversation: async () => {},
    onCommitBatch: async (_convKey, entries) => {
      for (const e of entries) {
        committed.push(e.message.seqNo);
      }
    },
    onDuplicateMessage: async () => {},
    fetchSync: async () => {
      if (!replayed) {
        return {
          messages: [{ id: 1002, seqNo: 102, content: 'msg-102' }],
          skipRanges: [],
          syncStartSeqNo: 101,
          serverMaxSeqNo: 102,
          hasMore: false,
          nextSeqNo: 102,
          confirmed: false
        };
      }
      return {
        messages: [
          { id: 1001, seqNo: 101, content: 'msg-101-replayed' },
          { id: 1002, seqNo: 102, content: 'msg-102' }
        ],
        skipRanges: [],
        syncStartSeqNo: 101,
        serverMaxSeqNo: 102,
        hasMore: false,
        nextSeqNo: 102,
        confirmed: true
      };
    },
    fetchTails: async () => ({ privateMaxSeqNos: {}, groupMaxSeqNos: {} })
  }, {
    gapPullDebounceMs: 1,
    gapPullJitterMaxMs: 0,
    now: () => nowMs
  });

  // First sync: 101 is in DLQ (confirmed=false), 102 returned -> continuousSeqNo MUST stay at 100!
  await coordinator.syncConversationGap('PRIVATE_202', { targetSeqNo: 102, includeBaseline: true, expedite: true });
  assert.equal(conv.continuousSeqNo, 100, 'Must NOT advance continuousSeqNo across unconfirmed DLQ gap 101');
  assert.deepEqual(committed, []);

  // After DLQ replay & backoff window: second sync returns 101 & 102 with confirmed=true -> both appear ONCE in order!
  replayed = true;
  nowMs += 30_000;
  await coordinator.syncConversationGap('PRIVATE_202', { targetSeqNo: 102, includeBaseline: false, expedite: true });
  assert.equal(conv.continuousSeqNo, 102);
  assert.deepEqual(committed, [101, 102]);
  coordinator.clearAll();
});
