<template>
	<view class="rent-panel house-collect">

		<view v-if="!isHistory && !standalone" class="rent-heading">我的收藏</view>
		<view v-if="isHistory && houses.length" class="toolbar">
			<text class="clear" @click="onClear()">清空足迹</text>
		</view>
		<scroll-view class="content" scroll-y="true" @scrolltolower="loadMore()">
			<view v-for="h in houses" :key="h.id" class="house-wrap">
				<house-item :featured="!isHistory" :collection="!isHistory" @removed="load(true)" :house="h" @click="onOpenHouse(h)"></house-item>
				<view v-if="h.status != HOUSE_STATUS.ONLINE" class="invalid">该房源已下架</view>
			</view>
			<no-data-tip v-if="!loading && houses.length == 0" :tip="isHistory ? '还没有浏览过房源' : '还没有收藏房源'"></no-data-tip>
			<uni-load-more v-else :status="loadStatus"></uni-load-more>
		</scroll-view>
	</view>
</template>

<script>
import { HOUSE_STATUS } from '@/common/house.js'

export default {
	props: { revision: Number, isHistory: Boolean, standalone: Boolean },
	data() {
		return {
			HOUSE_STATUS,
			houses: [],
			total: 0,
			pageNo: 1,
			pageSize: 10,
			requestId: 0,
			loading: false
		}
	},
	methods: {
		async load(reset) {
			if (this.loading && !reset) return;
			const requestId = ++this.requestId;
			const pageNo = reset ? 1 : this.pageNo + 1;
			const path = this.isHistory ? '/house/history/list' : '/house/favorite/list';
			this.loading = true;
			try {
				const page = await this.$http({
					url: `${path}?pageNo=${pageNo}&pageSize=${this.pageSize}`,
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
		onOpenHouse(h) {
			uni.navigateTo({ url: '/pages/house/house-detail?id=' + h.id })
		},
		onClear() {
			uni.showModal({
				title: '确认清空浏览足迹?',
				success: (res) => {
					if (!res.confirm) {
						return;
					}
					this.$http({ url: '/house/history/clear', method: 'DELETE' }).then(() => {
						this.houses = [];
						this.total = 0;
					})
				}
			})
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
.house-collect {
	display: flex;
	flex-direction: column;

	.toolbar {
		display: flex;
		justify-content: flex-end;
		padding: 16rpx 32rpx;
		background: white;

		.clear {
			font-size: $im-font-size-small;
			color: $im-color-danger;
		}
	}

	.content {
		flex: 1;
		overflow: hidden;
	}

	.house-wrap {
		margin: 16rpx 32rpx 40rpx;
		background: #ffffff;

		.invalid {
			padding: 8rpx 0 0;
			font-size: $im-font-size-smaller;
			color: $im-color-warning;
		}
	}
}
</style>
