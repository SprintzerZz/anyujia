<template>
	<view class="login">
		<!-- 主要内容区域 -->
		<view class="content">
			<!-- Logo和标题区域 -->
			<view class="header">
				<view class="title">安寓家</view>
				<view class="subtitle">直租找房、预约看房与即时沟通</view>
			</view>

			<!-- 表单区域 -->
			<view class="form-container">
				<view class="form">
					<view class="form-item" :class="{'focused': userNameFocused}">
						<view class="icon-wrapper">
							<view class="icon iconfont icon-username"></view>
						</view>
						<input class="input" type="text" v-model="dataForm.userName" placeholder="用户名"
							@focus="userNameFocused = true" @blur="userNameFocused = false" />
					</view>
					<view class="form-item" :class="{'focused': passwordFocused}">
						<view class="icon-wrapper">
							<view class="icon iconfont icon-pwd"></view>
						</view>
						<input class="input" :type="isShowPwd?'text':'password'" v-model="dataForm.password"
							placeholder="密码" @focus="passwordFocused = true" @blur="passwordFocused = false" />
						<view class="icon-suffix iconfont" :class="isShowPwd?'icon-pwd-show':'icon-pwd-hide'"
							@click="onSwitchShowPwd"></view>
					</view>
				</view>

				<!-- 登录按钮 -->
				<button class="submit-btn" @click="submit" type="primary">
					<view class="btn-content">
						<text class="btn-text">登录</text>
					</view>
				</button>

				<!-- 底部导航 -->
				<view class="nav-tool-bar">
					<view class="nav-register">
						<navigator url="/pages/register/register" class="register-link">
							<text class="register-text">没有账号？</text>
							<text class="register-highlight">立即注册</text>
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
			userNameFocused: false,
			passwordFocused: false,
			dataForm: {
				terminal: 1, // APP终端
				userName: '',
				password: ''
			}
		}
	},
	methods: {
		submit() {
			if (!this.dataForm.userName) {
				return uni.showToast({
					title: "请输入您的账号",
					icon: "none"
				})
			}
			if (!this.dataForm.password) {
				return uni.showToast({
					title: "请输入您的密码",
					icon: "none"
				})
			}
			this.$http({
				url: '/login',
				data: this.dataForm,
				method: 'POST'
			}).then(loginInfo => {
				console.log("登录成功,自动跳转到租房首页...")
				uni.setStorageSync("userName", this.dataForm.userName);
				uni.setStorageSync("isAgree", this.isAgree);
				uni.setStorageSync("loginInfo", loginInfo);
				// 调用App.vue的初始化方法
				getApp().$vm.init()
				// 跳转到租房首页
				uni.switchTab({
					url: "/pages/house/house"
				})
			}).catch((e) => {
				console.log("登录失败：", e);
			})
			// 清理数据，防止缓存未失效
			getApp().$vm.unloadStore();
		},
		onSwitchShowPwd() {
			this.isShowPwd = !this.isShowPwd;
		},
	},
	onLoad() {
		this.dataForm.userName = uni.getStorageSync("userName");
	}
}
</script>

<style lang="scss" scoped>
.login {
	min-height: 100vh;
	background: $im-bg;
	display: flex;
	flex-direction: column;
	box-sizing: border-box;

	.content {
		display: flex;
		flex-direction: column;
		margin-top: 128rpx;
		// #ifdef APP
		margin-top: calc(128rpx + var(--status-bar-height));
		// #endif
		padding: 0 32rpx;
	}

	.header {
		padding: 40rpx 16rpx 48rpx;

		.title {
			color: $im-text-color;
			font-size: 64rpx;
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

	.form {
		margin-bottom: 40rpx;
		background: #ffffff;
		border-radius: 28rpx;
		overflow: hidden;

		.form-item {
			position: relative;
			display: flex;
			align-items: center;
			padding: 0 32rpx;
			height: 104rpx;
			background: #ffffff;
			transition: background-color 0.16s ease;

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

		.nav-register {
			.register-link {
				display: flex;
				align-items: center;
				text-decoration: none;

				.register-text {
					color: $im-text-color-light;
					font-size: $im-font-size-small;
					margin-right: 8rpx;
				}

				.register-highlight {
					color: $im-color-primary;
					font-size: $im-font-size-small;
					font-weight: 500;
				}
			}
		}
	}
}
</style>
