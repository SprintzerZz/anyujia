const RENT_TYPE = {
	WHOLE: 1,
	SHARED: 2
}

const RENT_TYPE_TEXT = {
	1: '整租',
	2: '合租'
}

const HOUSE_STATUS = {
	PENDING: 0,
	ONLINE: 1,
	REJECTED: 2,
	OFFLINE: 3
}

const HOUSE_STATUS_TEXT = {
	0: '待审核',
	1: '已上架',
	2: '已驳回',
	3: '已下架'
}

const REVIEW_STATUS = {
	PENDING: 0,
	APPROVED: 1,
	REJECTED: 2
}

const FACILITIES = ['空调', '洗衣机', '冰箱', '热水器', '宽带', '床', '衣柜', '燃气', '电梯', '阳台', '独卫', '可做饭'];

const layoutText = (h) => `${h.rooms}室${h.halls}厅${h.baths}卫`;

const APPOINTMENT_STATUS = {
	PENDING: 0,
	CONFIRMED: 1,
	REJECTED: 2,
	CANCELED: 3
}

const APPOINTMENT_STATUS_TEXT = {
	0: '待确认',
	1: '已确认',
	2: '已拒绝',
	3: '已取消'
}

const REPORT_REASONS = [
	{ value: 1, label: '虚假房源' },
	{ value: 2, label: '价格不实' },
	{ value: 3, label: '已出租' },
	{ value: 4, label: '中介冒充房东' },
	{ value: 5, label: '其他' }
]

const REPORT_STATUS = {
	PENDING: 0,
	OFFLINE: 1,
	INVALID: 2
}

const REPORT_STATUS_TEXT = {
	0: '待处理',
	1: '已下架房源',
	2: '举报不成立'
}

const NOTIFICATION_TYPE = {
	LANDLORD_APPLY: 1,
	HOUSE_REVIEW: 2,
	APPOINTMENT: 3,
	REPORT_RESULT: 4,
	HOUSE_OFFLINE: 5,
	CONTRACT: 6,
	REVIEW: 7
}

// 系统消息中的站内通知类型,与后端 MessageType.SYSTEM_NOTIFY 一致
const SYSTEM_NOTIFY_MSG_TYPE = 70;

const pad = (n) => (n < 10 ? '0' : '') + n;
const formatDateTime = (ms) => {
	if (!ms) {
		return '';
	}
	const d = new Date(ms);
	return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

const CONTRACT_STATUS = {
	PENDING: 0,
	SIGNED: 1,
	REJECTED: 2,
	CANCELED: 3
}

const CONTRACT_STATUS_TEXT = {
	0: '待租客签署',
	1: '已签署',
	2: '租客已拒绝',
	3: '房东已撤销'
}

const REVIEW_TAGS = ['房东靠谱', '房源真实', '交通便利', '安静舒适', '设施齐全', '性价比高', '维修及时', '与描述不符'];

const formatDistance = (m) => {
	if (m === null || m === undefined) {
		return '';
	}
	return m < 1000 ? `${m}m` : `${(m / 1000).toFixed(1)}km`;
}

const formatDate = (ms) => formatDateTime(ms).substring(0, 10);

// 统一使用 GCJ-02 坐标,与 uni.chooseLocation / map 组件一致
const getLocation = () => {
	return new Promise((resolve, reject) => {
		uni.getLocation({
			type: 'gcj02',
			success: (res) => resolve({ longitude: res.longitude, latitude: res.latitude }),
			fail: reject
		})
	})
}
export {
	CONTRACT_STATUS,
	CONTRACT_STATUS_TEXT,
	REVIEW_TAGS,
	formatDistance,
	formatDate,
	getLocation,
	RENT_TYPE,
	RENT_TYPE_TEXT,
	HOUSE_STATUS,
	HOUSE_STATUS_TEXT,
	REVIEW_STATUS,
	FACILITIES,
	layoutText,
	APPOINTMENT_STATUS,
	APPOINTMENT_STATUS_TEXT,
	REPORT_REASONS,
	REPORT_STATUS,
	REPORT_STATUS_TEXT,
	NOTIFICATION_TYPE,
	SYSTEM_NOTIFY_MSG_TYPE,
	formatDateTime
}
