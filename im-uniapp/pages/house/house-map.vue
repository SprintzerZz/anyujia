<template>
	<view class="page house-map">
		<nav-bar back>地图找房</nav-bar>
		<view class="map-wrap">
			<map id="houseMap" class="map" :latitude="center.latitude" :longitude="center.longitude" :scale="14"
				:markers="markers" show-location @regionchange="onRegionChange" @markertap="onMarkerTap"
				@tap="selected = null"></map>
			<view class="locate" @click="onLocate()">
				<uni-icons type="location-filled" size="22" color="#587ff0"></uni-icons>
			</view>
			<view v-if="tip" class="tip">{{ tip }}</view>
			<view v-if="selected" class="card" @click="onOpenHouse(selected)">
				<image class="cover" :src="selected.coverImage" mode="aspectFill"></image>
				<view class="info">
					<view class="title">{{ selected.title }}</view>
					<view class="desc">{{ rentTypeText(selected) }} · {{ selected.layout }} · {{ selected.area }}㎡</view>
					<view class="desc">{{ selected.community }}</view>
					<view class="price">{{ selected.price }}<text class="unit">元/月</text></view>
				</view>
			</view>
		</view>
	</view>
</template>

<script>
import { RENT_TYPE_TEXT, getLocation } from '@/common/house.js'

// 未获取到定位时的默认中心(北京天安门)
const DEFAULT_CENTER = { latitude: 39.908823, longitude: 116.39747 };
const MAX_SPAN = 2;

export default {
	data() {
		return {
			center: Object.assign({}, DEFAULT_CENTER),
			houses: [],
			selected: null,
			tip: '',
			mapCtx: null,
			timer: null,
			loadSeq: 0
		}
	},
	methods: {
		rentTypeText(h) {
			return RENT_TYPE_TEXT[h.rentType] || '';
		},
		async onLocate() {
			try {
				const loc = await getLocation();
				this.center = loc;
				this.mapCtx && this.mapCtx.moveToLocation({ latitude: loc.latitude, longitude: loc.longitude });
				this.scheduleLoad();
			} catch (e) {
				uni.showToast({ title: '定位失败,请检查定位权限', icon: 'none' });
			}
		},
		onRegionChange(e) {
			// 各端事件结构不同:H5/App 为 e.type,小程序为 e.detail.type
			const type = e.type == 'end' || (e.detail && e.detail.type == 'end');
			if (type) {
				this.scheduleLoad();
			}
		},
		scheduleLoad() {
			clearTimeout(this.timer);
			this.timer = setTimeout(() => this.loadInRegion(), 300);
		},
		loadInRegion() {
			if (!this.mapCtx) {
				return;
			}
			this.mapCtx.getRegion({
				success: (res) => {
					const sw = res.southwest;
					const ne = res.northeast;
					if (ne.longitude - sw.longitude > MAX_SPAN || ne.latitude - sw.latitude > MAX_SPAN) {
						this.tip = '地图范围过大,请放大地图查看房源';
						this.houses = [];
						return;
					}
					this.load({
						minLng: sw.longitude,
						maxLng: ne.longitude,
						minLat: sw.latitude,
						maxLat: ne.latitude
					});
				}
			})
		},
		async load(bounds) {
			const seq = ++this.loadSeq;
			const houses = await this.$http({
				url: '/house/map',
				method: 'POST',
				data: bounds
			});
			// 拖动过程中可能有多个请求,只保留最后一次的结果
			if (seq != this.loadSeq) {
				return;
			}
			this.houses = houses;
			this.tip = houses.length ? '' : '当前区域暂无房源';
			if (this.selected && !houses.find(h => h.id == this.selected.id)) {
				this.selected = null;
			}
		},
		onMarkerTap(e) {
			const id = e.detail ? e.detail.markerId : e.markerId;
			this.selected = this.houses.find(h => h.id == id) || null;
		},
		onOpenHouse(h) {
			uni.navigateTo({ url: '/pages/house/house-detail?id=' + h.id })
		}
	},
	computed: {
		markers() {
			return this.houses.map(h => ({
				id: h.id,
				latitude: Number(h.latitude),
				longitude: Number(h.longitude),
				iconPath: '/static/house/marker.png',
				width: 28,
				height: 28,
				callout: {
					content: h.price + '元',
					display: 'ALWAYS',
					fontSize: 12,
					color: '#ffffff',
					bgColor: '#587ff0',
					padding: 4,
					borderRadius: 4
				}
			}));
		}
	},
	onReady() {
		this.mapCtx = uni.createMapContext('houseMap', this);
		this.onLocate().finally(() => this.scheduleLoad());
	},
	onUnload() {
		clearTimeout(this.timer);
	}
}
</script>

<style scoped lang="scss">
.house-map {
	display: flex;
	flex-direction: column;

	.map-wrap {
		flex: 1;
		position: relative;

		.map {
			width: 100%;
			height: 100%;
		}

		.locate {
			position: absolute;
			right: 24rpx;
			bottom: 300rpx;
			width: 72rpx;
			height: 72rpx;
			display: flex;
			align-items: center;
			justify-content: center;
			border-radius: 50%;
			background: white;
			box-shadow: $im-box-shadow;
		}

		.tip {
			position: absolute;
			top: 24rpx;
			left: 50%;
			transform: translateX(-50%);
			padding: 8rpx 24rpx;
			border-radius: 30rpx;
			font-size: $im-font-size-smaller;
			color: white;
			background: rgba(0, 0, 0, 0.6);
			white-space: nowrap;
		}

		.card {
			position: absolute;
			left: 24rpx;
			right: 24rpx;
			bottom: 40rpx;
			display: flex;
			padding: 20rpx;
			border-radius: 16rpx;
			background: white;
			box-shadow: $im-box-shadow;

			.cover {
				width: 180rpx;
				height: 140rpx;
				border-radius: 12rpx;
				flex-shrink: 0;
			}

			.info {
				flex: 1;
				overflow: hidden;
				padding-left: 20rpx;

				.title {
					font-size: $im-font-size;
					font-weight: 600;
					white-space: nowrap;
					overflow: hidden;
					text-overflow: ellipsis;
				}

				.desc {
					margin-top: 6rpx;
					font-size: $im-font-size-smaller;
					color: $im-text-color-light;
					white-space: nowrap;
					overflow: hidden;
					text-overflow: ellipsis;
				}

				.price {
					margin-top: 6rpx;
					font-size: $im-font-size-large;
					font-weight: 600;
					color: $im-color-danger;

					.unit {
						font-size: $im-font-size-smaller-extra;
						margin-left: 4rpx;
					}
				}
			}
		}
	}
}
</style>
