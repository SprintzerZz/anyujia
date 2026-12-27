<template>
	<view class="house-detail rent-screen">
		<view class="floating">
			<view class="glass" @click="back"><uni-icons type="back" size="23"></uni-icons></view>
			<template v-if="house.id && !isOwner">
				<view class="glass favorite" @click="onToggleFavorite">
					<uni-icons :type="house.favorited ? 'heart-filled' : 'heart'" size="22" :color="house.favorited ? '#ff2d55' : '#1c1c1e'"></uni-icons>
				</view>
				<view class="glass" @click="more"><uni-icons type="more-filled" size="22"></uni-icons></view>
			</template>
		</view>
		<scroll-view v-if="house.id" class="content" scroll-y="true">
			<view v-if="house.images && house.images.length" class="hero">
				<swiper class="swiper" :indicator-dots="house.images.length > 1" indicator-color="rgba(255,255,255,0.45)"
					indicator-active-color="#ffffff" circular @change="slideIdx = $event.detail.current">
					<swiper-item v-for="(img, idx) in house.images" :key="idx">
						<image class="swiper-image" :src="img.url" mode="aspectFill" @click="onPreview(idx)"></image>
					</swiper-item>
				</swiper>
				<view v-if="house.images.length > 1" class="photo-count">{{ slideIdx + 1 }} / {{ house.images.length }}</view>
			</view>
			<view v-else class="placeholder"></view>
			<view class="section introduction">
				<view class="price-line">
					<text class="price">{{ house.price }}</text>
					<text class="unit">元/月</text>
					<text v-if="house.payType" class="pay-type">{{ house.payType }}</text>
				</view>
				<view class="title">{{ rentTypeText }} · {{ house.title }}</view>
				<view class="location" @click="onOpenLocation">
					<uni-icons type="location" color="#68686e" size="17"></uni-icons>
					<text>{{ house.city }} · {{ house.district }} · {{ house.community }} {{ house.address }}</text>
					<uni-icons v-if="house.longitude && house.latitude" type="right" color="#68686e" size="15"></uni-icons>
				</view>
				<view v-if="house.status != HOUSE_STATUS.ONLINE" class="status-tip">
					{{ statusText }}<text v-if="house.rejectReason">：{{ house.rejectReason }}</text>
				</view>
			</view>
			<view class="section grid">
				<view class="grid-item">
					<view class="value">{{ layout }}</view>
					<view class="label">户型</view>
				</view>
				<view class="grid-item">
					<view class="value">{{ house.area }}㎡</view>
					<view class="label">面积</view>
				</view>
				<view class="grid-item">
					<view class="value">{{ house.floor || '-' }}</view>
					<view class="label">楼层</view>
				</view>
				<view class="grid-item">
					<view class="value">{{ house.orientation || '-' }}</view>
					<view class="label">朝向</view>
				</view>
			</view>
			<view class="section landlord">
				<head-image :id="house.landlordId" :name="house.landlordNickName" :url="house.landlordHeadImage"
					:size="80"></head-image>
				<view class="landlord-info">
					<view class="name">{{ house.landlordNickName }}</view>
					<view class="text light">认证房东<text v-if="house.landlordReviewCount"> · 综合评分 {{ ratingText(house.landlordRatingAvg) }}({{ house.landlordReviewCount }}条)</text></view>
				</view>
			</view>
			<view v-if="facilities.length" class="section">
				<view class="section-title">配套设施</view>
				<view class="tags">
					<text v-for="f in facilities" :key="f" class="tag">{{ f }}</text>
				</view>
			</view>
			<view v-if="house.description" class="section">
				<view class="section-title">房源描述</view>
				<view class="text description">{{ house.description }}</view>
			</view>
			<view class="section" @click="onOpenReviews()">
				<view class="section-head">
					<view class="section-title">租后评价({{ house.reviewCount || 0 }})</view>
					<text class="link">查看全部 ></text>
				</view>
				<view v-if="house.reviewCount" class="rating">
					<text v-for="i in 5" :key="i" class="star" :class="{ on: i <= Math.round(house.ratingAvg) }">★</text>
					<text class="rating-value">{{ ratingText(house.ratingAvg) }}</text>
				</view>
				<view v-else class="text light">暂无评价，签约入住后的租客可评价</view>
			</view>
			<view class="section views">浏览 {{ house.viewCount }} 次</view>
		</scroll-view>
		<view v-if="house.id" class="footer">
			<button v-if="isOwner" class="footer-btn" type="primary" @click="onEdit()">编辑房源</button>
			<template v-else>
				<button class="footer-btn plain" :disabled="!isOnline || contacting" @click="onContact()"><uni-icons type="chatbubble" color="#0063d1" size="19"></uni-icons>联系房东</button>
				<button class="footer-btn" type="primary" :disabled="!isOnline" @click="$refs.booking.open()"><uni-icons type="calendar" color="#fff" size="19"></uni-icons>预约看房</button>
			</template>
		</view>
		<rent-booking ref="booking" :house="house"></rent-booking>
	</view>
</template>

<script>
import { chatStore, friendStore, userStore, rentStore } from '@/store/stores.js'
import { RENT_TYPE_TEXT, HOUSE_STATUS, HOUSE_STATUS_TEXT, layoutText } from '@/common/house.js'

export default {
	data() {
		return {
			HOUSE_STATUS,
			houseId: null,
			house: {},
			slideIdx: 0,
			contacting: false,
			favoriting: false,
		}
	},
	methods: {
		back() {
			if (getCurrentPages().length > 1) uni.navigateBack();
			else uni.switchTab({ url: '/pages/house/house' });
		},
		more() {
			uni.showActionSheet({ itemList: ['举报房源'], success: () => this.onReport() })
		},
		loadHouse() {
			this.$http({
				url: '/house/find/' + this.houseId,
				method: 'GET'
			}).then((house) => {
				this.house = house;
			})
		},
		ratingText(v) {
			return v ? Number(v).toFixed(1) : '-';
		},
		onOpenLocation() {
			const h = this.house;
			if (h.longitude == null || h.latitude == null) return;
			uni.openLocation({
				longitude: Number(h.longitude),
				latitude: Number(h.latitude),
				name: h.community,
				address: [h.city, h.district, h.address].filter(s => s).join(' ')
			})
		},
		onOpenReviews() {
			uni.navigateTo({ url: '/pages/house/house-reviews?houseId=' + this.house.id })
		},
		onPreview(idx) {
			uni.previewImage({
				current: idx,
				urls: this.house.images.map(i => i.url)
			})
		},
		async onToggleFavorite() {
			if (this.favoriting) {
				return;
			}
			const favorited = this.house.favorited;
			this.favoriting = true;
			try {
				await rentStore.toggleFavorite(this.house.id, favorited);
				this.house.favorited = !favorited;
			} finally {
				this.favoriting = false;
			}
		},
		onReport() {
			uni.navigateTo({
				url: '/pages/house/house-report?houseId=' + this.house.id
			})
		},
		onEdit() {
			uni.navigateTo({
				url: '/pages/house/house-edit?id=' + this.house.id
			})
		},
		async onContact() {
			if (this.contacting || !this.isOnline) return;
			this.contacting = true;
			try {
				const data = await this.$http({
					url: '/house/contact/' + this.house.id,
					method: 'POST'
				});
				const landlord = data.landlord;
				await friendStore.addFriend({
					id: landlord.id,
					nickName: landlord.nickName,
					headImage: landlord.headImage,
					isDnd: landlord.isDnd,
					isTop: landlord.isTop,
					deleted: false,
					version: landlord.version
				});
				const convKey = this.$db.buildConversationKey(this.$enums.CONVERSATION_TYPE.PRIVATE, landlord.id);
				await chatStore.openChat({
					type: this.$enums.CONVERSATION_TYPE.PRIVATE,
					targetId: landlord.id,
					showName: landlord.nickName,
					headImage: landlord.headImage,
					isDnd: landlord.isDnd,
					isTop: landlord.isTop
				});
				// 服务端只把卡片推给自己的其他终端,当前终端需要自己插入
				if (data.cardMessage) {
					const m = data.cardMessage;
					m.selfSend = true;
					await chatStore.insertMessage(convKey, m);
				}
				await chatStore.moveTop(convKey);
				uni.navigateTo({
					url: '/pages/chat/chat-box?convKey=' + convKey + '&houseId=' + this.house.id
				})
			} finally {
				this.contacting = false;
			}
		}
	},
	computed: {
		isOnline() {
			return this.house.status == HOUSE_STATUS.ONLINE;
		},
		isOwner() {
			return this.house.landlordId == userStore.userInfo.id;
		},
		rentTypeText() {
			return RENT_TYPE_TEXT[this.house.rentType] || '';
		},
		statusText() {
			return HOUSE_STATUS_TEXT[this.house.status] || '';
		},
		layout() {
			return layoutText(this.house);
		},
		facilities() {
			return this.house.facilities ? this.house.facilities.split(',').filter(f => f) : [];
		}
	},
	onLoad(options) {
		this.houseId = options.id;
	},
	onShow() {
		// 从编辑页返回时刷新
		this.loadHouse();
	}
}
</script>

<style scoped lang="scss">
.house-detail {
	display: flex;
	flex-direction: column;

	.content {
		flex: 1;
		overflow: hidden;
	}

	.floating {
		position: absolute;
		top: calc(24rpx + var(--status-bar-height));
		left: 32rpx;
		right: 32rpx;
		display: flex;
		gap: 16rpx;
		z-index: 3;
		pointer-events: none;
	}
	.glass {
		pointer-events: auto;
		display: flex;
		justify-content: center;
		align-items: center;
		height: 80rpx;
		width: 80rpx;
		border-radius: 50%;
		background: rgba(255, 255, 255, 0.86);
		border: 1rpx solid rgba(255, 255, 255, 0.6);
		backdrop-filter: blur(18px);
		box-shadow: 0 4rpx 16rpx rgba(0, 0, 0, 0.1);
		transition: transform 0.16s cubic-bezier(0.22, 1, 0.36, 1);
		&:active { transform: scale(0.94); }
	}
	.favorite { margin-left: auto; }
	.placeholder { height: 180rpx; background: $im-bg; }
	.hero {
		position: relative;
		.photo-count {
			position: absolute;
			right: 32rpx;
			bottom: 56rpx;
			padding: 6rpx 18rpx;
			border-radius: 32rpx;
			background: rgba(28, 28, 30, 0.56);
			backdrop-filter: blur(12px);
			color: #ffffff;
			font-size: 22rpx;
			font-weight: 500;
			font-variant-numeric: tabular-nums;
			z-index: 2;
		}
	}
	.introduction { margin-top: -36rpx; position: relative; border-radius: 40rpx 40rpx 0 0; padding-top: 32rpx; }
	.swiper {
		height: 592rpx;

		.swiper-image {
			width: 100%;
			height: 100%;
		}
	}

	.section {
		background: white;
		padding: 24rpx 32rpx;
		margin-bottom: 0;

		.section-title {
			font-size: $im-font-size;
			font-weight: 600;
			margin-bottom: 16rpx;
		}

		.section-head {
			display: flex;
			justify-content: space-between;
			align-items: baseline;

			.link {
				font-size: $im-font-size-smaller;
				color: $im-color-primary;
			}
		}

		.rating {
			display: flex;
			align-items: center;

			.star {
				font-size: $im-font-size-large;
				color: $im-border-lighter;

				&.on {
					color: #ffb400;
				}
			}

			.rating-value {
				margin-left: 12rpx;
				font-size: $im-font-size;
				font-weight: 600;
				color: #ffb400;
			}
		}

		.text {
			font-size: $im-font-size-small;
			line-height: 1.6;
			color: $im-text-color;

			&.light {
				color: $im-text-color-lighter;
			}

			&.description {
				white-space: pre-wrap;
				word-break: break-all;
			}
		}
	}

	.price-line {
		display: flex;
		align-items: baseline;
		font-variant-numeric: tabular-nums;

		.price {
			font-size: 56rpx;
			font-weight: 600;
			color: $im-text-color;
			letter-spacing: -0.02em;
		}

		.unit {
			font-size: $im-font-size-smaller;
			color: $im-text-color-light;
			margin-left: 8rpx;
		}

		.pay-type {
			margin-left: 20rpx;
			font-size: 24rpx;
			font-weight: 500;
			background: $im-color-primary-soft;
			color: $im-color-primary-ink;
			padding: 8rpx 16rpx;
			border-radius: 12rpx;
		}
	}

	.title {
		margin-top: 12rpx;
		font-size: 40rpx;
		font-weight: 600;
		line-height: 1.35;
		color: $im-text-color;
	}

	.status-tip {
		margin-top: 12rpx;
		font-size: $im-font-size-smaller;
		color: $im-color-warning;
	}

	.views, .location { color: $im-text-color-light; font-size: 26rpx; font-variant-numeric: tabular-nums; }
	.location { display: flex; gap: 8rpx; align-items: center; margin: 16rpx 0 8rpx; }
	.grid {
		padding: 20rpx 0;
		background: $im-bg;
		border-radius: 28rpx;
		margin: 8rpx 32rpx;
		display: flex;
		flex-wrap: wrap;
		font-variant-numeric: tabular-nums;

		.grid-item {
			width: 24%;
			text-align: center;
			padding: 8rpx 0;
			&:first-child { width: 28%; }

			.value {
				font-size: $im-font-size;
				font-weight: 600;
				color: $im-text-color;
			}

			.label {
				margin-top: 6rpx;
				font-size: $im-font-size-smaller-extra;
				color: $im-text-color-lighter;
			}
		}
	}

	.tags {
		display: flex;
		flex-wrap: wrap;
		gap: 16rpx;

		.tag {
			padding: 10rpx 20rpx;
			border-radius: 14rpx;
			font-size: $im-font-size-smaller;
			color: $im-text-color;
			background: $im-bg;
		}
	}

	.landlord {
		display: flex;
		align-items: center;

		.landlord-info {
			margin-left: 24rpx;

			.name {
				font-size: $im-font-size;
				font-weight: 600;
				color: $im-text-color;
			}
		}
	}

	.footer {
		display: flex;
		align-items: center;
		gap: 16rpx;
		background: rgba(255, 255, 255, 0.94);
		backdrop-filter: blur(20px);
		border-top: 1rpx solid $im-border-light;
		padding: 16rpx 32rpx calc(20rpx + env(safe-area-inset-bottom));

		.footer-btn {
			display: flex;
			align-items: center;
			justify-content: center;
			gap: 10rpx;
			padding: 0 16rpx;
			min-height: 96rpx;
			font-weight: 600;
			flex: 1;
			margin: 0;
			font-size: $im-font-size-small;

			&[disabled] { opacity: 0.45; }
			&.plain {
				background: $im-color-primary-soft;
				color: $im-color-primary-ink;
				border-radius: 100rpx;
				&::after { border: 0; }
			}
		}
	}


}
</style>
