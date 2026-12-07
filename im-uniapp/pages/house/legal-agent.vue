<template>
  <view class="page legal-page">
    <nav-bar back>{{ chatMode ? '法律助手 · ' + peerName : '租房法律助手' }}</nav-bar>
    <scroll-view class="content" scroll-y>
      <view v-if="!enabled" class="card">法律助手尚未启用，请联系管理员完成配置。</view>
      <template v-else>
        <view v-if="chatMode" class="card">
          <view class="title">分析对象</view>
          <picker :range="sources" range-key="label" :value="sourceIndex" :disabled="busy" @change="selectSource">
            <view class="picker">{{ source ? source.label : '加载中…' }}</view>
          </picker>
          <view v-if="chat && chat.current" class="hint">当前报告对象：{{ currentLabel }}</view>
          <button :disabled="!chat || busy" :loading="busy" @click="review">{{ assessment ? '重新分析' : '开始分析' }}</button>
          <view class="hint">分析你和{{ peerName }}的文字聊天、聊天中的合同文件和房源信息。结果仅你本人可见，对方看不到。</view>
        </view>
        <view v-else class="card">
          <view class="title">我的租赁合同</view>
          <picker :range="contracts" range-key="title" :value="selectedIndex" :disabled="busy" @change="selectContract">
            <view class="picker">{{ selected ? selected.title : '请选择作为租客签署的合同' }}</view>
          </picker>
          <view v-if="!contracts.length" class="hint">暂无租赁合同</view>
          <button :disabled="!selected || busy" :loading="busy" @click="review">审查合同</button>
          <button :disabled="!selected || busy" @click="loadHistory">刷新问答记录</button>
          <view class="hint">{{ aiEnabled ? '结合合同、聊天和房源证据分析' : '当前使用规则审查与法规摘录模式' }}。报告仅本人可见。</view>
        </view>
        <view v-if="chatMode && assessment && newCount > 0" class="card stale">
          报告生成后聊天新增 {{ newCount }} 条消息，结论可能已过时，建议重新分析。追问会自动读取最新聊天。
        </view>
        <view v-if="assessment" class="card">
          <view class="title">风险报告 · {{ statusText(assessment.status) }}</view>
          <text class="text">{{ assessment.summary || assessment.errorMessage || '正在分析…' }}</text>
          <view v-for="risk in assessment.risks" :key="risk.riskCode" class="risk">
            <view class="title">{{ risk.level }} · {{ risk.title }}</view>
            <text class="text">{{ risk.conclusion }}</text>
            <view v-if="risk.evidenceQuote" class="quote">{{ risk.evidenceQuote }}</view>
            <view class="text">法规依据：{{ risk.legalBasis }}</view>
            <view class="text">建议：{{ risk.suggestion }}</view>
          </view>
        </view>
        <view v-for="(turn, index) in turns" :key="index" class="card">
          <view class="title">{{ turn.role === 'user' ? '我' : '法律助手' }}</view>
          <text class="text" selectable>{{ turn.text }}</text>
          <view v-for="citation in turn.citations" :key="citation.index" class="quote">
            <view>[{{ citation.index }}] {{ citation.title }} {{ citation.articleNumber }}</view>
            <text class="text" selectable>{{ citation.quote }}</text>
            <view v-if="safeUrl(citation.sourceUrl)" class="link" @click="copySource(citation.sourceUrl)">复制法规来源链接</view>
          </view>
        </view>
        <view class="card">
          <textarea v-model="query" :disabled="busy || !ready" maxlength="2000" placeholder="例如：提前退租就没收押金，合同里有依据吗？" />
          <button type="primary" :disabled="!ready || busy || !query.trim()" :loading="busy" @click="ask">发送问题</button>
          <view class="hint">{{ progress }}</view>
        </view>
      </template>
      <view class="disclaimer">结果仅供法律信息参考，可能遗漏风险，不构成律师意见；重要决定请咨询专业律师。</view>
    </scroll-view>
  </view>
</template>

<script>
export default {
  data() {
    return { enabled: false, aiEnabled: false, contracts: [], selectedIndex: 0, busy: false,
      assessment: null, turns: [], query: '', progress: '', active: true,
      peerId: '', peerName: '', chat: null, sources: [], sourceIndex: 0, binding: null, loaded: false };
  },
  computed: {
    selected() { return this.contracts[this.selectedIndex]; },
    chatMode() { return !!this.peerId; },
    source() { return this.sources[this.sourceIndex]; },
    ready() { return this.chatMode ? !!this.chat : !!this.selected; },
    newCount() { return this.chat ? this.chat.newMessageCount : 0; },
    currentLabel() {
      const current = this.chat && this.chat.current;
      return !current ? '' : current.documentType === 'CHAT_ONLY' ? '仅聊天记录' : current.filename;
    }
  },
  async onLoad(options) {
    this.peerId = options.peerId || '';
    this.peerName = options.peerName ? decodeURIComponent(options.peerName) : '对方';
    const status = await this.$http({ url: '/legal/status' });
    this.enabled = status.enabled; this.aiEnabled = status.aiEnabled;
    if (!this.enabled) return;
    if (this.chatMode) {
      await this.loadChat();
    } else {
      this.contracts = await this.$http({ url: '/legal/workspace/contracts' });
      if (options.contractId) {
        const index = this.contracts.findIndex(c => c.id == options.contractId);
        if (index >= 0) this.selectedIndex = index;
      }
      if (this.selected) await this.loadHistory();
    }
    this.loaded = true;
  },
  onShow() {
    // Coming back from the chat: the new-message count and chat files may have changed.
    if (this.loaded && this.chatMode && !this.busy) this.loadChat();
  },
  onUnload() { this.active = false; },
  methods: {
    safeUrl(url) { return /^https:\/\//i.test(url || ''); },
    copySource(url) { uni.setClipboardData({ data: url }); },
    statusText(status) { return { COMPLETED: '已完成', FAILED: '失败', PENDING: '等待处理', RUNNING: '分析中', WAITING_REVIEW: '等待人工复核' }[status] || status; },
    requestId() { return `legal-${Date.now()}-${Math.random().toString(36).slice(2)}`; },
    selectContract(e) { this.selectedIndex = Number(e.detail.value); this.assessment = null; this.turns = []; this.progress = ''; this.loadHistory(); },
    selectSource(e) { this.sourceIndex = Number(e.detail.value); },
    formatTime(time) {
      if (!time) return '';
      const d = new Date(time);
      return `${d.getMonth() + 1}-${d.getDate()}`;
    },
    selection() {
      const [source, id] = this.source.key.split(':');
      if (source === 'CHAT_FILE') return { source, messageId: id };
      if (source === 'RENT_CONTRACT') return { source, rentContractId: id };
      return { source: 'CHAT_ONLY' };
    },
    async loadChat() {
      const chat = await this.$http({ url: `/legal/workspace/chat/${this.peerId}` });
      if (!this.active) return;
      const previous = this.source && this.source.key;
      this.chat = chat;
      this.assessment = chat.assessment;
      this.sources = [{ key: 'CHAT_ONLY', label: '仅聊天记录（没有书面合同）' },
        ...chat.files.map(f => ({ key: `CHAT_FILE:${f.messageId}`, label: `${f.name}（${f.fromSelf ? '我' : '对方'}发送 ${this.formatTime(f.sendTime)}）` })),
        ...chat.rentContracts.map(c => ({ key: `RENT_CONTRACT:${c.id}`, label: `平台合同 ${c.title}` }))];
      const sourceKey = chat.current && chat.current.sourceKey;
      const keys = this.sources.map(s => s.key);
      if (sourceKey && keys.includes(sourceKey)) {
        this.binding = { ...chat.current, key: sourceKey };
      }
      const wanted = previous && keys.includes(previous) ? previous
        : sourceKey && keys.includes(sourceKey) ? sourceKey : keys.length > 1 ? keys[1] : 'CHAT_ONLY';
      this.sourceIndex = keys.indexOf(wanted);
      const history = await this.$http({ url: `/legal/workspace/history/${chat.sessionId}` });
      this.turns = this.toTurns(history);
    },
    toTurns(history) {
      return history.reverse().flatMap(task => [
        { role: 'user', text: task.queryText || '' },
        { role: 'assistant', text: task.status === 'COMPLETED' ? task.answerText || '' : task.errorMessage || this.statusText(task.status), citations: task.status === 'COMPLETED' ? task.citations : [] }
      ]);
    },
    async loadHistory() {
      const id = this.selected.id;
      const [history, report] = await Promise.all([
        this.$http({ url: `/legal/workspace/history/${id}` }),
        this.$http({ url: `/legal/workspace/assessments/${id}/latest` })
      ]);
      if (!this.selected || id !== this.selected.id) return;
      this.assessment = report;
      this.turns = this.toTurns(history);
    },
    async context() {
      if (!this.chatMode) return this.$http({ url: `/legal/workspace/contracts/${this.selected.id}/prepare`, method: 'POST' });
      if (!this.binding || this.binding.key !== this.source.key) {
        const binding = await this.$http({ url: `/legal/workspace/chat/${this.peerId}/prepare`, method: 'POST', data: this.selection() });
        this.binding = { ...binding, key: this.source.key };
      }
      return this.binding;
    },
    async poll(url) {
      for (let i = 0; i < 120 && this.active; i++) {
        const result = await this.$http({ url });
        this.progress = this.statusText(result.status);
        if (['COMPLETED', 'FAILED', 'WAITING_REVIEW'].includes(result.status)) return result;
        await new Promise(resolve => setTimeout(resolve, 1500));
      }
      if (this.active) uni.showToast({ title: '任务仍在处理中', icon: 'none' });
    },
    async review() {
      if (!this.ready || this.busy) return;
      this.busy = true;
      try {
        if (this.chatMode) {
          const result = await this.$http({ url: `/legal/workspace/chat/${this.peerId}/analyze`, method: 'POST',
            data: { ...this.selection(), requestId: this.requestId() } });
          this.binding = { ...result, key: this.source.key };
          this.assessment = result.assessment;
        } else {
          const ctx = await this.context();
          this.assessment = await this.$http({ url: '/legal/assessments', method: 'POST', data: { contractId: ctx.contractId, requestId: this.requestId() } });
        }
        this.assessment = await this.poll(`/legal/assessments/${this.assessment.jobId}`) || this.assessment;
        if (this.chatMode && this.active) await this.loadChat();
      } finally { this.busy = false; }
    },
    async ask() {
      const question = this.query.trim();
      if (!question || !this.ready || this.busy) return;
      this.busy = true;
      try {
        const ctx = await this.context();
        const task = await this.$http({ url: '/legal/agent/tasks', method: 'POST', data: { chatConversationId: ctx.chatConversationId, query: question, requestId: this.requestId() } });
        this.turns.push({ role: 'user', text: question }); this.query = '';
        const result = await this.poll(`/legal/agent/tasks/${task.taskId}`);
        if (result) this.turns.push({ role: 'assistant', text: result.status === 'COMPLETED'
          ? (result.contextConflict ? '聊天或合同在回答期间发生变化，请重新提问。\n' : '') + (result.answerText || '') + (result.degraded ? '\n（当前为降级回答）' : '')
          : result.status === 'WAITING_REVIEW' ? '回答正在等待人工复核，请稍后刷新问答记录。' : result.errorMessage || '任务处理失败，请重试。', citations: result.status === 'COMPLETED' ? result.citations : [] });
      } finally { this.busy = false; }
    }
  }
};
</script>

<style scoped lang="scss">
.legal-page { height: 100%; display: flex; flex-direction: column; background: #f5f7fa; }
.content { flex: 1; min-height: 0; }
.card { margin: 24rpx; padding: 28rpx; background: white; border-radius: 16rpx; }
.stale { background: #fff7e6; color: #ad6800; line-height: 1.7; font-size: 26rpx; }
.title { font-weight: 600; margin-bottom: 16rpx; }
.picker { padding: 24rpx 0; color: #365caa; }
.hint, .disclaimer { color: #667085; font-size: 24rpx; margin-top: 20rpx; line-height: 1.7; }
.disclaimer { padding: 0 28rpx 40rpx; }
.text { white-space: pre-wrap; overflow-wrap: anywhere; line-height: 1.8; }
.quote { padding: 20rpx; margin: 16rpx 0; background: #f2f4f7; }
.risk { border-top: 1px solid #eee; padding-top: 24rpx; margin-top: 24rpx; }
.link { color: #365caa; margin-top: 16rpx; }
textarea { width: 100%; height: 180rpx; margin-bottom: 20rpx; }
</style>
