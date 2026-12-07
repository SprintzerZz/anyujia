<template>
	<view class="house-item" @click="$emit('click')">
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

export default {
	name: "house-item",
	props: {
		house: {
			type: Object,
			required: true
		}
	},
	computed: {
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
