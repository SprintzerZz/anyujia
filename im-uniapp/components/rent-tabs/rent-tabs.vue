<template>
	<view class="dock-wrap">
		<view class="dock">
			<view v-for="(tab,i) in tabs" :key="tab.path" class="tab" :class="{ selected: active === i }"
				@click="open(tab.path, i)">
				<uni-icons :type="tab.icon" :size="22" :color="active === i ? '#0062cc' : '#636366'"></uni-icons>
				<text class="label">{{ tab.label }}</text>
				<text v-if="tab.count" class="badge">{{ tab.count > 99 ? '99+' : tab.count }}</text>
			</view>
		</view>
	</view>
</template>
<script>
import { chatStore, userStore, rentStore } from '@/store/stores.js'
export default {
	props: { active: Number },
	computed: {
		tabs() {
			const owner = userStore.landlordMode
			const unread = chatStore.conversations.reduce((n,c) => n + (c.isDnd ? 0 : Number(c.unreadCount || 0)), 0)
			return [
				{ path: 'house/house', label: owner ? '房源' : '找房', icon: this.active === 0 ? 'home-filled' : 'home' },
				{ path: 'house/library', label: owner ? '预约' : '收藏', icon: owner ? 'calendar' : (this.active === 1 ? 'heart-filled' : 'heart'), count: owner && rentStore.pendingCount },
				{ path: 'chat/chat', label: '消息', icon: this.active === 2 ? 'chatbubble-filled' : 'chatbubble', count: unread },
				{ path: 'mine/mine', label: '我的', icon: this.active === 3 ? 'person-filled' : 'person', count: rentStore.unreadNotifyCount }
			]
		}
	},
	methods: {
		open(path, i) {
			if (i !== this.active) uni.switchTab({ url: '/pages/' + path })
		}
	}
}
</script>
<style scoped lang="scss">
.dock-wrap {
	padding: 8rpx 32rpx calc(20rpx + env(safe-area-inset-bottom));
	background: transparent;
}
.dock {
	display: flex;
	padding: 8rpx;
	border-radius: 64rpx;
	background: rgba(255, 255, 255, 0.9);
	border: 1rpx solid rgba(60, 60, 67, 0.08);
	box-shadow: 0 12rpx 32rpx rgba(0, 0, 0, 0.08), 0 2rpx 6rpx rgba(0, 0, 0, 0.04);
	backdrop-filter: blur(24px) saturate(180%);
}
.tab {
	flex: 1;
	display: flex;
	position: relative;
	flex-direction: column;
	align-items: center;
	justify-content: center;
	gap: 4rpx;
	min-height: 96rpx;
	font-size: 22rpx;
	font-weight: 500;
	border-radius: 56rpx;
	color: $im-text-color-light;
	transition: background-color 0.16s ease, color 0.16s ease, transform 0.16s cubic-bezier(0.22, 1, 0.36, 1);
	&:active { transform: scale(0.96); }
}
.selected {
	background: $im-color-primary-soft;
	color: $im-color-primary-ink;
	font-weight: 600;
}
.badge {
	position: absolute;
	top: 8rpx;
	left: 54%;
	min-width: 32rpx;
	height: 32rpx;
	padding: 0 8rpx;
	box-sizing: border-box;
	border-radius: 32rpx;
	color: #ffffff;
	background: $im-color-danger;
	box-shadow: 0 0 0 3rpx #ffffff;
	text-align: center;
	line-height: 32rpx;
	font-size: 20rpx;
	font-weight: 600;
	font-variant-numeric: tabular-nums;
}
</style>
