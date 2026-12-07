<template>
	<view class="page house-detail">
		<nav-bar back>房源详情</nav-bar>
		<scroll-view v-if="house.id" class="content" scroll-y="true">
			<swiper v-if="house.images && house.images.length" class="swiper" indicator-dots circular>
				<swiper-item v-for="(img, idx) in house.images" :key="idx">
					<image class="swiper-image" :src="img.url" mode="aspectFill" @click="onPreview(idx)"></image>
				</swiper-item>
			</swiper>
			<view class="section">
				<view class="price-line">
					<text class="price">{{ house.price }}</text>
					<text class="unit">元/月</text>
					<text v-if="house.payType" class="pay-type">{{ house.payType }}</text>
				</view>
				<view class="title">{{ house.title }}</view>
				<view v-if="house.status != HOUSE_STATUS.ONLINE" class="status-tip">
					{{ statusText }}<text v-if="house.rejectReason">：{{ house.rejectReason }}</text>
				</view>
			</view>
			<view class="section grid">
				<view class="grid-item">
					<view class="value">{{ rentTypeText }}</view>
					<view class="label">出租方式</view>
				</view>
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
				<view class="grid-item">
					<view class="value">{{ house.viewCount }}</view>
					<view class="label">浏览</view>
				</view>
			</view>
			<view class="section">
				<view class="section-head">
					<view class="section-title">位置</view>
					<text v-if="house.longitude && house.latitude" class="link" @click="onOpenLocation()">查看地图 ></text>
				</view>
				<view class="text">{{ house.city }} {{ house.district }} {{ house.community }}</view>
				<view v-if="house.address" class="text light">{{ house.address }}</view>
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
				<view v-else class="text light">暂无评价,签约入住后的租客可评价</view>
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
			<view class="section landlord">
				<head-image :id="house.landlordId" :name="house.landlordNickName" :url="house.landlordHeadImage"
					:size="80"></head-image>
				<view class="landlord-info">
					<view class="name">{{ house.landlordNickName }}</view>
					<view class="text light">认证房东<text v-if="house.landlordReviewCount"> · 综合评分 {{ ratingText(house.landlordRatingAvg) }}({{ house.landlordReviewCount }}条)</text></view>
				</view>
			</view>
		</scroll-view>
		<view v-if="house.id" class="footer">
			<button v-if="isOwner" class="footer-btn" type="primary" @click="onEdit()">编辑房源</button>
			<template v-else>
				<view class="footer-icon" @click="onToggleFavorite()">
					<uni-icons :type="house.favorited ? 'star-filled' : 'star'" size="22"
						:color="house.favorited ? '#f5a623' : '#666'"></uni-icons>
					<text class="footer-icon-text">{{ house.favorited ? '已收藏' : '收藏' }}</text>
				</view>
				<view class="footer-icon" @click="onReport()">
					<uni-icons type="flag" size="22" color="#666"></uni-icons>
					<text class="footer-icon-text">举报</text>
				</view>
				<button class="footer-btn plain" :disabled="!isOnline || contacting" @click="onContact()">联系房东</button>
				<button class="footer-btn" type="primary" :disabled="!isOnline" @click="onOpenAppoint()">预约看房</button>
			</template>
		</view>
		<uni-popup ref="appointPopup" type="bottom" background-color="#fff">
			<view class="appoint-popup">
				<view class="popup-title">预约看房</view>
				<view class="popup-item">
					<view class="label">看房时间</view>
					<uni-datetime-picker class="value" type="datetime" v-model="appoint.appointTime" return-type="timestamp"
						:start="appointStart" :end="appointEnd" :hide-second="true" placeholder="请选择看房时间"></uni-datetime-picker>
				</view>
				<view class="popup-item">
					<view class="label">联系电话</view>
					<input class="value input" type="number" maxlength="20" v-model="appoint.phone" placeholder="方便房东联系您" />
				</view>
				<view class="popup-item">
					<view class="label">备注</view>
					<input class="value input" maxlength="255" v-model="appoint.remark" placeholder="选填,如:可提前联系" />
				</view>
				<button class="popup-btn" type="primary" :disabled="appointing" @click="onSubmitAppoint()">提交预约</button>
			</view>
		</uni-popup>
	</view>
</template>

<script>
import { chatStore, friendStore, userStore } from '@/store/stores.js'
import { RENT_TYPE_TEXT, HOUSE_STATUS, HOUSE_STATUS_TEXT, layoutText } from '@/common/house.js'

export default {
	data() {
		return {
			HOUSE_STATUS,
			houseId: null,
			house: {},
			contacting: false,
			favoriting: false,
			appointing: false,
			appointStart: 0,
			appointEnd: 0,
			appoint: {
				appointTime: '',
				phone: '',
				remark: ''
			}
		}
	},
	methods: {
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
				await this.$http({
					url: '/house/favorite/' + this.house.id,
					method: favorited ? 'DELETE' : 'POST'
				});
				this.house.favorited = !favorited;
				uni.showToast({ title: favorited ? '已取消收藏' : '收藏成功', icon: 'none' });
			} finally {
				this.favoriting = false;
			}
		},
		onReport() {
			uni.navigateTo({
				url: '/pages/house/house-report?houseId=' + this.house.id
			})
		},
		onOpenAppoint() {
			const now = Date.now();
			this.appointStart = now;
			this.appointEnd = now + 30 * 24 * 3600 * 1000;
			this.$refs.appointPopup.open();
		},
		async onSubmitAppoint() {
			const a = this.appoint;
			const time = Number(a.appointTime);
			if (!time) {
				uni.showToast({ title: '请选择看房时间', icon: 'none' });
				return;
			}
			if (time <= Date.now()) {
				uni.showToast({ title: '看房时间需晚于当前时间', icon: 'none' });
				return;
			}
			if (!/^1\d{10}$/.test(a.phone)) {
				uni.showToast({ title: '请输入正确的手机号', icon: 'none' });
				return;
			}
			this.appointing = true;
			try {
				await this.$http({
					url: '/appointment/create',
					method: 'POST',
					data: {
						houseId: this.house.id,
						appointTime: time,
						phone: a.phone,
						remark: a.remark
					}
				});
				// 房东会被自动加为好友,刷新好友列表以便聊天页能显示
				friendStore.loadFriend().catch((e) => console.log(e));
				this.$refs.appointPopup.close();
				this.appoint.appointTime = '';
				this.appoint.remark = '';
				uni.showModal({
					title: '预约已提交',
					content: '房东确认后会通知您,可在"我的-看房预约"中查看',
					showCancel: false
				});
			} finally {
				this.appointing = false;
			}
		},
		onEdit() {
			uni.navigateTo({
				url: '/pages/house/house-edit?id=' + this.house.id
			})
		},
		async onContact() {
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
					url: '/pages/chat/chat-box?convKey=' + convKey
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

	.swiper {
		height: 480rpx;

		.swiper-image {
			width: 100%;
			height: 100%;
		}
	}

	.section {
		background: white;
		padding: 24rpx 32rpx;
		margin-bottom: 16rpx;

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

		.price {
			font-size: 48rpx;
			font-weight: 600;
			color: $im-color-danger;
		}

		.unit {
			font-size: $im-font-size-smaller;
			color: $im-color-danger;
			margin-left: 6rpx;
		}

		.pay-type {
			margin-left: 20rpx;
			font-size: $im-font-size-smaller;
			color: $im-text-color-light;
		}
	}

	.title {
		margin-top: 12rpx;
		font-size: $im-font-size-larger;
		font-weight: 600;
		line-height: 1.4;
	}

	.status-tip {
		margin-top: 12rpx;
		font-size: $im-font-size-smaller;
		color: $im-color-warning;
	}

	.grid {
		display: flex;
		flex-wrap: wrap;

		.grid-item {
			width: 33.33%;
			text-align: center;
			padding: 12rpx 0;

			.value {
				font-size: $im-font-size;
				font-weight: 600;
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
			padding: 6rpx 20rpx;
			border-radius: 8rpx;
			font-size: $im-font-size-smaller;
			color: $im-color-primary;
			background: $im-color-primary-light-9;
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
			}
		}
	}

	.footer {
		display: flex;
		align-items: center;
		gap: 16rpx;
		background: white;
		padding: 16rpx 32rpx;
		box-shadow: $im-box-shadow-lighter;

		.footer-icon {
			display: flex;
			flex-direction: column;
			align-items: center;
			width: 80rpx;

			.footer-icon-text {
				font-size: $im-font-size-smaller-extra;
				color: $im-text-color-light;
			}
		}

		.footer-btn {
			flex: 1;
			margin: 0;
			font-size: $im-font-size-small;

			&.plain {
				color: $im-color-primary;
				background: $im-color-primary-light-9;
			}
		}
	}

	.appoint-popup {
		padding: 32rpx 40rpx;
		padding-bottom: calc(32rpx + env(safe-area-inset-bottom));

		.popup-title {
			text-align: center;
			font-size: $im-font-size-large;
			font-weight: 600;
			margin-bottom: 24rpx;
		}

		.popup-item {
			display: flex;
			align-items: center;
			min-height: 100rpx;
			border-bottom: 1rpx solid $im-border;

			.label {
				width: 160rpx;
				font-size: $im-font-size;
			}

			.value {
				flex: 1;
			}

			.input {
				font-size: $im-font-size-small;
			}
		}

		.popup-btn {
			margin-top: 40rpx;
		}
	}
}
</style>
