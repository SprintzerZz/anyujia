<template>
	<view class="page notification">
		<nav-bar back>系统通知</nav-bar>
		<view v-if="items.length" class="toolbar">
			<text class="read-all" @click="onReadAll()">全部已读</text>
		</view>
		<scroll-view class="content" scroll-y="true" @scrolltolower="loadMore()">
			<view v-for="n in items" :key="n.id" class="item" @click="onOpen(n)">
				<view class="head">
					<view v-if="!n.isRead" class="dot"></view>
					<text class="title">{{ n.title }}</text>
					<text class="time">{{ $date.toTimeText(n.createdTime) }}</text>
				</view>
				<view class="text">{{ n.content }}</view>
			</view>
			<no-data-tip v-if="!loading && items.length == 0" tip="暂无通知"></no-data-tip>
			<uni-load-more v-else :status="loadStatus"></uni-load-more>
		</scroll-view>
	</view>
</template>

<script>
import { rentStore, userStore } from '@/store/stores.js'
import { NOTIFICATION_TYPE } from '@/common/house.js'

export default {
	data() {
		return {
			items: [],
			total: 0,
			pageNo: 1,
			pageSize: 20,
			loading: false
		}
	},
	methods: {
		async load(reset) {
			if (this.loading) {
				return;
			}
			const pageNo = reset ? 1 : this.pageNo + 1;
			this.loading = true;
			try {
				const page = await this.$http({
					url: `/notification/list?pageNo=${pageNo}&pageSize=${this.pageSize}`,
					method: 'GET'
				});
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
		onReadAll() {
			this.$http({ url: '/notification/read/all', method: 'PUT' }).then(() => {
				this.items.forEach(n => n.isRead = true);
				rentStore.setUnreadNotifyCount(0);
			})
		},
		markRead(n) {
			if (n.isRead) {
				return;
			}
			n.isRead = true;
			rentStore.setUnreadNotifyCount(rentStore.unreadNotifyCount - 1);
			this.$http({ url: '/notification/read/' + n.id, method: 'PUT' }).catch((e) => console.log(e));
		},
		onOpen(n) {
			this.markRead(n);
			const url = this.targetUrl(n);
			if (url) {
				uni.navigateTo({ url });
			}
		},
		targetUrl(n) {
			switch (n.type) {
				case NOTIFICATION_TYPE.LANDLORD_APPLY:
					return '/pages/house/landlord-apply';
				case NOTIFICATION_TYPE.HOUSE_REVIEW:
				case NOTIFICATION_TYPE.HOUSE_OFFLINE:
					return n.bizId ? '/pages/house/house-detail?id=' + n.bizId : '';
				case NOTIFICATION_TYPE.CONTRACT:
					return n.bizId ? '/pages/house/contract-detail?id=' + n.bizId : '';
				case NOTIFICATION_TYPE.REVIEW:
					return n.bizId ? '/pages/house/house-reviews?houseId=' + n.bizId : '';
				case NOTIFICATION_TYPE.APPOINTMENT:
					return '/pages/house/appointment' + (userStore.userInfo.isLandlord ? '?role=landlord' : '');
				default:
					return '';
			}
		}
	},
	computed: {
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
	onLoad() {
		this.load(true);
		rentStore.loadUnreadNotifyCount().catch((e) => console.log(e));
	}
}
</script>

<style scoped lang="scss">
.notification {
	display: flex;
	flex-direction: column;

	.toolbar {
		display: flex;
		justify-content: flex-end;
		padding: 16rpx 32rpx;
		background: white;

		.read-all {
			font-size: $im-font-size-small;
			color: $im-color-primary;
		}
	}

	.content {
		flex: 1;
		overflow: hidden;
	}

	.item {
		margin-top: 16rpx;
		padding: 24rpx 32rpx;
		background: white;

		.head {
			display: flex;
			align-items: center;

			.dot {
				width: 14rpx;
				height: 14rpx;
				border-radius: 50%;
				margin-right: 12rpx;
				background: $im-color-danger;
			}

			.title {
				flex: 1;
				font-size: $im-font-size;
				font-weight: 600;
			}

			.time {
				font-size: $im-font-size-smaller-extra;
				color: $im-text-color-lighter;
			}
		}

		.text {
			margin-top: 12rpx;
			font-size: $im-font-size-small;
			line-height: 1.6;
			color: $im-text-color-light;
			word-break: break-all;
		}
	}
}
</style>
