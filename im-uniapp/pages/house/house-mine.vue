<template>
	<view class="page house-mine">
		<nav-bar back add @add="onPublish()">我的房源</nav-bar>
		<scroll-view class="content" scroll-y="true" @scrolltolower="loadMore()">
			<view v-for="h in houses" :key="h.id" class="house-wrap">
				<house-item :house="h" @click="onOpenHouse(h)">
					<template v-slot:tag>
						<text class="status" :class="'status-' + h.status">{{ statusText(h.status) }}</text>
					</template>
				</house-item>
				<view v-if="h.status == HOUSE_STATUS.REJECTED && h.rejectReason" class="reject-reason">
					驳回原因：{{ h.rejectReason }}
				</view>
				<view class="actions">
					<text v-if="h.status == HOUSE_STATUS.ONLINE" class="action" @click="onCreateContract(h)">发起签约</text>
					<text class="action" @click="onEdit(h)">编辑</text>
					<text v-if="h.status == HOUSE_STATUS.ONLINE" class="action" @click="onOffline(h)">下架</text>
					<text v-if="h.status == HOUSE_STATUS.OFFLINE" class="action" @click="onOnline(h)">上架</text>
					<text class="action danger" @click="onDelete(h)">删除</text>
				</view>
			</view>
			<no-data-tip v-if="!loading && houses.length == 0" tip="还没有发布房源,点击右上角发布"></no-data-tip>
			<uni-load-more v-else :status="loadStatus"></uni-load-more>
		</scroll-view>
		<popup-modal ref="modal"></popup-modal>
	</view>
</template>

<script>
import { HOUSE_STATUS, HOUSE_STATUS_TEXT } from '@/common/house.js'

export default {
	data() {
		return {
			HOUSE_STATUS,
			houses: [],
			total: 0,
			pageNo: 1,
			pageSize: 10,
			loading: false
		}
	},
	methods: {
		statusText(status) {
			return HOUSE_STATUS_TEXT[status] || '';
		},
		async loadHouses(reset) {
			if (this.loading) {
				return;
			}
			const pageNo = reset ? 1 : this.pageNo + 1;
			this.loading = true;
			try {
				const page = await this.$http({
					url: `/house/mine?pageNo=${pageNo}&pageSize=${this.pageSize}`,
					method: 'GET'
				});
				this.pageNo = pageNo;
				this.total = page.total;
				this.houses = reset ? page.records : this.houses.concat(page.records);
			} finally {
				this.loading = false;
			}
		},
		loadMore() {
			if (!this.loading && !this.noMore) {
				this.loadHouses(false);
			}
		},
		onPublish() {
			uni.navigateTo({ url: '/pages/house/house-edit' })
		},
		onOpenHouse(h) {
			uni.navigateTo({ url: '/pages/house/house-detail?id=' + h.id })
		},
		onCreateContract(h) {
			uni.navigateTo({ url: '/pages/house/contract-create?houseId=' + h.id })
		},
		onEdit(h) {
			uni.navigateTo({ url: '/pages/house/house-edit?id=' + h.id })
		},
		onOffline(h) {
			this.$http({ url: '/house/offline/' + h.id, method: 'PUT' }).then(() => {
				h.status = HOUSE_STATUS.OFFLINE;
				uni.showToast({ title: '已下架', icon: 'none' });
			})
		},
		onOnline(h) {
			this.$http({ url: '/house/online/' + h.id, method: 'PUT' }).then(() => {
				h.status = HOUSE_STATUS.ONLINE;
				uni.showToast({ title: '已重新上架', icon: 'none' });
			})
		},
		onDelete(h) {
			this.$refs.modal.open({
				title: '确认删除',
				content: `确认删除房源'${h.title}'吗?`,
				success: () => {
					this.$http({ url: '/house/delete/' + h.id, method: 'DELETE' }).then(() => {
						this.houses = this.houses.filter(item => item.id != h.id);
						this.total--;
					})
				}
			});
		}
	},
	computed: {
		noMore() {
			return this.houses.length >= this.total;
		},
		loadStatus() {
			if (this.loading) {
				return 'loading';
			}
			return this.noMore ? 'noMore' : 'more';
		}
	},
	onShow() {
		this.loadHouses(true);
	}
}
</script>

<style scoped lang="scss">
.house-mine {
	.content {
		height: 100%;
	}

	.house-wrap {
		margin-bottom: 16rpx;
		background: white;

		.status {
			font-size: $im-font-size-smaller-extra;
			padding: 4rpx 12rpx;
			border-radius: 8rpx;

			&.status-0 {
				color: $im-color-warning;
				background: rgba(243, 167, 63, 0.12);
			}

			&.status-1 {
				color: $im-color-success;
				background: rgba(24, 188, 55, 0.12);
			}

			&.status-2 {
				color: $im-color-danger;
				background: rgba(228, 61, 51, 0.12);
			}

			&.status-3 {
				color: $im-color-info;
				background: rgba(143, 147, 156, 0.12);
			}
		}

		.reject-reason {
			padding: 0 24rpx 12rpx;
			font-size: $im-font-size-smaller;
			color: $im-color-danger;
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
