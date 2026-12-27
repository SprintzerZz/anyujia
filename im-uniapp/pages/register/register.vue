<template>
	<view class="register">
		<!-- 主要内容区域 -->
		<view class="content">
			<!-- Logo和标题区域 -->
			<view class="header">
				<view class="title">注册账号</view>
				<view class="subtitle">创建安寓家账号，开始找房与联系房东</view>
			</view>

			<!-- 表单区域 -->
			<view class="form-container">
				<view class="form-card">
					<!-- 用户名输入 -->
					<view class="form-item" :class="{'focused': userNameFocused}">
						<view class="icon-wrapper">
							<view class="icon iconfont icon-username"></view>
						</view>
						<input class="input" type="text" v-model="dataForm.userName" placeholder="用户名"
							@focus="userNameFocused = true" @blur="userNameFocused = false" />
					</view>

					<!-- 昵称输入 -->
					<view class="form-item" :class="{'focused': nickNameFocused}">
						<view class="icon-wrapper">
							<view class="icon iconfont icon-username"></view>
						</view>
						<input class="input" type="text" v-model="dataForm.nickName" placeholder="昵称"
							@focus="nickNameFocused = true" @blur="nickNameFocused = false" />
					</view>

					<!-- 密码输入 -->
					<view class="form-item" :class="{'focused': passwordFocused}">
						<view class="icon-wrapper">
							<view class="icon iconfont icon-pwd"></view>
						</view>
						<input class="input" :type="isShowPwd?'text':'password'" v-model="dataForm.password"
							placeholder="设置密码" @focus="passwordFocused = true" @blur="passwordFocused = false" />
						<view class="icon-suffix iconfont" :class="isShowPwd?'icon-pwd-show':'icon-pwd-hide'"
							@click="onSwitchShowPwd"></view>
					</view>

					<!-- 确认密码输入 -->
					<view class="form-item" :class="{'focused': confirmPasswordFocused}">
						<view class="icon-wrapper">
							<view class="icon iconfont icon-pwd"></view>
						</view>
						<input class="input" :type="isShowConfirmPwd?'text':'password'"
							v-model="dataForm.confirmPassword" placeholder="确认密码" @focus="confirmPasswordFocused = true"
							@blur="confirmPasswordFocused = false" />
						<view class="icon-suffix iconfont" :class="isShowConfirmPwd?'icon-pwd-show':'icon-pwd-hide'"
							@click="onSwitchShowConfirmPwd"></view>
					</view>
				</view>

				<!-- 注册按钮 -->
				<button class="submit-btn" @click="submit" type="primary">
					<view class="btn-content">
						<text class="btn-text">注册并登录</text>
					</view>
				</button>

				<!-- 底部导航 -->
				<view class="nav-tool-bar">
					<view class="nav-login">
						<navigator url="/pages/login/login" class="login-link">
							<text class="login-text">已有账号？</text>
							<text class="login-highlight">返回登录</text>
						</navigator>
					</view>
				</view>
			</view>
		</view>
	</view>
</template>

<script>
import UNI_APP from '@/.env.js';

export default {
	data() {
		return {
			isShowPwd: false,
			isShowConfirmPwd: false,
			userNameFocused: false,
			nickNameFocused: false,
			passwordFocused: false,
			confirmPasswordFocused: false,
			dataForm: {
				userName: '',
				nickName: '',
				password: '',
				confirmPassword: ''
			}
		}
	},
	methods: {
		onSwitchShowPwd() {
			this.isShowPwd = !this.isShowPwd;
		},
		onSwitchShowConfirmPwd() {
			this.isShowConfirmPwd = !this.isShowConfirmPwd;
		},
		submit() {
			if (!this.dataForm.userName) {
				return uni.showToast({
					title: '请输入用户名',
					icon: 'none'
				});
			}
			if (!this.dataForm.password) {
				return uni.showToast({
					title: '请输入密码',
					icon: 'none'
				});
			}
			if (!this.dataForm.confirmPassword) {
				return uni.showToast({
					title: '请输入确认密码',
					icon: 'none'
				});
			}
			if (this.dataForm.confirmPassword != this.dataForm.password) {
				return uni.showToast({
					title: '两次密码输入不一致',
					icon: 'none'
				});
			}
			this.$http({
				url: '/register',
				data: this.dataForm,
				method: 'POST'
			}).then(() => {
				let appName = uni.getSystemInfoSync().appName
				uni.showToast({
					title: `注册成功,您已成为${appName}的用户`,
					icon: 'none'
				})
				this.login();
			})
		},
		login() {
			const loginForm = {
				terminal: this.$enums.TERMINAL_TYPE.APP,
				userName: this.dataForm.userName,
				password: this.dataForm.password
			}
			this.$http({
				url: '/login',
				data: loginForm,
				method: 'POST'
			}).then((loginInfo) => {
				console.log("登录成功,自动跳转到租房首页...")
				uni.setStorageSync("userName", loginForm.userName);
				uni.setStorageSync("loginInfo", loginInfo);
				// 调用App.vue的初始化方法
				getApp().$vm.init()
				// 跳转到租房首页
				uni.switchTab({
					url: "/pages/house/house"
				})
			})
			// 清理数据，防止缓存未失效
			getApp().$vm.unloadStore();
		}
	}
}
</script>

<style lang="scss" scoped>
.register {
	min-height: 100vh;
	background: $im-bg;
	display: flex;
	flex-direction: column;
	box-sizing: border-box;

	.content {
		flex: 1;
		display: flex;
		flex-direction: column;
		margin-top: 96rpx;
		// #ifdef APP
		margin-top: calc(96rpx + var(--status-bar-height));
		// #endif
		padding: 0 32rpx;
	}

	.header {
		padding: 32rpx 16rpx 40rpx;

		.title {
			color: $im-text-color;
			font-size: 56rpx;
			font-weight: 600;
			letter-spacing: -0.02em;
			margin-bottom: 12rpx;
		}

		.subtitle {
			color: $im-text-color-light;
			font-size: 28rpx;
			line-height: 1.5;
		}
	}

	.form-container {
		display: flex;
		flex-direction: column;
	}

	.form-card {
		background: #ffffff;
		border-radius: 28rpx;
		overflow: hidden;
		margin-bottom: 40rpx;

		.form-item {
			position: relative;
			display: flex;
			align-items: center;
			padding: 0 32rpx;
			height: 104rpx;
			background: #ffffff;

			&::after {
				content: "";
				position: absolute;
				left: 32rpx;
				right: 0;
				bottom: 0;
				height: 1rpx;
				background: $im-border-light;
			}

			&:last-child::after {
				display: none;
			}

			.icon-wrapper {
				display: flex;
				align-items: center;
				justify-content: center;
				width: 44rpx;
				height: 44rpx;
				margin-right: 20rpx;

				.icon {
					font-size: 32rpx;
					color: $im-text-color-lighter;
					transition: color 0.16s ease;
				}
			}

			&.focused .icon-wrapper .icon {
				color: $im-color-primary;
			}

			.input {
				flex: 1;
				font-size: 30rpx;
				color: $im-text-color;
				background: transparent;
				border: none;
				outline: none;

				&::placeholder {
					color: $im-text-color-lighter;
					font-size: 30rpx;
				}
			}

			.icon-suffix {
				font-size: 34rpx;
				color: $im-text-color-lighter;
				padding: 12rpx;
			}
		}
	}

	.submit-btn {
		height: 96rpx;
		border-radius: 96rpx;
		border: none;
		width: 100%;

		.btn-content {
			display: flex;
			align-items: center;
			justify-content: center;
			height: 100%;
			color: #ffffff;
			font-size: $im-font-size-large;
			font-weight: 600;
		}
	}

	.nav-tool-bar {
		padding: 32rpx 16rpx;
		display: flex;
		align-items: center;
		justify-content: center;

		.nav-login {
			.login-link {
				display: flex;
				align-items: center;
				text-decoration: none;

				.login-text {
					color: $im-text-color-light;
					font-size: $im-font-size-small;
					margin-right: 8rpx;
				}

				.login-highlight {
					color: $im-color-primary;
					font-size: $im-font-size-small;
					font-weight: 500;
				}
			}
		}
	}
}
</style>
