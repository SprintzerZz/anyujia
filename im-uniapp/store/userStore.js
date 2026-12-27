import { defineStore } from 'pinia';
import http from '../common/request'

export default defineStore('userStore', {
	state: () => {
		return {
			userInfo: {},
			landlordMode: false
		}
	},
	actions: {
		setUserInfo(userInfo) {
			this.landlordMode = !!userInfo.isLandlord && uni.getStorageSync('landlordMode:' + userInfo.id) === true;
			this.userInfo = userInfo;
		},
		switchRole() {
			if (!this.userInfo.isLandlord) return;
			this.landlordMode = !this.landlordMode;
			uni.setStorageSync('landlordMode:' + this.userInfo.id, this.landlordMode);
			uni.switchTab({ url: '/pages/house/house' });
		},
		clear() {
			this.userInfo = {};
			this.landlordMode = false;
		},
		async loadUser() {
			const userInfo = await http({ url: '/user/self' });
			this.setUserInfo(userInfo);
			if (userInfo.deleted || userInfo.isBanned) {
				throw new Error("账户已注销或被封禁")
			}
		}
	}
})
