<template>
	<view class="rent-screen mine">
		<view class="rent-heading">我的</view>
		<scroll-view class="rent-body" scroll-y>
			<view class="mine-scroll-inner">
				<view class="user-info" @click="onModifyInfo()">
					<head-image :id="userInfo.id" :name="userInfo.nickName" :url="userInfo.headImage" :size="128"></head-image>
					<view class="user-info-area">
						<view class="primary-info">
							<view class="nick-name">{{ userInfo.nickName }}
								<text v-show="userInfo.sex == 0" class="iconfont icon-man"></text>
								<text v-show="userInfo.sex == 1" class="iconfont icon-girl"></text>
							</view>
						</view>
						<view class="user-name">
							<text class="content-text">ID：{{ userInfo.userName }}</text>
						</view>
						<view class="signature-text" v-if="userInfo.signature">
							<text>{{ userInfo.signature }}</text>
						</view>
					</view>
					<view class="btn-wrap">
						<nav-arrow class="info-arrow"></nav-arrow>
					</view>
				</view>
				<view class="role-bar" v-if="userInfo.isLandlord">
					<view class="role-copy">
						<text class="role-title">{{ ownerMode ? '房东模式' : '租客模式' }}</text>
						<text class="role-sub">{{ ownerMode ? '管理房源、预约与签约' : '找房、收藏与联系房东' }}</text>
					</view>
					<view class="rent-pill" @click="userStore.switchRole()">切换至{{ ownerMode ? '租客' : '房东' }}端</view>
				</view>
				<bar-group>
					<arrow-bar title="个人资料" @tap="onModifyInfo()"></arrow-bar>
					<arrow-bar title="修改密码" @tap="onModifyPassword()"></arrow-bar>
					<arrow-bar title="黑名单" @tap="onBlacklist()"></arrow-bar>
				</bar-group>
				<bar-group>
					<arrow-bar title="系统通知" @tap="onNotification()">
						<text v-if="unreadNotifyCount > 0" class="badge">{{ unreadNotifyCount > 99 ? '99+' : unreadNotifyCount }}</text>
					</arrow-bar>
					<arrow-bar v-if="!ownerMode" title="我的收藏" @tap="onCollect('favorite')"></arrow-bar>
					<arrow-bar v-if="!ownerMode" title="浏览足迹" @tap="onCollect('history')"></arrow-bar>
					<arrow-bar title="看房预约" @tap="onAppointment()"></arrow-bar>
					<arrow-bar title="我的合同" @tap="onContract()"></arrow-bar>
				</bar-group>
				<bar-group>
					<arrow-bar title="房东认证" :content="userInfo.isLandlord ? '已认证' : ''" @tap="onLandlordApply()"></arrow-bar>
					<arrow-bar v-if="userInfo.isLandlord" title="我的房源" @tap="onMyHouses()"></arrow-bar>
					<arrow-bar v-if="userInfo.isAdmin" title="审核管理" @tap="onAdmin()"></arrow-bar>
				</bar-group>
				<bar-group>
					<btn-bar title="退出登录" type="danger" @tap="onQuit()"></btn-bar>
				</bar-group>
			</view>
		</scroll-view>
		<rent-tabs :active="3"></rent-tabs>
		<popup-modal ref="modal"></popup-modal>
	</view>
</template>

<script>
import { userStore, rentStore } from '@/store/stores.js'

import rentTab from '@/common/rentTab.js'
export default {
	mixins: [rentTab],
	data() {
		return {}
	},
	methods: {
		onModifyInfo() {
			uni.navigateTo({
				url: "/pages/mine/mine-edit"
			})
		},
		onModifyPassword() {
			uni.navigateTo({
				url: "/pages/mine/mine-password"
			})
		},
		onBlacklist() {
			uni.navigateTo({
				url: "/pages/mine/mine-blacklist"
			})
		},
		onNotification() {
			uni.navigateTo({
				url: "/pages/house/notification"
			})
		},
		onCollect(type) {
			if (type === "favorite" && !this.ownerMode) return uni.switchTab({ url: "/pages/house/library" });
			uni.navigateTo({
				url: "/pages/house/house-collect?type=" + type
			})
		},
		onAppointment() {
			if (this.ownerMode) return uni.switchTab({ url: "/pages/house/library" });
			uni.navigateTo({
				url: "/pages/house/appointment"
			})
		},
		onContract() {
			uni.navigateTo({
				url: "/pages/house/contract-list" + (this.ownerMode ? "?role=landlord" : "")
			})
		},
		onLandlordApply() {
			uni.navigateTo({
				url: "/pages/house/landlord-apply"
			})
		},
		onMyHouses() {
			if (this.ownerMode) return uni.switchTab({ url: "/pages/house/house" });
			uni.navigateTo({
				url: "/pages/house/house-mine"
			})
		},
		onAdmin() {
			uni.navigateTo({
				url: "/pages/house/house-admin"
			})
		},
		onQuit() {
			this.$refs.modal.open({
				title: '确认退出?',
				success: (res) => {
					getApp().$vm.exit()
				}
			});
		}
	},
	computed: {
		userInfo() {
			return userStore.userInfo;
		},
		unreadNotifyCount() {
			return rentStore.unreadNotifyCount;
		}
	},
	onShow() {
		// 角色由管理员审核授予,回到本页时刷新
		userStore.loadUser().catch((e) => console.log(e));

	}
}
</script>

<style scoped lang="scss">
.mine {
	background: $im-bg;

	.mine-scroll-inner {
		padding: 8rpx 0 32rpx;
	}

	:deep(.bar-group), .user-info, .role-bar {
		margin: 0 32rpx 24rpx;
		border-radius: 28rpx;
		overflow: hidden;
		background: #ffffff;
	}

	.role-bar {
		display: flex;
		align-items: center;
		justify-content: space-between;
		padding: 24rpx 28rpx 24rpx 32rpx;
		gap: 16rpx;

		.role-copy {
			display: flex;
			flex-direction: column;
			gap: 4rpx;
		}

		.role-title {
			font-size: 30rpx;
			font-weight: 600;
			color: $im-text-color;
		}

		.role-sub {
			font-size: 24rpx;
			color: $im-text-color-light;
		}
	}

	.badge {
		min-width: 36rpx;
		height: 36rpx;
		line-height: 36rpx;
		padding: 0 10rpx;
		box-sizing: border-box;
		border-radius: 36rpx;
		text-align: center;
		font-size: 22rpx;
		font-weight: 600;
		font-variant-numeric: tabular-nums;
		color: #ffffff;
		background: $im-color-danger;
	}

	.user-info {
		display: flex;
		align-items: center;
		padding: 28rpx 32rpx;

		.user-info-area {
			display: flex;
			align-items: flex-start;
			flex-direction: column;
			padding-left: 28rpx;
			flex: 1;
			min-width: 0;

			.primary-info {
				display: flex;
				align-items: center;
				margin-bottom: 6rpx;
				gap: 8rpx;

				.nick-name {
					font-size: 36rpx;
					font-weight: 600;
					color: $im-text-color;
				}

				.iconfont {
					font-size: 28rpx;
					margin-left: 6rpx;
				}

				.icon-man {
					color: $im-color-primary;
				}

				.icon-girl {
					color: $im-color-danger;
				}
			}

			.user-name {
				line-height: 1.4;
				font-size: 26rpx;
				color: $im-text-color-light;
			}

			.content-text {
				word-break: break-all;
			}

			.signature-text {
				margin-top: 4rpx;
				color: $im-text-color-lighter;
				line-height: 1.45;
				font-size: 24rpx;
				overflow: hidden;
				text-overflow: ellipsis;
				white-space: nowrap;
				max-width: 100%;
			}
		}

		.btn-wrap {
			display: flex;
			align-items: center;
			padding-left: 16rpx;
		}
	}
}
</style>
