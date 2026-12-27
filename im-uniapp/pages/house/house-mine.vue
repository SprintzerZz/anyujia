<template>
	<view class="page">
		<nav-bar back>我的房源</nav-bar>
		<owner-list standalone v-if="revision" :revision="revision"></owner-list>
	</view>
</template>
<script>
export default {
	data: () => ({ revision: 0 }),
	onShow() { this.revision++ }
}
</script>
