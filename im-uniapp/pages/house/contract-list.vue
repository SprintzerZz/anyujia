<template>
	<view class="page contract-list">
		<nav-bar back>我的合同</nav-bar>
		<view v-if="isLandlord" class="tabs">
			<uni-segmented-control :current="role" :values="['我签署的', '我发起的']" styleType="button"
				@clickItem="onRoleChange"></uni-segmented-control>
		</view>
		<view class="status-bar">
			<text v-for="s in statusOptions" :key="s.label" class="status-item" :class="{ active: status === s.value }"
				@click="onStatusChange(s.value)">{{ s.label }}</text>
		</view>
		<scroll-view class="content" scroll-y="true" @scrolltolower="loadMore()">
			<view v-for="c in items" :key="c.id" class="item" @click="onOpen(c)">
				<view class="house">
					<image class="cover" :src="c.houseCover" mode="aspectFill"></image>
					<view class="house-info">
						<view class="title">{{ c.houseTitle }}</view>
						<view class="desc">{{ c.rentPrice }}元/月 · 押金{{ c.deposit }}元</view>
						<view class="desc">{{ c.startDate }} 至 {{ c.endDate }}</view>
					</view>
					<text class="status" :class="'status-' + c.status">{{ c.statusText }}</text>
				</view>
				<view class="footer">
					<text>{{ role == ROLE.LANDLORD ? '租客' : '房东' }}:{{ role == ROLE.LANDLORD ? c.tenantNickName : c.landlordNickName }}</text>
					<text>{{ formatDate(c.createdTime) }}</text>
				</view>
			</view>
			<no-data-tip v-if="!loading && items.length == 0" tip="暂无合同"></no-data-tip>
			<uni-load-more v-else :status="loadStatus"></uni-load-more>
		</scroll-view>
	</view>
</template>

<script>
import { userStore } from '@/store/stores.js'
import { CONTRACT_STATUS, formatDate } from '@/common/house.js'

const ROLE = {
	TENANT: 0,
	LANDLORD: 1
}

export default {
	data() {
		return {
			ROLE,
			role: ROLE.TENANT,
			status: null,
			statusOptions: [
				{ label: '全部', value: null },
				{ label: '待签署', value: CONTRACT_STATUS.PENDING },
				{ label: '已签署', value: CONTRACT_STATUS.SIGNED },
				{ label: '已拒签', value: CONTRACT_STATUS.REJECTED },
				{ label: '已撤销', value: CONTRACT_STATUS.CANCELED }
			],
			items: [],
			total: 0,
			pageNo: 1,
			pageSize: 10,
			loading: false,
			loaded: false
		}
	},
	methods: {
		formatDate,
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
			const path = role == ROLE.LANDLORD ? '/contract/landlord/list' : '/contract/tenant/list';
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
		onOpen(c) {
			uni.navigateTo({ url: '/pages/house/contract-detail?id=' + c.id })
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
	},
	onShow() {
		// 从详情页签署/撤销返回后刷新状态
		this.load(true);
	}
}
</script>

<style scoped lang="scss">
.contract-list {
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

		.footer {
			display: flex;
			justify-content: space-between;
			padding: 16rpx 24rpx;
			font-size: $im-font-size-smaller;
			color: $im-text-color-lighter;
			border-top: 1rpx solid $im-border;
		}
	}
}
</style>
