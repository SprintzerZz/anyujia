<template>
	<view class="visit-buttons">
		<template v-if="owner && item.status === states.PENDING">
			<view class="rent-pill plain" @click="change('reject')">拒绝</view>
			<view class="rent-pill primary" @click="change('confirm')">确认预约</view>
		</template>
		<view v-else-if="!owner && [states.PENDING, states.CONFIRMED].includes(item.status)" class="rent-pill plain"
			@click="change('cancel')">取消预约</view>
	</view>
</template>
<script>
import { APPOINTMENT_STATUS } from '@/common/house.js'
import { rentStore } from '@/store/stores.js'
export default {
	props: { item: Object, owner: Boolean },
	emits: ['changed'],
	data: () => ({ states: APPOINTMENT_STATUS, busy: false }),
	methods: {
		async change(action) {
			if (this.busy) return
			this.busy = true
			const id = this.item.id
			const reject = action === 'reject'
			try {
				const result = await uni.showModal({
					title: { reject: '拒绝原因', confirm: '确认看房预约？', cancel: '取消预约？' }[action],
					content: reject ? '' : this.item.houseTitle,
					editable: reject,
					placeholderText: '请填写拒绝原因'
				})
				if (!result.confirm) return
				const reason = (result.content || '').trim()
				if (reject && !reason) return uni.showToast({ title: '请填写拒绝原因', icon: 'none' })
				if (id !== this.item.id) return
				await this.$http({
					url: reject ? '/appointment/reject' : '/appointment/' + action + '/' + id,
					method: 'PUT',
					data: reject ? { id, reason } : {}
				})
				if (this.owner) rentStore.loadPendingCount().catch(() => {})
				this.$emit('changed')
				uni.showToast({ title: '预约已更新', icon: 'none' })
			} finally {
				this.busy = false
			}
		}
	}
}
</script>
<style scoped>
.visit-buttons { display:flex; gap:12rpx; }
.visit-buttons .rent-pill { padding:0 20rpx; font-size:26rpx; }
</style>
