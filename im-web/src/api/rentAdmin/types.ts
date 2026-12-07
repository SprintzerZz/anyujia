/** 租房管理后台相关类型（对齐 RentStatsController / HouseController / LandlordController / HouseReportController） */

export interface PageVO<T> {
  /** 总条数 */
  total: number;
  /** 当前页数据 */
  records: T[];
}

export interface RentDailyItem {
  /** 日期 yyyy-MM-dd */
  date: string;
  houses: number;
  appointments: number;
  contracts: number;
}

export interface RentCityItem {
  city: string;
  count: number;
}

export interface RentStatsVO {
  userCount: number;
  landlordCount: number;
  houseTotal: number;
  houseOnline: number;
  housePending: number;
  applyPending: number;
  reportPending: number;
  appointmentTotal: number;
  appointmentPending: number;
  contractSigned: number;
  contractPending: number;
  reviewCount: number;
  ratingAvg?: number | null;
  /** 近7天每日新增 */
  trend: RentDailyItem[];
  /** 在架房源最多的城市 */
  topCities: RentCityItem[];
}

export interface HouseImageVO {
  /** 原图 */
  url: string;
  /** 缩略图 */
  thumbUrl?: string;
}

export interface HouseVO {
  id: number;
  landlordId?: number;
  landlordNickName?: string;
  landlordHeadImage?: string;
  title: string;
  province?: string;
  city?: string;
  district?: string;
  community?: string;
  address?: string;
  /** 出租方式 1:整租 2:合租 */
  rentType?: number;
  rooms?: number;
  halls?: number;
  baths?: number;
  area?: number;
  floor?: string;
  orientation?: string;
  /** 月租金(元) */
  price?: number;
  payType?: string;
  /** 配套设施,逗号分隔 */
  facilities?: string;
  description?: string;
  coverImage?: string;
  /** 状态 0:待审核 1:已上架 2:已驳回 3:已下架 */
  status?: number;
  rejectReason?: string;
  viewCount?: number;
  createdTime?: number;
  /** 房源图片,仅详情返回 */
  images?: HouseImageVO[];
}

export interface LandlordApplyVO {
  id: number;
  userId?: number;
  nickName?: string;
  realName?: string;
  /** 联系电话(脱敏) */
  phone?: string;
  /** 身份证号(脱敏) */
  idCardNo?: string;
  /** 房产证或租赁授权书图片 */
  proofImage?: string;
  /** 状态 0:待审核 1:已通过 2:已驳回 */
  status?: number;
  rejectReason?: string;
  createdTime?: number;
}

export interface HouseReportVO {
  id: number;
  houseId?: number;
  houseTitle?: string;
  houseCover?: string;
  houseStatus?: number;
  landlordNickName?: string;
  reporterNickName?: string;
  reasonText?: string;
  description?: string;
  images?: string[];
  /** 状态 0:待处理 1:已下架 2:不成立 */
  status?: number;
  handleResult?: string;
  createdTime?: number;
}

export interface ReviewDTO {
  /** 房源id或申请id */
  id: number;
  /** 是否通过 */
  approved: boolean;
  /** 驳回原因,驳回时必填 */
  reason?: string;
}

export interface ReportHandleDTO {
  /** 举报id */
  id: number;
  /** true:举报属实,下架房源 false:举报不成立 */
  offline: boolean;
  /** 处理说明 */
  result: string;
}
