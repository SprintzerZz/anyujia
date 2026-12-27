<template>
	<view class="rent-screen">
		<view v-if="revision && userStore.userInfo.id && userStore.landlordMode === ownerMode" class="rent-body">
			<owner-list v-if="ownerMode" :revision="revision" :key="userStore.userInfo.id"></owner-list>
			<view v-else class="rent-panel house">
				<view class="rent-heading">
					<text>找房</text>
					<area-picker class="area" allowAll :province="area.province" :city="area.city" :district="area.district"
						@change="onAreaChange">
						<view class="area-text">
							<text class="area-label">{{ areaText }}</text>
							<uni-icons type="bottom" size="12" color="#636366"></uni-icons>
						</view>
					</area-picker>
					<view class="rent-pill" @click="onOpenMap()"><uni-icons type="map" size="17" color="#0062cc"></uni-icons>地图找房</view>
				</view>
				<view class="search-bar">
					<uni-search-bar v-model="query.keyword" radius="100" cancelButton="none" bgColor="#f2f2f7"
						placeholder="搜索小区或房源" @confirm="onSearch()" @clear="onSearch()"></uni-search-bar>
				</view>
				<view class="filter-bar">
					<picker class="filter-item" :range="rentTypeOptions" range-key="label" :value="rentTypeIdx"
						@change="onFilterChange('rentTypeIdx', $event)">
						<view class="filter-text" :class="{ active: rentTypeIdx > 0 }">
							<text class="label">{{ rentTypeIdx > 0 ? rentTypeOptions[rentTypeIdx].label : '租房方式' }}</text>
							<uni-icons type="bottom" size="11" :color="rentTypeIdx > 0 ? '#007aff' : '#8e8e93'"></uni-icons>
						</view>
					</picker>
					<picker class="filter-item" :range="roomsOptions" range-key="label" :value="roomsIdx"
						@change="onFilterChange('roomsIdx', $event)">
						<view class="filter-text" :class="{ active: roomsIdx > 0 }">
							<text class="label">{{ roomsIdx > 0 ? roomsOptions[roomsIdx].label : '户型' }}</text>
							<uni-icons type="bottom" size="11" :color="roomsIdx > 0 ? '#007aff' : '#8e8e93'"></uni-icons>
						</view>
					</picker>
					<picker class="filter-item" :range="priceOptions" range-key="label" :value="priceIdx"
						@change="onFilterChange('priceIdx', $event)">
						<view class="filter-text" :class="{ active: priceIdx > 0 }">
							<text class="label">{{ priceIdx > 0 ? priceOptions[priceIdx].label : '租金' }}</text>
							<uni-icons type="bottom" size="11" :color="priceIdx > 0 ? '#007aff' : '#8e8e93'"></uni-icons>
						</view>
					</picker>
					<picker class="filter-item" :range="sortOptions" range-key="label" :value="sortIdx"
						@change="onSortChange($event)">
						<view class="filter-text" :class="{ active: sortIdx > 0 }">
							<text class="label">{{ sortOptions[sortIdx].label }}</text>
							<uni-icons type="bottom" size="11" :color="sortIdx > 0 ? '#007aff' : '#8e8e93'"></uni-icons>
						</view>
					</picker>
				</view>
				<scroll-view class="house-list" scroll-y="true" refresher-enabled="true" :refresher-triggered="refreshing"
					@refresherrefresh="onRefresh()" @scrolltolower="loadMore()">
					<view v-for="h in houses" :key="h.id" class="house-wrap">
						<house-item featured :house="h" @click="onOpenHouse(h)"></house-item>
					</view>
					<no-data-tip v-if="!loading && houses.length == 0" tip="暂时没有符合条件的房源"></no-data-tip>
					<uni-load-more v-else :status="loadStatus"></uni-load-more>
				</scroll-view>
			</view>
		</view>
		<rent-tabs :active="0"></rent-tabs>
	</view>
</template>

<script>
import rentTab from '@/common/rentTab.js'
import { RENT_TYPE, getLocation } from '@/common/house.js'

const SORT_NEARBY = 3;

export default {
	mixins: [rentTab],
	data() {
		return {
			query: {
				keyword: '',
				pageNo: 1,
				pageSize: 10
			},
			area: uni.getStorageSync('house_area') || { province: '', city: '', district: '' },
			requestId: 0,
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
			if (this.loading && !reset) return;
			const requestId = ++this.requestId;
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
				if (requestId !== this.requestId) return;
				this.query.pageNo = data.pageNo;
				this.total = page.total;
				this.houses = reset ? page.records : this.houses.concat(page.records);
			} finally {
				if (requestId === this.requestId) this.loading = false;
			}
		},
		onOpenHouse(h) {
			uni.navigateTo({
				url: '/pages/house/house-detail?id=' + h.id
			})
		},
	},
	computed: {
		areaText() {
			const a = this.area;
			return a.district || a.city || a.province || '全国';
		},
		searchUser() {
			if (!this.revision || this.ownerMode || this.userStore.landlordMode) return null;
			return this.userStore.userInfo.id;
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
	watch: {
		searchUser: {
			immediate: true,
			handler(id) {
				this.loading = false;
				this.requestId++;
				this.houses = [];
				this.total = 0;
				if (id) this.loadHouses(true);
			}
		}
	}
}
</script>

<style scoped lang="scss">
.house {
	.area { flex: 1; margin: 0 24rpx; overflow: hidden; }
	.area-text {
		display: inline-flex;
		align-items: center;
		gap: 6rpx;
		max-width: 100%;
		font-size: 30rpx;
		font-weight: 500;
		color: $im-text-color;
	}
	.area-label { white-space: nowrap; text-overflow: ellipsis; overflow: hidden; }
	.search-bar { padding: 0 16rpx; }
	.filter-bar {
		display: flex;
		padding: 0 16rpx;
		background: #ffffff;
		border-bottom: 1rpx solid $im-border-light;

		.filter-item {
			flex: 1;
			min-width: 0;
		}

		.filter-text {
			display: flex;
			align-items: center;
			justify-content: center;
			gap: 6rpx;
			height: 80rpx;
			padding: 0 8rpx;
			font-size: $im-font-size-smaller;
			font-weight: 500;
			color: $im-text-color-light;

			.label {
				white-space: nowrap;
				overflow: hidden;
				text-overflow: ellipsis;
			}

			&.active {
				color: $im-color-primary;
				font-weight: 600;
			}
		}
	}

	.house-list {
		flex: 1;
		overflow: hidden;

		.house-wrap {
			margin: 24rpx 32rpx 40rpx;
		}
	}
}
</style>
