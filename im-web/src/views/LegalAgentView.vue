<template>
  <section class="legal-page">
    <header>
      <h2>租房法律助手</h2>
      <p>结合合同、双方最近的文字聊天和房源信息，梳理风险与法规依据。</p>
    </header>
    <el-alert v-if="!enabled" title="法律助手尚未启用，请联系管理员完成配置。" type="info" :closable="false" />
    <template v-else>
      <el-alert v-if="!aiEnabled" title="当前使用规则审查与法规摘录模式。" type="info" :closable="false" />
      <div class="controls">
        <el-select v-model="selected" placeholder="选择我签署的租赁合同" :disabled="busy" @change="resetContext">
          <el-option v-for="item in contracts" :key="item.id" :label="item.title" :value="item.id" />
        </el-select>
        <el-button :disabled="!selected || busy" @click="review">审查合同</el-button>
        <el-button :disabled="!selected || busy" @click="loadHistory">刷新问答记录</el-button>
        <el-button :disabled="!selected || busy" @click="fileInput?.click()">上传 PDF / DOCX</el-button>
        <input ref="fileInput" hidden type="file" accept=".pdf,.docx" @change="upload" />
      </div>
      <el-empty v-if="!contracts.length" description="暂无作为租客签署的合同" />
      <p class="hint">{{ uploaded ? '正在审查你上传的合同原件。' : '已签署合同读取原件；待签署合同读取当前条款。' }} 报告与追问仅本人可见。</p>
      <el-card v-if="assessment" class="report">
        <template #header>合同风险报告 · {{ statusText(assessment.status) }}</template>
        <p>{{ assessment.summary || assessment.errorMessage || '正在分析合同及关联证据…' }}</p>
        <article v-for="risk in assessment.risks" :key="risk.riskCode" class="risk">
          <h4>{{ risk.level }} · {{ risk.title }}</h4>
          <p>{{ risk.conclusion }}</p>
          <blockquote>{{ risk.evidenceQuote }}</blockquote>
          <p>法规依据：{{ risk.legalBasis }}</p>
          <p>建议：{{ risk.suggestion }}</p>
        </article>
      </el-card>
      <div class="conversation" aria-live="polite">
        <el-card v-for="(turn, index) in turns" :key="index" class="turn">
          <strong>{{ turn.role === 'user' ? '我' : '法律助手' }}</strong>
          <p class="answer">{{ turn.text }}</p>
          <template v-for="citation in turn.citations" :key="citation.index">
            <p>[{{ citation.index }}] {{ citation.title }} {{ citation.articleNumber }}</p>
            <blockquote>{{ citation.quote }}</blockquote>
            <a v-if="safeUrl(citation.sourceUrl)" :href="citation.sourceUrl" target="_blank" rel="noopener noreferrer">查看法规来源</a>
          </template>
        </el-card>
      </div>
      <el-input
        v-model="query"
        type="textarea"
        :rows="3"
        :maxlength="2000"
        placeholder="例如：房东说提前退租就没收押金，合同里有依据吗？"
        :disabled="busy || !selected" />
      <div class="actions">
        <el-button type="primary" :loading="busy" :disabled="!selected || !query.trim() || busy" @click="ask">发送问题</el-button
        ><span>{{ progress }}</span>
      </div>
      <el-collapse v-if="userStore.userInfo.isAdmin">
        <el-collapse-item title="法规库维护" name="knowledge">
          <el-form label-position="top" @submit.prevent="saveSource">
            <el-form-item label="法规名称"><el-input v-model="source.title" maxlength="255" /></el-form-item>
            <el-form-item label="发布机关"><el-input v-model="source.issuer" maxlength="255" /></el-form-item>
            <el-form-item label="适用地区代码（通用法规填 GLOBAL）"><el-input v-model="source.regionCode" maxlength="32" /></el-form-item>
            <el-form-item label="生效日期"><el-input v-model="source.effectiveFrom" placeholder="yyyy-MM-dd" /></el-form-item>
            <el-form-item label="官方来源链接"><el-input v-model="source.sourceUrl" placeholder="https://…" maxlength="1000" /></el-form-item>
            <el-form-item label="法规原文"><el-input v-model="source.fullText" type="textarea" :rows="6" :maxlength="1000000" /></el-form-item>
            <el-button type="primary" :loading="adminBusy" @click="saveSource">保存法规</el-button>
          </el-form>
        </el-collapse-item>
        <el-collapse-item title="法律回答人工复核" name="reviews">
          <el-button :disabled="adminBusy || !!reviewItem" @click="claimReview">领取下一条</el-button>
          <el-card v-if="reviewItem" class="report">
            <p>{{ reviewItem.reason }} · 复核租约到期：{{ reviewItem.leaseUntil }}</p>
            <p class="answer">{{ reviewAnswer }}</p>
            <el-input v-model="reviewComment" type="textarea" :maxlength="2000" placeholder="复核说明" />
            <div class="actions">
              <el-button type="primary" :disabled="adminBusy" @click="resolveReview(true)">通过</el-button>
              <el-button type="danger" :disabled="adminBusy" @click="resolveReview(false)">驳回</el-button>
            </div>
          </el-card>
        </el-collapse-item>
      </el-collapse>
    </template>
    <footer>结果仅供法律信息参考，可能遗漏风险，不构成律师意见；重要决定请咨询专业律师。</footer>
  </section>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue';
import { ElMessage } from 'element-plus';
import {
  legalStatus,
  legalContracts,
  prepareLegal,
  bindLegal,
  uploadLegal,
  askLegal,
  getLegalTask,
  getLegalHistory,
  startLegalAssessment,
  getLegalAssessment,
  latestLegalAssessment,
  claimLegalReview,
  resolveLegalReview,
  ingestLegalSource
} from '@/api/legal';
import type { LegalContract, LegalBinding, LegalAssessment, LegalCitation, LegalReview } from '@/api/legal';
import { useUserStore } from '@/stores/user';

const enabled = ref(false),
  aiEnabled = ref(false),
  busy = ref(false),
  uploaded = ref(false);
const contracts = ref<LegalContract[]>([]),
  selected = ref(''),
  query = ref(''),
  progress = ref('');
const binding = ref<LegalBinding>(),
  assessment = ref<LegalAssessment>(),
  fileInput = ref<HTMLInputElement>();
const turns = ref<{ role: string; text: string; citations?: LegalCitation[] }[]>([]);
const userStore = useUserStore(),
  adminBusy = ref(false),
  reviewItem = ref<LegalReview | null>(null),
  reviewComment = ref('');
const source = ref({ title: '', issuer: '', regionCode: 'GLOBAL', effectiveFrom: '', sourceUrl: '', fullText: '' });
const reviewAnswer = computed(() => {
  try {
    return JSON.parse(reviewItem.value?.answerJson || '{}').answerText || '';
  } catch {
    return '回答内容解析失败，请驳回并记录原因。';
  }
});
const saveSource = async () => {
  if (
    Object.values(source.value).some((value) => !value.trim()) ||
    !safeUrl(source.value.sourceUrl) ||
    !/^\d{4}-\d{2}-\d{2}$/.test(source.value.effectiveFrom)
  ) {
    ElMessage.warning('请填写完整法规信息、HTTPS 来源和生效日期');
    return;
  }
  adminBusy.value = true;
  try {
    await ingestLegalSource(source.value);
    ElMessage.success('法规已保存');
  } finally {
    adminBusy.value = false;
  }
};
const claimReview = async () => {
  adminBusy.value = true;
  try {
    reviewItem.value = await claimLegalReview();
    if (!reviewItem.value) ElMessage.info('暂无待复核回答');
  } finally {
    adminBusy.value = false;
  }
};
const resolveReview = async (approve: boolean) => {
  if (!reviewItem.value) return;
  adminBusy.value = true;
  try {
    await resolveLegalReview(reviewItem.value.taskId, approve, reviewComment.value);
    reviewItem.value = null;
    reviewComment.value = '';
    ElMessage.success('复核已提交');
  } finally {
    adminBusy.value = false;
  }
};
let active = true;
const requestId = () => globalThis.crypto?.randomUUID?.() || `legal-${Date.now()}-${Math.random().toString(36).slice(2)}`;
const safeUrl = (url: string) => /^https:\/\//i.test(url);
const statusText = (status: string) =>
  ({ COMPLETED: '已完成', FAILED: '失败', PENDING: '等待处理', RUNNING: '分析中', WAITING_REVIEW: '等待人工复核' })[status] || status;
const loadHistory = async () => {
  const id = selected.value;
  const [history, report] = await Promise.all([getLegalHistory(id), latestLegalAssessment(id)]);
  if (id !== selected.value) return;
  assessment.value = report || undefined;
  turns.value = history.reverse().flatMap((task) => [
    { role: 'user', text: task.queryText || '' },
    {
      role: 'assistant',
      text: task.status === 'COMPLETED' ? task.answerText || '' : task.errorMessage || statusText(task.status),
      citations: task.status === 'COMPLETED' ? task.citations : []
    }
  ]);
};
const resetContext = async () => {
  binding.value = undefined;
  assessment.value = undefined;
  turns.value = [];
  uploaded.value = false;
  progress.value = '';
  await loadHistory();
};
const context = async () => {
  if (!uploaded.value) binding.value = await prepareLegal(selected.value);
  if (!binding.value) throw new Error('请先选择合同');
  return binding.value;
};
const pause = () => new Promise((resolve) => setTimeout(resolve, 1500));
const poll = async <T extends { status: string }>(load: () => Promise<T>): Promise<T | undefined> => {
  // Long tasks remain durable on the server; polling stops when this view closes.
  for (let i = 0; i < 120 && active; i++) {
    const result = await load();
    progress.value = statusText(result.status);
    if (['COMPLETED', 'FAILED', 'WAITING_REVIEW'].includes(result.status)) return result;
    await pause();
  }
  if (active) ElMessage.info('任务仍在处理中，请稍后回来查看。');
};
const review = async () => {
  busy.value = true;
  try {
    const ctx = await context();
    assessment.value = await startLegalAssessment(ctx.contractId, requestId());
    assessment.value = (await poll(() => getLegalAssessment(assessment.value!.jobId))) || assessment.value;
  } finally {
    busy.value = false;
  }
};
const ask = async () => {
  const question = query.value.trim();
  if (!question || busy.value) return;
  busy.value = true;
  try {
    const ctx = await context();
    const task = await askLegal(ctx.chatConversationId, question, requestId());
    turns.value.push({ role: 'user', text: question });
    query.value = '';
    const result = await poll(() => getLegalTask(task.taskId));
    if (result)
      turns.value.push({
        role: 'assistant',
        text:
          result.status === 'COMPLETED'
            ? `${result.contextConflict ? '证据已变化，请重新提问。\n' : ''}${result.answerText || ''}${result.degraded ? '\n（当前为降级回答）' : ''}`
            : result.status === 'WAITING_REVIEW'
              ? '回答正在等待人工复核，请稍后刷新问答记录。'
              : result.errorMessage || '任务处理失败，请重试。',
        citations: result.status === 'COMPLETED' ? result.citations : []
      });
  } finally {
    busy.value = false;
  }
};
const upload = async (event: Event) => {
  const input = event.target as HTMLInputElement,
    file = input.files?.[0];
  if (!file) return;
  if (file.size > 25 * 1024 * 1024) {
    ElMessage.warning('文件不能超过 25MB');
    input.value = '';
    return;
  }
  busy.value = true;
  try {
    const result = await uploadLegal(selected.value, file);
    binding.value = await bindLegal(result.contractId);
    uploaded.value = true;
    assessment.value = undefined;
    turns.value = [];
    ElMessage.success('合同已上传，可以开始审查或提问');
  } finally {
    input.value = '';
    busy.value = false;
  }
};
onMounted(async () => {
  const status = await legalStatus();
  enabled.value = status.enabled;
  aiEnabled.value = status.aiEnabled;
  if (enabled.value) contracts.value = await legalContracts();
});
onUnmounted(() => {
  active = false;
});
</script>

<style scoped>
.legal-page {
  height: 100%;
  overflow-y: auto;
  padding: 28px;
  box-sizing: border-box;
  background: #f5f7fa;
}
header p,
.hint,
footer {
  color: #667085;
  line-height: 1.7;
}
.controls,
.actions {
  display: flex;
  gap: 12px;
  align-items: center;
  margin: 18px 0;
  flex-wrap: wrap;
}
.controls .el-select {
  width: min(480px, 100%);
}
.report,
.turn {
  margin-bottom: 16px;
}
.answer,
blockquote,
.risk p {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  line-height: 1.7;
}
.risk {
  border-top: 1px solid #e4e7ed;
  padding-top: 8px;
}
blockquote {
  margin: 10px 0;
  padding: 12px;
  background: #f2f4f7;
  color: #475467;
}
footer {
  font-size: 12px;
  margin-top: 20px;
}
</style>
