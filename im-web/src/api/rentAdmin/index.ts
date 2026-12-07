import request from '@/utils/request';
import type { HouseReportVO, HouseVO, LandlordApplyVO, PageVO, RentStatsVO, ReportHandleDTO, ReviewDTO } from './types';

/** 租房业务统计 */
export const getRentStats = () => {
  return request<RentStatsVO>({ url: '/rent/admin/stats', method: 'get' });
};

/** 待审核房源 */
export const listPendingHouse = (pageNo: number, pageSize: number) => {
  return request<PageVO<HouseVO>>({ url: '/house/admin/pending', method: 'get', params: { pageNo, pageSize } });
};

/** 房源详情 */
export const findHouse = (id: number) => {
  return request<HouseVO>({ url: `/house/find/${id}`, method: 'get' });
};

/** 审核房源 */
export const reviewHouse = (data: ReviewDTO) => {
  return request<void>({ url: '/house/admin/review', method: 'post', data });
};

/** 房东认证申请列表 */
export const listLandlordApply = (status: number | undefined, pageNo: number, pageSize: number) => {
  return request<PageVO<LandlordApplyVO>>({
    url: '/landlord/admin/apply/list',
    method: 'get',
    params: { status, pageNo, pageSize }
  });
};

/** 审核房东认证 */
export const reviewLandlordApply = (data: ReviewDTO) => {
  return request<void>({ url: '/landlord/admin/apply/review', method: 'post', data });
};

/** 举报列表 */
export const listReport = (status: number | undefined, pageNo: number, pageSize: number) => {
  return request<PageVO<HouseReportVO>>({ url: '/report/admin/list', method: 'get', params: { status, pageNo, pageSize } });
};

/** 处理举报 */
export const handleReport = (data: ReportHandleDTO) => {
  return request<void>({ url: '/report/admin/handle', method: 'post', data });
};
