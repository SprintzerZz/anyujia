<template>
	<view class="page house-reviews">
		<nav-bar back>租后评价</nav-bar>
		<scroll-view class="content" scroll-y="true" @scrolltolower="loadMore()">
			<view v-for="r in items" :key="r.id" class="item">
				<view class="head">
					<head-image :name="r.tenantNickName" :url="r.tenantHeadImage" :size="60"></head-image>
					<view class="user">
						<view class="name">{{ r.tenantNickName }}</view>
						<view class="stars">
							<text v-for="i in 5" :key="i" class="star" :class="{ on: i <= r.rating }">★</text>
						</view>
					</view>
					<text class="time">{{ formatDate(r.createdTime) }}</text>
				</view>
				<view v-if="r.tags" class="tags">
					<text v-for="t in r.tags.split(',')" :key="t" class="tag">{{ t }}</text>
				</view>
				<view v-if="r.content" class="text">{{ r.content }}</view>
			</view>
			<no-data-tip v-if="!loading && items.length == 0" tip="暂无评价"></no-data-tip>
			<uni-load-more v-else :status="loadStatus"></uni-load-more>
		</scroll-view>
	</view>
</template>

<script>
import { formatDate } from '@/common/house.js'

export default {
	data() {
		return {
			houseId: null,
			items: [],
			total: 0,
			pageNo: 1,
			pageSize: 10,
			loading: false
		}
	},
	methods: {
		formatDate,
		async load(reset) {
			if (this.loading) {
				return;
			}
			const pageNo = reset ? 1 : this.pageNo + 1;
			this.loading = true;
			try {
				const page = await this.$http({
					url: `/review/house/${this.houseId}?pageNo=${pageNo}&pageSize=${this.pageSize}`,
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
	onLoad(options) {
		this.houseId = options.houseId;
		this.load(true);
	}
}
</script>

<style scoped lang="scss">
.house-reviews {
	display: flex;
	flex-direction: column;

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

			.user {
				flex: 1;
				padding-left: 16rpx;

				.name {
					font-size: $im-font-size-small;
				}

				.star {
					font-size: $im-font-size-small;
					color: $im-border-lighter;

					&.on {
						color: #ffb400;
					}
				}
			}

			.time {
				font-size: $im-font-size-smaller-extra;
				color: $im-text-color-lighter;
			}
		}

		.tags {
			display: flex;
			flex-wrap: wrap;
			margin-top: 12rpx;

			.tag {
				padding: 4rpx 16rpx;
				margin: 0 12rpx 12rpx 0;
				font-size: $im-font-size-smaller-extra;
				border-radius: 20rpx;
				color: $im-color-primary;
				background: $im-bg;
			}
		}

		.text {
			font-size: $im-font-size-small;
			line-height: 1.6;
			word-break: break-all;
		}
	}
}
</style>
