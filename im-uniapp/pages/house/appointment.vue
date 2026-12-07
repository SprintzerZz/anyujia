<template>
	<view class="page appointment">
		<nav-bar back>看房预约</nav-bar>
		<view v-if="isLandlord" class="tabs">
			<uni-segmented-control :current="role" :values="['我的预约', '收到的预约']" styleType="button"
				@clickItem="onRoleChange"></uni-segmented-control>
		</view>
		<view class="status-bar">
			<text v-for="s in statusOptions" :key="s.label" class="status-item" :class="{ active: status === s.value }"
				@click="onStatusChange(s.value)">{{ s.label }}</text>
		</view>
		<scroll-view class="content" scroll-y="true" @scrolltolower="loadMore()">
			<view v-for="a in items" :key="a.id" class="item">
				<view class="house" @click="onOpenHouse(a)">
					<image class="cover" :src="a.houseCover" mode="aspectFill"></image>
					<view class="house-info">
						<view class="title">{{ a.houseTitle }}</view>
						<view class="desc">{{ a.community }} · {{ a.price }}元/月</view>
						<view class="desc">看房时间：{{ formatDateTime(a.appointTime) }}</view>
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
				<view v-if="a.status == APPOINTMENT_STATUS.PENDING || a.status == APPOINTMENT_STATUS.CONFIRMED"
					class="actions">
					<template v-if="role == ROLE.LANDLORD">
						<template v-if="a.status == APPOINTMENT_STATUS.PENDING">
							<text class="action" @click="onConfirm(a)">确认</text>
							<text class="action danger" @click="onReject(a)">拒绝</text>
						</template>
					</template>
					<text v-else class="action danger" @click="onCancel(a)">取消预约</text>
				</view>
			</view>
			<no-data-tip v-if="!loading && items.length == 0" tip="暂无预约记录"></no-data-tip>
			<uni-load-more v-else :status="loadStatus"></uni-load-more>
		</scroll-view>
	</view>
</template>

<script>
import { userStore } from '@/store/stores.js'
import { APPOINTMENT_STATUS, APPOINTMENT_STATUS_TEXT, formatDateTime } from '@/common/house.js'

const ROLE = {
	TENANT: 0,
	LANDLORD: 1
}

export default {
	data() {
		return {
			ROLE,
			APPOINTMENT_STATUS,
			APPOINTMENT_STATUS_TEXT,
			role: ROLE.TENANT,
			status: null,
			statusOptions: [
				{ label: '全部', value: null },
				{ label: '待确认', value: APPOINTMENT_STATUS.PENDING },
				{ label: '已确认', value: APPOINTMENT_STATUS.CONFIRMED },
				{ label: '已拒绝', value: APPOINTMENT_STATUS.REJECTED },
				{ label: '已取消', value: APPOINTMENT_STATUS.CANCELED }
			],
			items: [],
			total: 0,
			pageNo: 1,
			pageSize: 10,
			loading: false
		}
	},
	methods: {
		formatDateTime,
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
			if (this.loading) {
				return;
			}
			const pageNo = reset ? 1 : this.pageNo + 1;
			const role = this.role;
			const status = this.status;
			const path = role == ROLE.LANDLORD ? '/appointment/landlord/list' : '/appointment/tenant/list';
			let url = `${path}?pageNo=${pageNo}&pageSize=${this.pageSize}`;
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
				this.pageNo = pageNo;
				this.total = page.total;
				this.items = reset ? page.records : this.items.concat(page.records);
			} finally {
				this.loading = false;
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
		updateStatus(a, status, reason) {
			a.status = status;
			if (reason) {
				a.rejectReason = reason;
			}
		},
		onConfirm(a) {
			uni.showModal({
				title: '确认该预约?',
				content: '确认后将通知租客按时看房',
				success: (res) => {
					if (!res.confirm) {
						return;
					}
					this.$http({ url: '/appointment/confirm/' + a.id, method: 'PUT' }).then(() => {
						this.updateStatus(a, APPOINTMENT_STATUS.CONFIRMED);
						uni.showToast({ title: '已确认', icon: 'none' });
					})
				}
			})
		},
		onReject(a) {
			uni.showModal({
				title: '拒绝原因',
				editable: true,
				placeholderText: '如:该时间段不方便',
				success: (res) => {
					if (!res.confirm) {
						return;
					}
					const reason = (res.content || '').trim();
					if (!reason) {
						uni.showToast({ title: '请填写拒绝原因', icon: 'none' });
						return;
					}
					this.$http({
						url: '/appointment/reject',
						method: 'PUT',
						data: { id: a.id, reason }
					}).then(() => {
						this.updateStatus(a, APPOINTMENT_STATUS.REJECTED, reason);
						uni.showToast({ title: '已拒绝', icon: 'none' });
					})
				}
			})
		},
		onCancel(a) {
			uni.showModal({
				title: '确认取消预约?',
				success: (res) => {
					if (!res.confirm) {
						return;
					}
					this.$http({ url: '/appointment/cancel/' + a.id, method: 'PUT' }).then(() => {
						this.updateStatus(a, APPOINTMENT_STATUS.CANCELED);
						uni.showToast({ title: '已取消', icon: 'none' });
					})
				}
			})
		}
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
	onLoad(options) {
		if (options.role == 'landlord' && this.isLandlord) {
			this.role = ROLE.LANDLORD;
		}
		this.load(true);
	}
}
</script>

<style scoped lang="scss">
.appointment {
	display: flex;
	flex-direction: column;

	.tabs {
		padding: 20rpx 40rpx 0;
		background: white;
	}

	.status-bar {
		display: flex;
		justify-content: space-around;
		background: white;
		border-bottom: 1rpx solid $im-border;

		.status-item {
			line-height: 80rpx;
			font-size: $im-font-size-smaller;
			color: $im-text-color-light;

			&.active {
				color: $im-color-primary;
				font-weight: 600;
			}
		}
	}

	.content {
		flex: 1;
		overflow: hidden;
	}

	.item {
		margin-top: 16rpx;
		background: white;

		.house {
			display: flex;
			align-items: flex-start;
			padding: 24rpx;

			.cover {
				width: 140rpx;
				height: 140rpx;
				border-radius: 12rpx;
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
					white-space: nowrap;
					overflow: hidden;
					text-overflow: ellipsis;
				}

				.desc {
					margin-top: 8rpx;
					font-size: $im-font-size-smaller;
					color: $im-text-color-light;
				}
			}

			.status {
				flex-shrink: 0;
				font-size: $im-font-size-smaller;
				color: $im-text-color-lighter;

				&.status-0 {
					color: $im-color-warning;
				}

				&.status-1 {
					color: $im-color-success;
				}

				&.status-2 {
					color: $im-color-danger;
				}
			}
		}

		.detail {
			padding: 0 24rpx 16rpx;

			.line {
				font-size: $im-font-size-small;
				line-height: 1.8;

				.label {
					display: inline-block;
					width: 140rpx;
					color: $im-text-color-lighter;
				}

				.phone {
					color: $im-color-primary;
				}
			}
		}

		.actions {
			display: flex;
			justify-content: flex-end;
			padding: 16rpx 24rpx;
			border-top: 1rpx solid $im-border;

			.action {
				margin-left: 40rpx;
				font-size: $im-font-size-small;
				color: $im-color-primary;

				&.danger {
					color: $im-color-danger;
				}
			}
		}
	}
}
</style>
