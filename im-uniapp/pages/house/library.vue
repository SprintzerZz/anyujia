<template>
	<view class="rent-screen">
		<view class="rent-body" v-if="revision && userStore.userInfo.id && userStore.landlordMode === ownerMode">
			<visit-list v-if="ownerMode" landlord :revision="revision" :key="userStore.userInfo.id"></visit-list>
			<saved-list v-else :revision="revision" :key="userStore.userInfo.id"></saved-list>
		</view>
		<rent-tabs :active="1"></rent-tabs>
	</view>
</template>
<script>
import rentTab from '@/common/rentTab.js'
export default { mixins: [rentTab] }
</script>
