<template>
	<view class="rent-panel house-mine">

		<view class="rent-heading" :class="{ compact: standalone }">
			<text>{{ standalone ? '' : '我的房源' }}</text>
			<view class="rent-pill primary" @click="onPublish">＋ 发布房源</view>
		</view>
		<view class="rent-segments">
			<view v-for="option in options" :key="option.value" class="item-tab"
				:class="{ selected: filter === option.value }" @click="changeFilter(option.value)">{{ option.name }}</view>
		</view>
		<scroll-view class="content" scroll-y="true" @scrolltolower="loadMore()">
			<view v-for="h in houses" :key="h.id" class="house-wrap">
				<house-item featured managed :house="h" @click="onOpenHouse(h)">
					<template v-slot:tag>
						<text class="status" :class="'status-' + h.status">{{ statusText(h.status) }}</text>
					</template>
				</house-item>
				<view v-if="h.status == HOUSE_STATUS.REJECTED && h.rejectReason" class="reject-reason">
					驳回原因：{{ h.rejectReason }}
				</view>
				<view class="actions">
					<view class="rent-pill plain more" @click="more(h)"><uni-icons type="more-filled" size="20"></uni-icons></view>
					<view class="rent-pill plain" @click="onEdit(h)">编辑房源</view>
					<view v-if="h.status == HOUSE_STATUS.ONLINE" class="rent-pill" @click="onCreateContract(h)">发起签约</view>
					<view v-if="h.status == HOUSE_STATUS.OFFLINE" class="rent-pill primary" @click="onOnline(h)">重新上架</view>
				</view>
			</view>
			<no-data-tip v-if="!loading && houses.length == 0" tip="暂无符合条件的房源"></no-data-tip>
			<uni-load-more v-else :status="loadStatus"></uni-load-more>
		</scroll-view>
		<popup-modal ref="modal"></popup-modal>
	</view>
</template>

<script>
import { HOUSE_STATUS, HOUSE_STATUS_TEXT } from '@/common/house.js'

export default {
	props: { revision: Number, standalone: Boolean },
	data() {
		return {
			HOUSE_STATUS,
			filter: -1,
			options: [{ value: -1, name: '全部' }, ...[1, 0, 2, 3].map(value => ({ value, name: HOUSE_STATUS_TEXT[value] }))],
			houses: [],
			total: 0,
			pageNo: 1,
			pageSize: 10,
			requestId: 0,
			loading: false
		}
	},
	methods: {
		changeFilter(value) {
			this.filter = value;
			this.houses = [];
			this.load(true);
		},
		more(h) {
			const online = h.status === HOUSE_STATUS.ONLINE;
			uni.showActionSheet({
				itemList: online ? ['下架房源', '删除房源'] : ['删除房源'],
				success: ({ tapIndex }) => {
					if (online && tapIndex === 0) {
						uni.showModal({
							title: '确认下架房源？', content: h.title,
							success: ({ confirm }) => { if (confirm) this.onOffline(h); }
						});
					} else {
						this.onDelete(h);
					}
				}
			})
		},
		statusText(status) {
			return HOUSE_STATUS_TEXT[status] || '';
		},
		async load(reset) {
			if (this.loading && !reset) return;
			const requestId = ++this.requestId;
			const pageNo = reset ? 1 : this.pageNo + 1;
			this.loading = true;
			try {
				const page = await this.$http({
					url: `/house/mine?pageNo=${pageNo}&pageSize=${this.pageSize}` + (this.filter < 0 ? "" : "&status=" + this.filter),
					method: 'GET'
				});
				if (requestId !== this.requestId) return;
				this.pageNo = pageNo;
				this.total = page.total;
				this.houses = reset ? page.records : this.houses.concat(page.records);
			} finally {
				if (requestId === this.requestId) this.loading = false;
			}
		},
		loadMore() {
			if (!this.loading && !this.noMore) {
				this.load(false);
			}
		},
		onPublish() {
			uni.navigateTo({ url: '/pages/house/house-edit?from=list' })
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
				this.load(true);
				uni.showToast({ title: '已下架', icon: 'none' });
			})
		},
		onOnline(h) {
			this.$http({ url: '/house/online/' + h.id, method: 'PUT' }).then(() => {
				this.load(true);
				uni.showToast({ title: '已重新上架', icon: 'none' });
			})
		},
		onDelete(h) {
			this.$refs.modal.open({
				title: '确认删除',
				content: `确认删除房源'${h.title}'吗?`,
				success: () => {
					this.$http({ url: '/house/delete/' + h.id, method: 'DELETE' }).then(() => {
						this.load(true);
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
	watch: {
		revision: {
			immediate: true,
			handler() {
				this.load(true)
			}
		}
	}
}
</script>

<style scoped lang="scss">
.house-mine {
	background: $im-bg;
	.compact { padding: 16rpx 32rpx; }
	.content { flex: 1; overflow: hidden; }
	.house-wrap {
		background: #ffffff;
		padding: 16rpx;
		margin: 0 32rpx 24rpx;
		border-radius: 40rpx;
		box-shadow: 0 2rpx 10rpx rgba(0, 0, 0, 0.03);
	}
	.status {
		position: absolute;
		top: 16rpx;
		left: 16rpx;
		padding: 8rpx 20rpx;
		border-radius: 32rpx;
		font-size: 24rpx;
		font-weight: 600;
		background: rgba(255, 255, 255, 0.9);
		backdrop-filter: blur(12px);
		&.status-0 { color: $im-color-warning; }
		&.status-1 { color: $im-color-primary-ink; }
		&.status-2 { color: $im-color-danger; }
		&.status-3 { color: $im-text-color-light; }
	}
	.reject-reason { color: $im-color-danger; padding: 16rpx 8rpx 0; font-size: 26rpx; }
	.actions {
		display: flex;
		align-items: center;
		justify-content: flex-end;
		gap: 16rpx;
		border-top: 1rpx solid $im-border-light;
		margin-top: 20rpx;
		padding: 20rpx 4rpx 4rpx;
	}
	.more { margin-right: auto; padding: 0 22rpx; }
}
</style>
