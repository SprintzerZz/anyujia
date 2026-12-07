<template>
	<view class="page landlord-apply">
		<nav-bar back>房东认证</nav-bar>
		<view v-if="loaded" class="content">
			<view v-if="isLandlord" class="result">
				<view class="result-title success">您已是认证房东</view>
				<view class="result-text">现在可以发布房源,租客联系您时会自动添加好友</view>
				<button type="primary" class="bottom-btn" @click="onPublish()">发布房源</button>
				<button type="primary" plain class="bottom-btn" @click="onMyHouses()">我的房源</button>
			</view>
			<view v-else-if="apply && apply.status == REVIEW_STATUS.PENDING" class="result">
				<view class="result-title warning">认证审核中</view>
				<view class="result-text">已提交 {{ apply.realName }} 的认证资料,请耐心等待管理员审核</view>
			</view>
			<view v-else>
				<view v-if="apply && apply.status == REVIEW_STATUS.REJECTED" class="reject-tip">
					上次申请被驳回：{{ apply.rejectReason }}
				</view>
				<view class="tip">认证通过后可发布房源。资料仅用于管理员审核。</view>
				<view class="form">
					<view class="form-item">
						<view class="label">真实姓名</view>
						<input class="input" maxlength="32" v-model="form.realName" placeholder="请输入真实姓名" />
					</view>
					<view class="form-item">
						<view class="label">手机号</view>
						<input class="input" type="number" maxlength="11" v-model="form.phone" placeholder="请输入手机号" />
					</view>
					<view class="form-item">
						<view class="label">身份证号</view>
						<input class="input" maxlength="18" v-model="form.idCardNo" placeholder="请输入身份证号" />
					</view>
					<view class="form-item proof">
						<view class="label">房产证明</view>
						<image-upload class="value" :isPermanent="true" :onSuccess="onUploadSuccess">
							<image v-if="form.proofImage" class="proof-image" :src="form.proofImage" mode="aspectFill"></image>
							<view v-else class="proof-add">上传房产证或租赁授权书</view>
						</image-upload>
					</view>
				</view>
				<button type="primary" class="bottom-btn" :disabled="submitting" @click="onSubmit()">提交认证</button>
			</view>
		</view>
	</view>
</template>

<script>
import { userStore } from '@/store/stores.js'
import { REVIEW_STATUS } from '@/common/house.js'

export default {
	data() {
		return {
			REVIEW_STATUS,
			loaded: false,
			submitting: false,
			apply: null,
			form: {
				realName: '',
				phone: '',
				idCardNo: '',
				proofImage: ''
			}
		}
	},
	methods: {
		async load() {
			try {
				await userStore.loadUser();
			} catch (e) {
				console.log(e);
			}
			this.apply = await this.$http({
				url: '/landlord/apply/mine',
				method: 'GET'
			});
			this.loaded = true;
		},
		onUploadSuccess(file, res) {
			this.form.proofImage = res.data.originUrl;
		},
		toast(title) {
			uni.showToast({ title, icon: 'none' });
		},
		async onSubmit() {
			const f = this.form;
			if (!f.realName.trim()) {
				return this.toast('请输入真实姓名');
			}
			if (!/^1\d{10}$/.test(f.phone)) {
				return this.toast('手机号格式不正确');
			}
			if (!/^\d{17}[\dXx]$/.test(f.idCardNo)) {
				return this.toast('身份证号格式不正确');
			}
			if (!f.proofImage) {
				return this.toast('请上传房产证或租赁授权书');
			}
			this.submitting = true;
			try {
				await this.$http({
					url: '/landlord/apply',
					method: 'POST',
					data: f
				});
				this.toast('提交成功,请等待审核');
				await this.load();
			} finally {
				this.submitting = false;
			}
		},
		onPublish() {
			uni.navigateTo({ url: '/pages/house/house-edit' })
		},
		onMyHouses() {
			uni.navigateTo({ url: '/pages/house/house-mine' })
		}
	},
	computed: {
		isLandlord() {
			return !!userStore.userInfo.isLandlord;
		}
	},
	onShow() {
		this.load();
	}
}
</script>

<style scoped lang="scss">
.landlord-apply {
	.result {
		padding: 80rpx 40rpx;
		text-align: center;

		.result-title {
			font-size: $im-font-size-larger-extra;
			font-weight: 600;

			&.success {
				color: $im-color-success;
			}

			&.warning {
				color: $im-color-warning;
			}
		}

		.result-text {
			margin: 24rpx 0 40rpx;
			font-size: $im-font-size-small;
			color: $im-text-color-light;
		}
	}

	.reject-tip {
		margin: 20rpx 40rpx 0;
		font-size: $im-font-size-small;
		color: $im-color-danger;
	}

	.tip {
		padding: 20rpx 40rpx;
		font-size: $im-font-size-smaller;
		color: $im-text-color-lighter;
	}

	.form {
		background: white;

		.form-item {
			padding: 0 40rpx;
			display: flex;
			align-items: center;
			border-bottom: 1rpx solid $im-border;

			.label {
				width: 200rpx;
				line-height: 100rpx;
				font-size: $im-font-size;
			}

			.input {
				flex: 1;
				text-align: right;
				line-height: 100rpx;
				font-size: $im-font-size-small;
			}

			&.proof {
				padding-top: 20rpx;
				padding-bottom: 20rpx;
				align-items: flex-start;
			}

			.value {
				flex: 1;
				display: flex;
				justify-content: flex-end;
			}

			.proof-image {
				width: 240rpx;
				height: 180rpx;
				border-radius: 12rpx;
			}

			.proof-add {
				width: 240rpx;
				height: 180rpx;
				padding: 20rpx;
				box-sizing: border-box;
				display: flex;
				align-items: center;
				text-align: center;
				font-size: $im-font-size-smaller;
				color: $im-text-color-lighter;
				border: 2rpx dashed $im-border-lighter;
				border-radius: 12rpx;
			}
		}
	}
}
</style>
