<template>
	<view v-if="house" class="rental">
		<view class="summary" @click="details">
			<image :src="house.coverImage" mode="aspectFill"></image>
			<view class="caption">
				<view class="name">{{ house.title }}</view>
				<text>{{ house.price }} 元/月 · {{ house.community }}</text>
			</view>
			<uni-icons type="right" size="16" color="#68686e"></uni-icons>
		</view>
		<view v-if="visit" class="visit">
			<text>{{ visitTime }} · {{ statusText }}</text>
			<visit-actions :item="visit" owner @changed="loadVisit"></visit-actions>
		</view>
		<view class="shortcuts">
			<template v-if="online">
				<view v-if="owner" class="rent-pill" @click="sign">发起签约</view>
				<view v-else class="rent-pill" @click="$refs.booking.open()">预约看房</view>
			</template>
			<view v-if="owner" class="rent-pill plain" @click="address">填写地址</view>
			<view v-else class="rent-pill plain" @click="$emit('insert','水电怎么算？')">水电怎么算？</view>
			<view class="rent-pill plain" @click="quick">快捷回复</view>
		</view>
		<rent-booking v-if="!owner" ref="booking" :house="house"></rent-booking>
	</view>
</template>
<script>
import { userStore } from '@/store/stores.js'
import { APPOINTMENT_STATUS_TEXT, HOUSE_STATUS, formatDateTime } from '@/common/house.js'
export default {
	props: { context: Object, peer: [Number, String], revision: Number },
	emits: ['insert'],
	data: () => ({ house: null, visit: null, requestId: 0 }),
	computed: {
		owner() { return this.house.landlordId == userStore.userInfo.id },
		online() { return this.house.status === HOUSE_STATUS.ONLINE },
		statusText() { return APPOINTMENT_STATUS_TEXT[this.visit.status] },
		visitTime() { return formatDateTime(this.visit.appointTime).slice(5) }
	},
	watch: {
		revision: { immediate: true, handler: 'refresh' }
	},
	methods: {
		async refresh() {
			const id = this.context.houseId
			if (!/^\d+$/.test(id)) return
			const requestId = ++this.requestId
			try {
				const h = await this.$http({ url: '/house/chat/' + id })
				if (requestId !== this.requestId) return
				if (!h || (h.landlordId != this.peer && h.landlordId != userStore.userInfo.id)) {
					this.house = null
					return
				}
				this.house = h
				await this.loadVisit()
			} catch {
				if (requestId === this.requestId) this.house = null
			}
		},
		async loadVisit() {
			const id = this.context.appointmentId
			if (!this.owner || !/^\d+$/.test(id)) return
			const page = await this.$http({ url: '/appointment/landlord/list?appointmentId=' + id })
			if (!this.house || this.context.appointmentId != id) return
			this.visit = page.records.find(a => a.id == id && a.tenantId == this.peer && a.houseId == this.house.id)
		},
		details() { uni.navigateTo({ url: '/pages/house/house-detail?id=' + this.house.id }) },
		sign() {
			uni.navigateTo({ url: `/pages/house/contract-create?houseId=${this.house.id}&tenantId=${this.peer}` })
		},
		address() {
			const h = this.house
			this.$emit('insert', [h.city, h.district, h.community, h.address].filter(Boolean).join(' '))
		},
		quick() {
			const itemList = this.owner ? ['可以，欢迎过来看房。','到小区门口联系我就好。','我们再约个时间吧。'] :
				['您好，这套房还在租吗？','方便什么时候看房？','可否短租？']
			uni.showActionSheet({ itemList, success: ({ tapIndex }) => this.$emit('insert', itemList[tapIndex]) })
		}
	}
}
</script>
<style scoped lang="scss">
.rental {
	padding: 16rpx 24rpx 12rpx;
	background: #ffffff;
	border-top: 1rpx solid $im-border-light;
}
.summary, .visit, .shortcuts { display: flex; align-items: center; gap: 16rpx; }
.summary {
	background: $im-bg;
	padding: 12rpx 16rpx 12rpx 12rpx;
	border-radius: 24rpx;
	image { width: 104rpx; height: 76rpx; border-radius: 12rpx; flex-shrink: 0; }
	.caption {
		flex: 1;
		min-width: 0;
		font-size: 24rpx;
		color: $im-text-color-light;
		font-variant-numeric: tabular-nums;
	}
	.name {
		font-weight: 600;
		font-size: 28rpx;
		color: $im-text-color;
		overflow: hidden;
		white-space: nowrap;
		text-overflow: ellipsis;
		margin-bottom: 4rpx;
	}
}
.visit {
	justify-content: space-between;
	font-size: 24rpx;
	color: $im-text-color-light;
	font-variant-numeric: tabular-nums;
	margin: 12rpx 0 4rpx;
}
.shortcuts { margin-top: 12rpx; gap: 12rpx; }
.shortcuts .rent-pill { padding: 0 20rpx; min-height: 64rpx; font-size: 24rpx; }
</style>
