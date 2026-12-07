<template>
	<view class="tab-page house">
		<nav-bar :add="isLandlord" @add="onPublish()">找房</nav-bar>
		<view class="search-bar">
			<area-picker class="area" allowAll :province="area.province" :city="area.city" :district="area.district"
				@change="onAreaChange">
				<view class="area-text">{{ areaText }} ▾</view>
			</area-picker>
			<uni-search-bar class="search-input" v-model="query.keyword" radius="100" cancelButton="none" placeholder="搜索标题或小区"
				@confirm="onSearch()" @clear="onSearch()"></uni-search-bar>
		</view>
		<view class="filter-bar">
			<picker class="filter-item" :range="rentTypeOptions" range-key="label" :value="rentTypeIdx"
				@change="onFilterChange('rentTypeIdx', $event)">
				<view class="filter-text" :class="{ active: rentTypeIdx > 0 }">{{ rentTypeIdx > 0 ? rentTypeOptions[rentTypeIdx].label : '方式' }} ▾</view>
			</picker>
			<picker class="filter-item" :range="roomsOptions" range-key="label" :value="roomsIdx"
				@change="onFilterChange('roomsIdx', $event)">
				<view class="filter-text" :class="{ active: roomsIdx > 0 }">{{ roomsIdx > 0 ? roomsOptions[roomsIdx].label : '户型' }} ▾</view>
			</picker>
			<picker class="filter-item" :range="priceOptions" range-key="label" :value="priceIdx"
				@change="onFilterChange('priceIdx', $event)">
				<view class="filter-text" :class="{ active: priceIdx > 0 }">{{ priceIdx > 0 ? priceOptions[priceIdx].label : '租金' }} ▾</view>
			</picker>
			<picker class="filter-item" :range="sortOptions" range-key="label" :value="sortIdx"
				@change="onSortChange($event)">
				<view class="filter-text" :class="{ active: sortIdx > 0 }">{{ sortOptions[sortIdx].label }} ▾</view>
			</picker>
			<view class="filter-map" @click="onOpenMap()">
				<uni-icons type="map" size="18" color="#587ff0"></uni-icons>
				<text class="filter-map-text">地图</text>
			</view>
		</view>
		<scroll-view class="house-list" scroll-y="true" refresher-enabled="true" :refresher-triggered="refreshing"
			@refresherrefresh="onRefresh()" @scrolltolower="loadMore()">
			<view v-for="h in houses" :key="h.id" class="house-wrap">
				<house-item :house="h" @click="onOpenHouse(h)"></house-item>
			</view>
			<no-data-tip v-if="!loading && houses.length == 0" tip="暂时没有符合条件的房源"></no-data-tip>
			<uni-load-more v-else :status="loadStatus"></uni-load-more>
		</scroll-view>
	</view>
</template>

<script>
import { userStore } from '@/store/stores.js'
import { RENT_TYPE, getLocation } from '@/common/house.js'

const SORT_NEARBY = 3;

export default {
	data() {
		return {
			query: {
				keyword: '',
				pageNo: 1,
				pageSize: 10
			},
			area: uni.getStorageSync('house_area') || { province: '', city: '', district: '' },
			houses: [],
			total: 0,
			loading: false,
			refreshing: false,
			rentTypeIdx: 0,
			roomsIdx: 0,
			priceIdx: 0,
			sortIdx: 0,
			rentTypeOptions: [
				{ label: '不限', value: null },
				{ label: '整租', value: RENT_TYPE.WHOLE },
				{ label: '合租', value: RENT_TYPE.SHARED }
			],
			roomsOptions: [
				{ label: '不限', value: null },
				{ label: '1室', value: 1 },
				{ label: '2室', value: 2 },
				{ label: '3室', value: 3 },
				{ label: '4室及以上', value: 4 }
			],
			priceOptions: [
				{ label: '不限', min: null, max: null },
				{ label: '1000以下', min: null, max: 1000 },
				{ label: '1000-2000', min: 1000, max: 2000 },
				{ label: '2000-3000', min: 2000, max: 3000 },
				{ label: '3000-5000', min: 3000, max: 5000 },
				{ label: '5000以上', min: 5000, max: null }
			],
			sortOptions: [
				{ label: '最新发布', value: 0 },
				{ label: '租金从低到高', value: 1 },
				{ label: '租金从高到低', value: 2 },
				{ label: '离我最近', value: SORT_NEARBY }
			],
			location: null
		}
	},
	methods: {
		onAreaChange(area) {
			this.area = area;
			uni.setStorageSync('house_area', area);
			this.onSearch();
		},
		onFilterChange(key, e) {
			this[key] = Number(e.detail.value);
			this.onSearch();
		},
		async onSortChange(e) {
			const idx = Number(e.detail.value);
			if (this.sortOptions[idx].value == SORT_NEARBY) {
				try {
					uni.showLoading({ title: '定位中' });
					this.location = await getLocation();
				} catch (err) {
					uni.showToast({ title: '定位失败,请检查定位权限', icon: 'none' });
					return;
				} finally {
					uni.hideLoading();
				}
			}
			this.sortIdx = idx;
			this.onSearch();
		},
		onOpenMap() {
			uni.navigateTo({ url: '/pages/house/house-map' })
		},
		onSearch() {
			this.loadHouses(true);
		},
		async onRefresh() {
			this.refreshing = true;
			try {
				await this.loadHouses(true);
			} finally {
				this.refreshing = false;
			}
		},
		loadMore() {
			if (this.loading || this.noMore) {
				return;
			}
			this.loadHouses(false);
		},
		async loadHouses(reset) {
			if (this.loading) {
				return;
			}
			const price = this.priceOptions[this.priceIdx];
			const data = {
				keyword: this.query.keyword,
				province: this.area.province,
				city: this.area.city,
				district: this.area.district,
				rentType: this.rentTypeOptions[this.rentTypeIdx].value,
				rooms: this.roomsOptions[this.roomsIdx].value,
				minPrice: price.min,
				maxPrice: price.max,
				sort: this.sortOptions[this.sortIdx].value,
				longitude: this.location ? this.location.longitude : null,
				latitude: this.location ? this.location.latitude : null,
				pageNo: reset ? 1 : this.query.pageNo + 1,
				pageSize: this.query.pageSize
			}
			this.loading = true;
			try {
				const page = await this.$http({
					url: '/house/search',
					method: 'POST',
					data: data
				});
				this.query.pageNo = data.pageNo;
				this.total = page.total;
				this.houses = reset ? page.records : this.houses.concat(page.records);
			} finally {
				this.loading = false;
			}
		},
		onOpenHouse(h) {
			uni.navigateTo({
				url: '/pages/house/house-detail?id=' + h.id
			})
		},
		onPublish() {
			uni.navigateTo({
				url: '/pages/house/house-edit'
			})
		}
	},
	computed: {
		areaText() {
			const a = this.area;
			return a.district || a.city || a.province || '全国';
		},
		isLandlord() {
			return !!userStore.userInfo.isLandlord;
		},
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
	onLoad() {
		this.loadHouses(true);
	}
}
</script>

<style scoped lang="scss">
.house {
	.search-bar {
		display: flex;
		align-items: center;
		background: white;

		.area {
			flex-shrink: 0;
			max-width: 200rpx;
			padding-left: 24rpx;
		}

		.area-text {
			font-size: $im-font-size-small;
			color: $im-text-color;
			white-space: nowrap;
			overflow: hidden;
			text-overflow: ellipsis;
		}

		.search-input {
			flex: 1;
		}
	}

	.filter-bar {
		display: flex;
		background: white;
		border-bottom: 1rpx solid $im-border;

		.filter-item {
			flex: 1;
		}

		.filter-map {
			display: flex;
			align-items: center;
			padding: 0 20rpx;

			.filter-map-text {
				font-size: $im-font-size-smaller;
				color: $im-color-primary;
			}
		}

		.filter-text {
			text-align: center;
			line-height: 80rpx;
			font-size: $im-font-size-smaller;
			color: $im-text-color-light;
			white-space: nowrap;
			overflow: hidden;
			text-overflow: ellipsis;

			&.active {
				color: $im-color-primary;
			}
		}
	}

	.house-list {
		flex: 1;
		overflow: hidden;

		.house-wrap {
			margin-bottom: 2rpx;
		}
	}
}
</style>
