import request from '@/utils/request';
import type { MessageTailResult } from '@/types';

export interface MessageTailCheckDTO {
  friendIds?: number[];
  groupIds?: number[];
}

export interface ClientReorderMetricsDTO {
  platform: 'web' | 'uniapp' | 'app' | 'h5' | 'mp' | 'other';
  chatType: 'private' | 'group';
  receivedCount: number;
  outOfOrderCount: number;
  gapPullTriggered: number;
  gapPullCancelled: number;
  stormEvents: number;
  bufferOverflows: number;
  reorderWaitMsSamples: number[];
}

/** 批量尾部消息序号校验 */
export const checkMessageTail = (data: MessageTailCheckDTO, silent = true) => {
  return request<MessageTailResult>({
    url: '/message/sync/tail',
    method: 'post',
    data,
    silent
  });
};

/** 批量上报客户端重排与补拉遥测指标至 Prometheus */
export const reportReorderMetrics = (data: ClientReorderMetricsDTO) => {
  return request<void>({
    url: '/message/sync/metrics',
    method: 'post',
    data,
    silent: true
  });
};
