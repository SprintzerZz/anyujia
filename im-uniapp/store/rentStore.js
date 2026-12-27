import { defineStore } from 'pinia';
import http from '../common/request'

let pendingRequest = 0;

export default defineStore('rentStore', {
	state: () => {
		return {
			unreadNotifyCount: 0,
			favorites: {},
			pendingCount: 0
		}
	},
	actions: {
		setUnreadNotifyCount(count) {
			this.unreadNotifyCount = Math.max(0, count || 0);
		},
		async loadUnreadNotifyCount() {
			const count = await http({ url: '/notification/unread/count', method: 'GET' });
			this.setUnreadNotifyCount(count);
		},
		async loadPendingCount() {
			const current = ++pendingRequest;
			const page = await http({ url: '/appointment/landlord/list?status=0&pageNo=1&pageSize=1' });
			if (current === pendingRequest) this.pendingCount = Number(page.total);
		},
		async toggleFavorite(id, wasSaved) {
			await http({ url: '/house/favorite/' + id, method: wasSaved ? 'DELETE' : 'POST' });
			this.favorites[id] = !wasSaved;
			uni.showToast({ title: wasSaved ? '已取消收藏' : '收藏成功', icon: 'none' });
		},
		clear() {
			pendingRequest++;
			this.$reset();
		}
	}
})
