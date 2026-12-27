<template>
	<view class="rent-panel appointment">

		<view v-if="!standalone" class="rent-heading">
			<text>看房预约</text>
			<view class="rent-pill" :class="{ primary: !day }" @click="selectDay(null)">全部日期</view>
		</view>
		<view v-if="isLandlord && standalone" class="tabs">
			<uni-segmented-control :current="role" :values="['我的预约', '收到的预约']" styleType="button"
				@clickItem="onRoleChange"></uni-segmented-control>
		</view>
		<view class="rent-segments">
			<text v-for="s in statusOptions" :key="s.label" class="item-tab" :class="{ selected: status === s.value }"
				@click="onStatusChange(s.value)">{{ s.label }}</text>
		</view>
		<view v-if="role === ROLE.LANDLORD" class="week">
			<view v-if="standalone" class="day" :class="{ picked: !day }" @click="selectDay(null)">全部</view>
			<view v-for="d in days" :key="d.start" class="day" :class="{ picked: day && day.start === d.start }" @click="selectDay(d)">
				<text>{{ d.label }}</text><text class="num">{{ d.num }}</text>
			</view>
		</view>
		<scroll-view class="content" scroll-y="true" @scrolltolower="loadMore()">
			<view v-for="a in items" :key="a.id" class="item">
				<view class="slot">{{ formatDateTime(a.appointTime) }}</view>
				<view class="house" @click="onOpenHouse(a)">
					<image class="cover" :src="a.houseCover" mode="aspectFill"></image>
					<view class="house-info">
						<view class="title">{{ a.houseTitle }}</view>
						<view class="desc">{{ a.community }} · {{ a.price }}元/月</view>
					</view>
					<text class="status" :class="'status-' + a.status">{{ APPOINTMENT_STATUS_TEXT[a.status] }}</text>
				</view>
				<view class="detail">
					<view v-if="role == ROLE.LANDLORD" class="line">
						<text class="label">租客</text>{{ a.tenantNickName }}
					</view>
					<view v-else class="line">
						<text class="label">房东</text>{{ a.landlordNickName }}
					</view>
					<view v-if="role == ROLE.LANDLORD" class="line">
						<text class="label">电话</text>
						<text class="phone" @click="onCall(a.phone)">{{ a.phone }}</text>
					</view>
					<view v-if="a.remark" class="line"><text class="label">备注</text>{{ a.remark }}</view>
					<view v-if="a.rejectReason" class="line"><text class="label">拒绝原因</text>{{ a.rejectReason }}</view>
				</view>
				<view class="actions">
					<view class="contact" @click="onContact(a)">{{ role === ROLE.LANDLORD ? '联系租客' : '联系房东' }}</view>
					<visit-actions :item="a" :owner="role === ROLE.LANDLORD" @changed="load(true)"></visit-actions>
				</view>
			</view>
			<no-data-tip v-if="!loading && items.length == 0" tip="暂无预约记录"></no-data-tip>
			<uni-load-more v-else :status="loadStatus"></uni-load-more>
		</scroll-view>
	</view>
</template>

<script>
import { userStore, chatStore } from '@/store/stores.js'
import { APPOINTMENT_STATUS, APPOINTMENT_STATUS_TEXT, formatDateTime } from '@/common/house.js'

const ROLE = {
	TENANT: 0,
	LANDLORD: 1
}

export default {
	props: { revision: Number, landlord: Boolean, standalone: Boolean },
	data() {
		return {
			ROLE,
			APPOINTMENT_STATUS,
			APPOINTMENT_STATUS_TEXT,
			role: this.landlord ? ROLE.LANDLORD : ROLE.TENANT,
			day: null,
			days: [],
			status: null,
			statusOptions: [
				{ label: '全部', value: null },
				{ label: '待确认', value: APPOINTMENT_STATUS.PENDING },
				{ label: '已确认', value: APPOINTMENT_STATUS.CONFIRMED },
				{ label: '已拒绝', value: APPOINTMENT_STATUS.REJECTED },
				{ label: '已取消', value: APPOINTMENT_STATUS.CANCELED }
			],
			openingChat: false,
			items: [],
			total: 0,
			pageNo: 1,
			pageSize: 10,
			requestId: 0,
			loading: false
		}
	},
	methods: {
		formatDateTime,
		selectDay(day) {
			this.day = day;
			this.load(true);
		},
		async onContact(a) {
			if (this.openingChat) return;
			this.openingChat = true;
			try {
				await this.openChat(a);
			} finally {
				this.openingChat = false;
			}
		},
		async openChat(a) {
			const owner = this.role === ROLE.LANDLORD;
			const type = this.$enums.CONVERSATION_TYPE.PRIVATE;
			const targetId = owner ? a.tenantId : a.landlordId;
			const convKey = this.$db.buildConversationKey(type, targetId);
			await chatStore.openChat({
				type, targetId,
				showName: owner ? a.tenantNickName : a.landlordNickName,
				headImage: owner ? a.tenantHeadImage : a.landlordHeadImage
			});
			uni.navigateTo({ url: `/pages/chat/chat-box?convKey=${convKey}&houseId=${a.houseId}&appointmentId=${a.id}` });
		},
		onRoleChange(e) {
			if (this.role != e.currentIndex) {
				this.role = e.currentIndex;
				this.load(true);
			}
		},
		onStatusChange(status) {
			if (this.status !== status) {
				this.status = status;
				this.load(true);
			}
		},
		async load(reset) {
			if (this.loading && !reset) return;
			const requestId = ++this.requestId;
			const pageNo = reset ? 1 : this.pageNo + 1;
			const role = this.role;
			const status = this.status;
			const path = role == ROLE.LANDLORD ? '/appointment/landlord/list' : '/appointment/tenant/list';
			let url = `${path}?pageNo=${pageNo}&pageSize=${this.pageSize}`;
			if (role === ROLE.LANDLORD && this.day) {
				url += `&startTime=${this.day.start}&endTime=${this.day.end}`;
			}
			if (status !== null) {
				url += '&status=' + status;
			}
			if (reset) {
				this.items = [];
				this.total = 0;
			}
			this.loading = true;
			try {
				const page = await this.$http({ url, method: 'GET' });
				if (role != this.role || status !== this.status) {
					return;
				}
				if (requestId !== this.requestId) return;
				this.pageNo = pageNo;
				this.total = page.total;
				this.items = reset ? page.records : this.items.concat(page.records);
			} finally {
				if (requestId === this.requestId) this.loading = false;
			}
		},
		loadMore() {
			if (!this.loading && !this.noMore) {
				this.load(false);
			}
		},
		onOpenHouse(a) {
			uni.navigateTo({ url: '/pages/house/house-detail?id=' + a.houseId })
		},
		onCall(phone) {
			// #ifdef APP-PLUS
			uni.makePhoneCall({ phoneNumber: phone });
			// #endif
			// #ifndef APP-PLUS
			uni.setClipboardData({ data: phone });
			// #endif
		},
	},
	computed: {
		isLandlord() {
			return !!userStore.userInfo.isLandlord;
		},
		noMore() {
			return this.items.length >= this.total;
		},
		loadStatus() {
			if (this.loading) {
				return 'loading';
			}
			return this.noMore ? 'noMore' : 'more';
		}
	},
	watch: {
		revision: {
			immediate: true,
			handler() {
				const initial = !this.days.length;
				this.days = Array.from({ length: 7 }, (_, i) => {
					const d = new Date();
					d.setHours(0, 0, 0, 0);
					d.setDate(d.getDate() + i);
					const start = d.getTime();
					const num = d.getDate();
					const label = ['今天', '明天', '后天'][i] || '周' + '日一二三四五六'[d.getDay()];
					return { start, end: d.setDate(num + 1), label, num };
				});
				if (!this.standalone && (initial || (this.day && this.day.start < this.days[0].start))) {
					this.day = this.days[0];
				}
				this.load(true)
			}
		}
	}
}
</script>

<style scoped lang="scss">
.appointment {
	display: flex;
	flex-direction: column;
	background: $im-bg;

	.tabs {
		padding: 16rpx 32rpx 0;
		background: #ffffff;
	}

	.week {
		display: flex;
		justify-content: space-between;
		padding: 0 32rpx 24rpx;
		gap: 8rpx;
	}
	.day {
		flex: 1;
		display: flex;
		flex-direction: column;
		align-items: center;
		justify-content: center;
		min-height: 112rpx;
		gap: 6rpx;
		border-radius: 28rpx;
		font-size: 22rpx;
		color: $im-text-color-light;
		font-variant-numeric: tabular-nums;
		transition: background-color 0.16s ease, color 0.16s ease;
		.num { font-size: 34rpx; font-weight: 600; color: $im-text-color; }
		&.picked {
			background: $im-color-primary;
			color: rgba(255, 255, 255, 0.88);
			.num { color: #ffffff; }
		}
	}
	.slot {
		padding: 24rpx 24rpx 0;
		font-size: 32rpx;
		font-weight: 600;
		color: $im-text-color;
		font-variant-numeric: tabular-nums;
	}

	.content {
		flex: 1;
		overflow: hidden;
	}

	.item {
		margin: 0 32rpx 24rpx;
		border-radius: 32rpx;
		background: #ffffff;
		box-shadow: 0 2rpx 10rpx rgba(0, 0, 0, 0.03);

		.house {
			display: flex;
			align-items: flex-start;
			padding: 20rpx 24rpx;

			.cover {
				width: 128rpx;
				height: 128rpx;
				border-radius: 16rpx;
				flex-shrink: 0;
				background: $im-bg;
			}

			.house-info {
				flex: 1;
				overflow: hidden;
				padding-left: 20rpx;

				.title {
					font-size: $im-font-size;
					font-weight: 600;
					color: $im-text-color;
					white-space: nowrap;
					overflow: hidden;
					text-overflow: ellipsis;
				}

				.desc {
					margin-top: 8rpx;
					font-size: $im-font-size-smaller;
					color: $im-text-color-light;
					font-variant-numeric: tabular-nums;
				}
			}

			.status {
				padding: 6rpx 16rpx;
				border-radius: 24rpx;
				flex-shrink: 0;
				font-size: 24rpx;
				font-weight: 500;
				background: $im-bg;
				color: $im-text-color-light;

				&.status-0 {
					background: #fff3e0;
					color: $im-color-warning;
				}

				&.status-1 {
					background: $im-color-primary-soft;
					color: $im-color-primary-ink;
				}

				&.status-2 {
					background: #ffeceb;
					color: $im-color-danger;
				}
			}
		}

		.detail {
			padding: 0 24rpx 20rpx;

			.line {
				font-size: $im-font-size-small;
				line-height: 1.7;
				color: $im-text-color;

				.label {
					display: inline-block;
					width: 120rpx;
					color: $im-text-color-lighter;
				}

				.phone {
					color: $im-color-primary-ink;
					font-variant-numeric: tabular-nums;
				}
			}
		}

		.actions {
			display: flex;
			align-items: center;
			padding: 20rpx 24rpx;
			border-top: 1rpx solid $im-border-light;
		}
		.contact {
			margin-right: auto;
			color: $im-color-primary-ink;
			font-weight: 500;
			font-size: 28rpx;
		}
	}
}
</style>
