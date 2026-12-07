import request from '@/utils/request';

export interface LegalContract {
  id: string;
  title: string;
  status: string;
}
export interface LegalBinding {
  contractId: string;
  chatConversationId: string;
}
export interface LegalCitation {
  index: number;
  title: string;
  articleNumber?: string;
  quote: string;
  sourceUrl: string;
}
export interface LegalTask {
  taskId: string;
  status: string;
  queryText?: string;
  answerText?: string;
  citations?: LegalCitation[];
  degraded?: boolean;
  reviewRequired?: boolean;
  contextConflict?: boolean;
  errorMessage?: string;
}
export interface LegalRisk {
  riskCode: string;
  level: string;
  title: string;
  conclusion: string;
  evidenceQuote: string;
  legalBasis: string;
  suggestion: string;
}
export interface LegalAssessment {
  jobId: string;
  status: string;
  summary?: string;
  errorMessage?: string;
  risks?: LegalRisk[];
}

export const legalStatus = () => request<{ enabled: boolean; aiEnabled: boolean }>({ url: '/legal/status' });
export const legalContracts = () => request<LegalContract[]>({ url: '/legal/workspace/contracts' });
export const prepareLegal = (id: string) => request<LegalBinding>({ url: `/legal/workspace/contracts/${id}/prepare`, method: 'post' });
export const bindLegal = (id: string) => request<LegalBinding>({ url: `/legal/workspace/bind/${id}`, method: 'post' });
export const uploadLegal = (id: string, file: File) => {
  const data = new FormData();
  data.append('file', file);
  return request<{ contractId: string }>({ url: '/legal/contracts/upload', method: 'post', params: { conversationId: id }, data });
};
export const askLegal = (chatConversationId: string, query: string, requestId: string) =>
  request<LegalTask>({ url: '/legal/agent/tasks', method: 'post', data: { chatConversationId, query, requestId } });
export const getLegalTask = (id: string) => request<LegalTask>({ url: `/legal/agent/tasks/${id}` });
export const getLegalHistory = (id: string) => request<LegalTask[]>({ url: `/legal/workspace/history/${id}` });
export const startLegalAssessment = (contractId: string, requestId: string) =>
  request<LegalAssessment>({ url: '/legal/assessments', method: 'post', data: { contractId, requestId } });
export const getLegalAssessment = (id: string) => request<LegalAssessment>({ url: `/legal/assessments/${id}` });
export const latestLegalAssessment = (id: string) => request<LegalAssessment | null>({ url: `/legal/workspace/assessments/${id}/latest` });
export interface LegalReview {
  taskId: string;
  reason: string;
  answerJson: string;
  leaseUntil: string;
}
export const claimLegalReview = () => request<LegalReview | null>({ url: '/legal/agent/reviews/claim', method: 'post' });
export const resolveLegalReview = (id: string, approve: boolean, comment: string) =>
  request<void>({ url: `/legal/agent/tasks/${id}/review/${approve ? 'approve' : 'reject'}`, method: 'post', data: { comment } });
export const ingestLegalSource = (data: {
  title: string;
  issuer: string;
  regionCode: string;
  effectiveFrom: string;
  sourceUrl: string;
  fullText: string;
}) => request<unknown>({ url: '/legal/knowledge/sources', method: 'post', data });
export interface LegalChatFile {
  messageId: string;
  name: string;
  size?: number;
  sendTime?: number;
  fromSelf: boolean;
}
export type LegalChatSource = 'CHAT_ONLY' | 'CHAT_FILE' | 'RENT_CONTRACT';
export interface LegalChatState {
  sessionId: string;
  houseLinked: boolean;
  analyzedAt?: number;
  newMessageCount: number;
  current?: { contractId: string; chatConversationId: string; filename: string; documentType: string; sourceKey?: string } | null;
  assessment?: LegalAssessment | null;
  files: LegalChatFile[];
  rentContracts: LegalContract[];
}
export interface LegalChatSelection {
  source: LegalChatSource;
  messageId?: string;
  rentContractId?: string;
  requestId?: string;
}
export const legalChatState = (peerId: number | string) => request<LegalChatState>({ url: `/legal/workspace/chat/${peerId}` });
export const prepareLegalChat = (peerId: number | string, data: LegalChatSelection) =>
  request<LegalBinding>({ url: `/legal/workspace/chat/${peerId}/prepare`, method: 'post', data });
export const analyzeLegalChat = (peerId: number | string, data: LegalChatSelection) =>
  request<LegalBinding & { assessment: LegalAssessment }>({ url: `/legal/workspace/chat/${peerId}/analyze`, method: 'post', data });
