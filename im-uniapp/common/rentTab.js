import { userStore, rentStore } from '@/store/stores.js'

// 保留 switchTab 的页面缓存，底栏由 rent-tabs 根据角色绘制。
export default {
	data() {
		return { revision: 0, userStore, tabVisible: false, currentRole: null }
	},
	onShow() {
		uni.hideTabBar({ animation: false })
		this.tabVisible = true
		this.currentRole = userStore.landlordMode
		this.revision++
		if (userStore.landlordMode) rentStore.loadPendingCount().catch(() => {})
	},
	onHide() {
		this.tabVisible = false
		if (!userStore.userInfo.id) this.revision = 0
	},
	onUnload() {
		this.tabVisible = false
		this.revision = 0
	},
	watch: {
		'userStore.landlordMode'(role) {
			if (this.tabVisible) this.currentRole = role
		}
	},
	computed: {
		ownerMode() {
			return this.currentRole
		}
	}
}
