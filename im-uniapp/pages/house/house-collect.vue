<template>
	<view class="page">
		<nav-bar back>{{ history ? '浏览足迹' : '我的收藏' }}</nav-bar>
		<saved-list standalone v-if="revision" :revision="revision" :isHistory="history"></saved-list>
	</view>
</template>
<script>
export default {
	data: () => ({ revision: 0, history: false }),
	onLoad(options) { this.history = options.type === 'history' },
	onShow() { this.revision++ }
}
</script>
