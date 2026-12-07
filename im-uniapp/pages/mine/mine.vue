<template>
	<view class="tab-page mine">
		<nav-bar>我的</nav-bar>
		<view class="user-info" @click="onModifyInfo()">
			<head-image :id="userInfo.id" :name="userInfo.nickName" :url="userInfo.headImage" :size="160"></head-image>
			<view class="user-info-area">
				<view class="primary-info">
					<view class="nick-name">{{userInfo.nickName}}
						<text v-show="userInfo.sex == 0" class="iconfont icon-man" color="darkblue"></text>
						<text v-show="userInfo.sex == 1" class="iconfont icon-girl" color="darkred"></text>
					</view>
				</view>
				<view class="user-name">
					<text class="label-text">用户名:</text>
					<text class="content-text"> {{ userInfo.userName }}</text>
				</view>
				<view class="signature-text">
					<text v-if="userInfo.signature"> {{ userInfo.signature }}</text>
				</view>
			</view>
			<view class="btn-wrap">
				<nav-arrow class="info-arrow"></nav-arrow>
			</view>
		</view>
		<bar-group>
			<arrow-bar title="个人资料" icon="icon-personal-info" icon-color="#6561a4"
				@tap="onModifyInfo()"></arrow-bar>
			<arrow-bar title="修改密码" icon="icon-modify-pwd" icon-color="#5daa31"
				@tap="onModifyPassword()"></arrow-bar>
			<arrow-bar title="黑名单" @tap="onBlacklist()"></arrow-bar>
		</bar-group>
		<bar-group>
			<arrow-bar title="系统通知" @tap="onNotification()">
				<text v-if="unreadNotifyCount > 0" class="badge">{{ unreadNotifyCount > 99 ? '99+' : unreadNotifyCount }}</text>
			</arrow-bar>
			<arrow-bar title="我的收藏" @tap="onCollect('favorite')"></arrow-bar>
			<arrow-bar title="浏览足迹" @tap="onCollect('history')"></arrow-bar>
			<arrow-bar title="看房预约" @tap="onAppointment()"></arrow-bar>
			<arrow-bar title="我的合同" @tap="onContract()"></arrow-bar>
			<arrow-bar title="租房法律助手" @tap="onLegalAgent()"></arrow-bar>
		</bar-group>
		<bar-group>
			<arrow-bar title="房东认证" :content="userInfo.isLandlord ? '已认证' : ''" @tap="onLandlordApply()"></arrow-bar>
			<arrow-bar v-if="userInfo.isLandlord" title="我的房源" @tap="onMyHouses()"></arrow-bar>
			<arrow-bar v-if="userInfo.isAdmin" title="审核管理" @tap="onAdmin()"></arrow-bar>
		</bar-group>
		<bar-group>
			<btn-bar title="退出登录" type="danger" @tap="onQuit()"></btn-bar>
		</bar-group>
		<popup-modal ref="modal"></popup-modal>
	</view>
</template>

<script>
import { userStore, rentStore } from '@/store/stores.js'

export default {
	data() {
		return {}
	},
	methods: {
		onLegalAgent() {
			uni.navigateTo({ url: '/pages/house/legal-agent' });
		},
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
			uni.navigateTo({
				url: "/pages/house/house-collect?type=" + type
			})
		},
		onAppointment() {
			uni.navigateTo({
				url: "/pages/house/appointment"
			})
		},
		onContract() {
			uni.navigateTo({
				url: "/pages/house/contract-list"
			})
		},
		onLandlordApply() {
			uni.navigateTo({
				url: "/pages/house/landlord-apply"
			})
		},
		onMyHouses() {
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
		rentStore.refreshBadge();
	}
}
</script>

<style scoped lang="scss">
.mine {
	.badge {
		min-width: 36rpx;
		height: 36rpx;
		line-height: 36rpx;
		padding: 0 10rpx;
		box-sizing: border-box;
		border-radius: 18rpx;
		text-align: center;
		font-size: $im-font-size-smaller-extra;
		color: white;
		background: $im-color-danger;
	}

	.user-info {
		background: white;
		display: flex;
		align-items: center;
		justify-content: space-between;
		padding: 30rpx;
		overflow: hidden;
		margin-bottom: 20rpx;

		.user-info-area {
			display: flex;
			align-items: flex-start;
			flex-direction: column;
			padding-left: 40rpx;
			flex: 1;

			.primary-info {
				display: flex;
				align-items: center;
				margin-bottom: 10rpx;
				gap: 10rpx;

				.nick-name {
					font-size: $im-font-size-large;
					font-weight: 600;
				}

				.iconfont {
					font-size: $im-font-size;
					opacity: 0.8;
					margin-left: 5rpx;
				}

				.icon-man {
					color: $im-color-primary;
				}

				.icon-girl {
					color: $im-color-danger;
				}
			}

			.user-name {
				line-height: 1.5;
				font-size: $im-font-size;
				color: $im-text-color-light;
				margin-bottom: 10rpx;
			}

			.content-text {
				margin-left: 10rpx;
				word-break: break-all;
				overflow: hidden;
			}

			.signature-text {
				color: $im-text-color-lighter;
				word-break: break-all;
				overflow-y: auto;
				overflow-x: hidden;
				line-height: 1.5;
				font-size: $im-font-size-small;
				white-space: pre-wrap;
				max-height: 300rpx;
			}
		}

		.btn-wrap {
			display: flex;
			flex-direction: column;
			width: 50rpx;
			position: relative;

			.info-arrow {
				margin-top: 30rpx;
			}
		}
	}
}
</style>
