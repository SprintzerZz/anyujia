<template>
	<view v-if="featured" class="listing" @click="$emit('click')">
		<view class="photo" :class="{ managed }">
			<image class="image" :src="house.coverImage" mode="aspectFill" lazy-load></image>
			<slot name="tag"></slot>
			<view v-if="!managed && house.landlordId != myId" class="heart" @click.stop="toggle">
				<uni-icons :type="saved ? 'heart-filled' : 'heart'" :color="saved ? '#ff2d55' : '#1c1c1e'" size="22"></uni-icons>
			</view>
		</view>
		<view class="headline">
			<text class="name">{{ house.title }}</text>
			<view class="amount"><text>{{ house.price }}</text> 元/月</view>
		</view>
		<view class="meta">{{ layout }} · {{ house.area }}㎡ · {{ house.district }} {{ house.community }}</view>
		<view v-if="!managed" class="labels">
			<text>{{ rentTypeText }}</text>
			<text v-if="house.payType">{{ house.payType }}</text>
			<text v-if="house.floor">{{ house.floor }}</text>
			<text v-if="distanceText">距您{{ distanceText }}</text>
		</view>
	</view>
	<view v-else class="house-item" @click="$emit('click')">
		<image class="cover" :src="house.coverImage" mode="aspectFill" lazy-load="true"></image>
		<view class="info">
			<view class="title">{{ house.title }}</view>
			<view class="desc">{{ rentTypeText }} · {{ layout }} · {{ house.area }}㎡</view>
			<view class="desc">{{ house.district }} · {{ house.community }}<text v-if="distanceText" class="distance"> · 距您{{ distanceText }}</text></view>
			<view class="bottom">
				<view>
					<text class="price">{{ house.price }}</text>
					<text class="unit">元/月</text>
				</view>
				<slot name="tag"></slot>
			</view>
		</view>
	</view>
</template>

<script>
import { RENT_TYPE_TEXT, layoutText, formatDistance } from '@/common/house.js'

import { userStore, rentStore } from '@/store/stores.js'

export default {
	emits: ['click', 'removed'],
	data: () => ({ busy: false }),
	methods: {
		async toggle() {
			if (this.busy) return
			this.busy = true
			try {
				await rentStore.toggleFavorite(this.house.id, this.saved)
				if (this.collection) this.$emit('removed')
			} finally {
				this.busy = false
			}
		}
	},
	name: "house-item",
	props: {
		featured: Boolean,
		managed: Boolean,
		collection: Boolean,
		house: {
			type: Object,
			required: true
		}
	},
	computed: {
		myId() { return userStore.userInfo.id },
		saved() { return rentStore.favorites[this.house.id] ?? (this.collection || this.house.favorited) },
		rentTypeText() {
			return RENT_TYPE_TEXT[this.house.rentType] || '';
		},
		layout() {
			return layoutText(this.house);
		},
		distanceText() {
			return formatDistance(this.house.distance);
		}
	}
}
</script>

<style scoped lang="scss">
.listing {
	position: relative;
	.photo { position: relative; }
	.image { width: 100%; height: 352rpx; border-radius: 32rpx; background: $im-bg; display: block; }
	.managed .image { height: 296rpx; border-radius: 24rpx; }
	.heart {
		position: absolute;
		top: 20rpx;
		right: 20rpx;
		width: 80rpx;
		height: 80rpx;
		border-radius: 50%;
		background: rgba(255, 255, 255, 0.88);
		border: 1rpx solid rgba(255, 255, 255, 0.65);
		box-shadow: 0 4rpx 14rpx rgba(0, 0, 0, 0.08);
		backdrop-filter: blur(16px);
		display: flex;
		align-items: center;
		justify-content: center;
		transition: transform 0.16s cubic-bezier(0.22, 1, 0.36, 1);
		&:active { transform: scale(0.92); }
	}
	.headline { display: flex; align-items: baseline; gap: 16rpx; margin-top: 20rpx; }
	.name { flex: 1; font-size: 32rpx; font-weight: 600; color: $im-text-color; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
	.amount {
		font-size: 24rpx;
		color: $im-text-color-light;
		font-variant-numeric: tabular-nums;
		flex-shrink: 0;
		text { font-size: 38rpx; font-weight: 600; color: $im-text-color; }
	}
	.meta { margin-top: 8rpx; font-size: 26rpx; color: $im-text-color-light; font-variant-numeric: tabular-nums; }
	.labels { display: flex; gap: 12rpx; flex-wrap: wrap; margin-top: 16rpx; }
	.labels text {
		background: $im-bg;
		color: $im-text-color-light;
		padding: 8rpx 16rpx;
		border-radius: 12rpx;
		font-size: 24rpx;
		font-weight: 500;
	}
	.labels text:first-child { background: $im-color-primary-soft; color: $im-color-primary-ink; }
}
.house-item {
	display: flex;
	padding: 24rpx;
	background: white;

	&:active {
		background: $im-bg-active;
	}

	.cover {
		width: 220rpx;
		height: 170rpx;
		border-radius: 12rpx;
		flex-shrink: 0;
		background: $im-bg;
	}

	.info {
		flex: 1;
		overflow: hidden;
		padding-left: 24rpx;
		display: flex;
		flex-direction: column;
		justify-content: space-between;

		.title {
			font-size: $im-font-size;
			font-weight: 600;
			color: $im-text-color;
			white-space: nowrap;
			overflow: hidden;
			text-overflow: ellipsis;
		}

		.desc {
			font-size: $im-font-size-smaller;
			color: $im-text-color-light;
			white-space: nowrap;
			overflow: hidden;
			text-overflow: ellipsis;

			.distance {
				color: $im-color-primary;
			}
		}

		.bottom {
			display: flex;
			align-items: center;
			justify-content: space-between;

			.price {
				font-size: $im-font-size-larger;
				font-weight: 600;
				color: $im-color-danger;
			}

			.unit {
				font-size: $im-font-size-smaller-extra;
				color: $im-color-danger;
				margin-left: 4rpx;
			}
		}
	}
}
</style>
