import request from '@/utils/request';
import type { MessageTailResult } from '@/types';

export interface MessageTailCheckDTO {
  friendIds?: number[];
  groupIds?: number[];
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
