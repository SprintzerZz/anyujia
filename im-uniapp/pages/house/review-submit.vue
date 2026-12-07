<template>
	<view class="page review-submit">
		<nav-bar back>评价房源</nav-bar>
		<view class="form">
			<view class="house-title">{{ title }}</view>
			<view class="rating">
				<text v-for="i in 5" :key="i" class="star" :class="{ on: i <= rating }" @click="rating = i">★</text>
				<text class="rating-text">{{ RATING_TEXT[rating] }}</text>
			</view>
			<view class="tags">
				<text v-for="t in REVIEW_TAGS" :key="t" class="tag" :class="{ active: tags.includes(t) }"
					@click="onToggleTag(t)">{{ t }}</text>
			</view>
			<textarea class="content" v-model="content" maxlength="512" placeholder="说说你的租住体验,帮助更多租客(选填)"></textarea>
			<view class="count">{{ content.length }}/512</view>
		</view>
		<view class="actions">
			<button type="primary" :disabled="processing" @click="onSubmit()">提交评价</button>
		</view>
	</view>
</template>

<script>
import { REVIEW_TAGS } from '@/common/house.js'

export default {
	data() {
		return {
			REVIEW_TAGS,
			RATING_TEXT: ['', '很差', '较差', '一般', '满意', '非常满意'],
			contractId: null,
			title: '',
			rating: 5,
			tags: [],
			content: '',
			processing: false
		}
	},
	methods: {
		onToggleTag(t) {
			const idx = this.tags.indexOf(t);
			if (idx >= 0) {
				this.tags.splice(idx, 1);
			} else {
				this.tags.push(t);
			}
		},
		async onSubmit() {
			this.processing = true;
			try {
				await this.$http({
					url: '/review/submit',
					method: 'POST',
					data: {
						contractId: this.contractId,
						rating: this.rating,
						tags: this.tags.join(','),
						content: this.content.trim()
					}
				});
				uni.showToast({ title: '评价成功', icon: 'none' });
				setTimeout(() => uni.navigateBack(), 800);
			} finally {
				this.processing = false;
			}
		}
	},
	onLoad(options) {
		this.contractId = options.contractId;
		this.title = decodeURIComponent(options.title || '');
	}
}
</script>

<style scoped lang="scss">
.review-submit {
	.form {
		padding: 32rpx 40rpx;
		background: white;

		.house-title {
			font-size: $im-font-size;
			font-weight: 600;
		}

		.rating {
			display: flex;
			align-items: center;
			margin-top: 24rpx;

			.star {
				font-size: 56rpx;
				margin-right: 12rpx;
				color: $im-border-lighter;

				&.on {
					color: #ffb400;
				}
			}

			.rating-text {
				margin-left: 12rpx;
				font-size: $im-font-size-small;
				color: $im-text-color-light;
			}
		}

		.tags {
			display: flex;
			flex-wrap: wrap;
			margin-top: 24rpx;

			.tag {
				padding: 8rpx 20rpx;
				margin: 0 16rpx 16rpx 0;
				font-size: $im-font-size-smaller;
				border-radius: 30rpx;
				color: $im-text-color-light;
				background: $im-bg;

				&.active {
					color: white;
					background: $im-color-primary;
				}
			}
		}

		.content {
			width: 100%;
			height: 240rpx;
			margin-top: 12rpx;
			padding: 16rpx;
			box-sizing: border-box;
			font-size: $im-font-size-small;
			border-radius: 12rpx;
			background: $im-bg;
		}

		.count {
			text-align: right;
			font-size: $im-font-size-smaller-extra;
			color: $im-text-color-lighter;
		}
	}

	.actions {
		padding: 40rpx;
	}
}
</style>
