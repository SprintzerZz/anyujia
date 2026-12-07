import { defineStore } from 'pinia';
import http from '../common/request'

const MINE_TAB_INDEX = 4;

export default defineStore('rentStore', {
	state: () => {
		return {
			unreadNotifyCount: 0
		}
	},
	actions: {
		setUnreadNotifyCount(count) {
			this.unreadNotifyCount = Math.max(0, count || 0);
			this.refreshBadge();
		},
		async loadUnreadNotifyCount() {
			const count = await http({ url: '/notification/unread/count', method: 'GET' });
			this.setUnreadNotifyCount(count);
		},
		refreshBadge() {
			if (this.unreadNotifyCount > 0) {
				uni.setTabBarBadge({
					index: MINE_TAB_INDEX,
					text: this.unreadNotifyCount > 99 ? '99+' : this.unreadNotifyCount + '',
					fail: () => {}
				})
			} else {
				uni.removeTabBarBadge({
					index: MINE_TAB_INDEX,
					fail: () => {}
				})
			}
		},
		clear() {
			this.unreadNotifyCount = 0;
		}
	}
})
