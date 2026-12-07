<template>
  <div class="legal-side">
    <div class="legal-head">
      <span class="legal-title">法律助手</span>
      <el-icon class="legal-close" title="关闭" @click="emit('close')"><Close /></el-icon>
    </div>
    <div class="legal-body">
      <el-alert v-if="enabled === false" title="法律助手尚未启用，请联系管理员完成配置。" type="info" :closable="false" />
      <template v-else-if="state">
        <p class="hint">分析你和{{ peerName }}的文字聊天、聊天中的合同文件和房源信息。结果仅你本人可见，对方看不到。</p>
        <div class="field-label">分析对象</div>
        <el-select v-model="selected" :disabled="busy" class="source-select">
          <el-option label="仅聊天记录（没有书面合同）" value="CHAT_ONLY" />
          <el-option-group v-if="state.files.length" label="聊天中的合同文件">
            <el-option
              v-for="file in state.files"
              :key="file.messageId"
              :label="`${file.name}（${file.fromSelf ? '我' : '对方'}发送 · ${formatTime(file.sendTime)}）`"
              :value="`CHAT_FILE:${file.messageId}`" />
          </el-option-group>
          <el-option-group v-if="state.rentContracts.length" label="平台签约合同">
            <el-option v-for="item in state.rentContracts" :key="item.id" :label="item.title" :value="`RENT_CONTRACT:${item.id}`" />
          </el-option-group>
        </el-select>
        <p v-if="state.current" class="hint small">当前报告对象：{{ currentLabel }}</p>
        <el-button type="primary" class="analyze-btn" :loading="analyzing" :disabled="busy" @click="analyze">
          {{ assessment ? '重新分析' : '开始分析' }}
        </el-button>
        <el-alert v-if="newCount > 0 && assessment" type="warning" :closable="false" class="stale">
          报告生成后聊天新增 {{ newCount }} 条消息，下面的结论可能已过时，建议重新分析。追问会自动读取最新聊天。
        </el-alert>
        <el-card v-if="assessment" class="report" shadow="never">
          <template #header>
            风险报告 · {{ statusText(assessment.status) }}<span v-if="state.analyzedAt" class="small"> · {{ formatTime(state.analyzedAt) }}</span>
          </template>
          <p>{{ assessment.summary || assessment.errorMessage || '正在分析聊天及合同证据…' }}</p>
          <article v-for="risk in assessment.risks" :key="risk.riskCode" class="risk">
            <h4>{{ levelText(risk.level) }} · {{ risk.title }}</h4>
            <p>{{ risk.conclusion }}</p>
            <blockquote v-if="risk.evidenceQuote">{{ risk.evidenceQuote }}</blockquote>
            <p v-if="risk.legalBasis">法规依据：{{ risk.legalBasis }}</p>
            <p v-if="risk.suggestion">建议：{{ risk.suggestion }}</p>
          </article>
        </el-card>
        <div class="turns" aria-live="polite">
          <div v-for="(turn, index) in turns" :key="index" class="turn" :class="turn.role">
            <strong>{{ turn.role === 'user' ? '我' : '法律助手' }}</strong>
            <p class="answer">{{ turn.text }}</p>
            <template v-for="citation in turn.citations" :key="citation.index">
              <p class="small">[{{ citation.index }}] {{ citation.title }} {{ citation.articleNumber }}</p>
              <blockquote>{{ citation.quote }}</blockquote>
            </template>
          </div>
        </div>
      </template>
      <div v-else class="hint">正在加载…</div>
    </div>
    <div v-if="enabled !== false && state" class="legal-foot">
      <el-input
        v-model="query"
        type="textarea"
        :rows="3"
        :maxlength="2000"
        resize="none"
        placeholder="例如：房东说提前退租不退押金，合理吗？"
        :disabled="busy"
        @keydown.enter.exact.prevent="ask" />
      <div class="foot-row">
        <span class="small">{{ progress || '仅供法律信息参考，不构成律师意见' }}</span>
        <el-button type="primary" size="small" :loading="asking" :disabled="busy || !query.trim()" @click="ask">提问</el-button>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue';
import { ElMessage } from 'element-plus';
import { Close } from '@element-plus/icons-vue';
import {
  legalStatus,
  legalChatState,
  prepareLegalChat,
  analyzeLegalChat,
  askLegal,
  getLegalTask,
  getLegalHistory,
  getLegalAssessment
} from '@/api/legal';
import type { LegalAssessment, LegalBinding, LegalChatSelection, LegalChatState, LegalCitation } from '@/api/legal';
import type { ChatMessage } from '@/types/chat';
import { MESSAGE_TYPE } from '@/utils/enums';
import eventBus from '@/utils/eventBus';

const props = defineProps<{ peerId: number; peerName: string; convKey: string }>();
const emit = defineEmits<{ close: [] }>();

const enabled = ref<boolean>();
const state = ref<LegalChatState>();
const assessment = ref<LegalAssessment>();
const selected = ref('CHAT_ONLY');
const binding = ref<LegalBinding & { key: string }>();
const turns = ref<{ role: string; text: string; citations?: LegalCitation[] }[]>([]);
const query = ref('');
const progress = ref('');
const analyzing = ref(false);
const asking = ref(false);
const liveNew = ref(0);
let active = true;

const busy = computed(() => analyzing.value || asking.value);
const newCount = computed(() => (state.value?.newMessageCount || 0) + liveNew.value);
const currentLabel = computed(() => (state.value?.current?.documentType === 'CHAT_ONLY' ? '仅聊天记录' : state.value?.current?.filename || ''));

const requestId = () => globalThis.crypto?.randomUUID?.() || `legal-${Date.now()}-${Math.random().toString(36).slice(2)}`;
const statusText = (status: string) =>
  ({ COMPLETED: '已完成', FAILED: '失败', PENDING: '等待处理', RUNNING: '分析中', WAITING_REVIEW: '等待人工复核' })[status] || status;
const levelText = (level: string) => ({ HIGH: '高风险', MEDIUM: '中风险', LOW: '低风险' })[level] || level;
const formatTime = (time?: number) => {
  if (!time) return '';
  const d = new Date(time);
  return `${d.getMonth() + 1}-${d.getDate()} ${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`;
};
const selection = (): LegalChatSelection => {
  const [source, id] = selected.value.split(':');
  if (source === 'CHAT_FILE') return { source, messageId: id };
  if (source === 'RENT_CONTRACT') return { source, rentContractId: id };
  return { source: 'CHAT_ONLY' };
};
const pause = () => new Promise((resolve) => setTimeout(resolve, 1500));
const poll = async <T extends { status: string }>(load: () => Promise<T>): Promise<T | undefined> => {
  // Long tasks stay durable on the server; polling only stops when the panel closes.
  for (let i = 0; i < 120 && active; i++) {
    const result = await load();
    progress.value = statusText(result.status);
    if (['COMPLETED', 'FAILED', 'WAITING_REVIEW'].includes(result.status)) return result;
    await pause();
  }
  if (active) ElMessage.info('任务仍在处理中，请稍后再打开法律助手查看。');
};

const loadState = async () => {
  const value = await legalChatState(props.peerId);
  if (!active) return;
  state.value = value;
  liveNew.value = 0;
  assessment.value = value.assessment || undefined;
  const options = [
    'CHAT_ONLY',
    ...value.files.map((file) => `CHAT_FILE:${file.messageId}`),
    ...value.rentContracts.map((item) => `RENT_CONTRACT:${item.id}`)
  ];
  const sourceKey = value.current?.sourceKey;
  if (value.current && sourceKey && options.includes(sourceKey)) {
    binding.value = { ...value.current, key: sourceKey };
    if (!busy.value) selected.value = sourceKey;
  } else if (!binding.value) {
    // Default to the newest contract the two parties exchanged, the most likely thing to review.
    selected.value = options.length > 1 ? options[1] : 'CHAT_ONLY';
  }
  const history = await getLegalHistory(value.sessionId);
  if (!active) return;
  turns.value = history.reverse().flatMap((task) => [
    { role: 'user', text: task.queryText || '' },
    {
      role: 'assistant',
      text: task.status === 'COMPLETED' ? task.answerText || '' : task.errorMessage || statusText(task.status),
      citations: task.status === 'COMPLETED' ? task.citations : []
    }
  ]);
};

const analyze = async () => {
  analyzing.value = true;
  try {
    const result = await analyzeLegalChat(props.peerId, { ...selection(), requestId: requestId() });
    binding.value = { ...result, key: selected.value };
    assessment.value = result.assessment;
    const done = await poll(() => getLegalAssessment(result.assessment.jobId));
    if (done) assessment.value = done;
    if (active) await loadState();
  } finally {
    analyzing.value = false;
    progress.value = '';
  }
};

const ask = async () => {
  const question = query.value.trim();
  if (!question || busy.value) return;
  asking.value = true;
  try {
    // Asking about a different file than the report switches the assistant to that file first.
    if (!binding.value || binding.value.key !== selected.value) {
      binding.value = { ...(await prepareLegalChat(props.peerId, selection())), key: selected.value };
    }
    const task = await askLegal(binding.value.chatConversationId, question, requestId());
    turns.value.push({ role: 'user', text: question });
    query.value = '';
    const result = await poll(() => getLegalTask(task.taskId));
    if (result)
      turns.value.push({
        role: 'assistant',
        text:
          result.status === 'COMPLETED'
            ? `${result.contextConflict ? '聊天或合同在回答期间发生变化，请重新提问。\n' : ''}${result.answerText || ''}${result.degraded ? '\n（当前为降级回答）' : ''}`
            : result.status === 'WAITING_REVIEW'
              ? '回答正在等待人工复核，请稍后再打开法律助手查看。'
              : result.errorMessage || '任务处理失败，请重试。',
        citations: result.status === 'COMPLETED' ? result.citations : []
      });
  } finally {
    asking.value = false;
    progress.value = '';
  }
};

const onNewMessage = (message: ChatMessage) => {
  if (message.convKey && message.convKey !== props.convKey) return;
  if (!message.convKey && message.sendId !== props.peerId && message.recvId !== props.peerId) return;
  if (message.type === MESSAGE_TYPE.TEXT) liveNew.value++;
  // A newly sent contract file should become selectable without reopening the panel.
  if (message.type === MESSAGE_TYPE.FILE && !busy.value) void loadState();
};

onMounted(async () => {
  eventBus.on('newMessage', onNewMessage);
  try {
    const status = await legalStatus();
    enabled.value = status.enabled;
  } catch {
    enabled.value = false;
    return;
  }
  if (enabled.value) await loadState();
});

onUnmounted(() => {
  active = false;
  eventBus.off('newMessage', onNewMessage);
});
</script>

<style scoped lang="scss">
.legal-side {
  display: flex;
  flex-direction: column;
  height: 100%;
  background: #f6f7f8;

  .legal-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    padding: 12px 14px;
    border-bottom: var(--im-border);

    .legal-title {
      font-weight: 600;
    }

    .legal-close {
      cursor: pointer;
      color: var(--im-text-color-light);
    }
  }

  .legal-body {
    flex: 1;
    overflow-y: auto;
    padding: 12px 14px;
  }

  .hint,
  .small {
    color: #667085;
    line-height: 1.6;
    font-size: 12px;
  }

  .field-label {
    margin: 8px 0 4px;
    font-size: 13px;
  }

  .source-select,
  .analyze-btn {
    width: 100%;
  }

  .analyze-btn {
    margin: 10px 0;
  }

  .stale,
  .report {
    margin-bottom: 10px;
  }

  .risk {
    border-top: 1px solid #e4e7ed;
    padding-top: 6px;

    h4 {
      margin: 4px 0;
    }
  }

  .answer,
  blockquote,
  .risk p {
    white-space: pre-wrap;
    overflow-wrap: anywhere;
    line-height: 1.6;
    font-size: 13px;
  }

  blockquote {
    margin: 6px 0;
    padding: 8px;
    background: #f2f4f7;
    color: #475467;
  }

  .turn {
    margin-bottom: 10px;
    padding: 8px 10px;
    border-radius: 6px;
    background: #fff;

    &.user {
      background: #e8f3ff;
    }
  }

  .legal-foot {
    padding: 10px 14px;
    border-top: var(--im-border);

    .foot-row {
      display: flex;
      align-items: center;
      justify-content: space-between;
      margin-top: 6px;
    }
  }
}
</style>
