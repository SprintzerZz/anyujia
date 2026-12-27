<template>
	<view class="page">
		<nav-bar back>看房预约</nav-bar>
		<visit-list v-if="revision" :revision="revision" :landlord="landlord" standalone></visit-list>
	</view>
</template>
<script>
import { userStore } from '@/store/stores.js'
export default {
	data: () => ({ revision: 0, landlord: false }),
	onLoad(options) { this.landlord = options.role === 'landlord' && !!userStore.userInfo.isLandlord },
	onShow() { this.revision++ }
}
</script>
