<template>
	<view class="page contract-create">
		<nav-bar back>发起签约</nav-bar>
		<scroll-view class="content" scroll-y="true">
			<view class="house" v-if="house.id">
				<image class="cover" :src="house.coverImage" mode="aspectFill"></image>
				<view class="house-info">
					<view class="title">{{ house.title }}</view>
					<view class="desc">{{ house.district }} · {{ house.community }}</view>
				</view>
			</view>
			<view class="group-title">承租方</view>
			<view class="form">
				<picker v-if="candidates.length" :range="candidates" range-key="nickName" :value="tenantIdx"
					@change="tenantIdx = Number($event.detail.value)">
					<view class="form-item">
						<view class="label">选择租客</view>
						<view class="input" :class="{ placeholder: tenantIdx < 0 }">
							{{ tenantIdx >= 0 ? candidates[tenantIdx].nickName : '请选择' }} ›
						</view>
					</view>
				</picker>
				<view v-else class="empty-tip">暂无咨询或预约过该房源的租客，租客联系您后即可发起签约</view>
			</view>
			<view class="group-title">合同条款</view>
			<view class="form">
				<view class="form-item">
					<view class="label">月租金（元）</view>
					<input class="input" type="number" v-model="form.rentPrice" placeholder="请输入月租金" />
				</view>
				<view class="form-item">
					<view class="label">押金（元）</view>
					<input class="input" type="number" v-model="form.deposit" placeholder="请输入押金" />
				</view>
				<view class="form-item">
					<view class="label">付款方式</view>
					<input class="input" maxlength="32" v-model="form.payType" placeholder="如：押一付三" />
				</view>
				<picker mode="date" :value="form.startDate" :start="today" @change="form.startDate = $event.detail.value">
					<view class="form-item">
						<view class="label">起租日期</view>
						<view class="input" :class="{ placeholder: !form.startDate }">{{ form.startDate || '请选择' }} ›</view>
					</view>
				</picker>
				<picker mode="date" :value="form.endDate" :start="form.startDate || today" @change="form.endDate = $event.detail.value">
					<view class="form-item">
						<view class="label">到期日期</view>
						<view class="input" :class="{ placeholder: !form.endDate }">{{ form.endDate || '请选择' }} ›</view>
					</view>
				</picker>
			</view>
			<view class="group-title">补充条款（选填）</view>
			<view class="form">
				<textarea class="terms" maxlength="2000" v-model="form.terms" placeholder="如：可养宠物、水电费结算方式等"></textarea>
			</view>
			<view class="group-title">甲方（出租方）签名</view>
			<view class="sign" @click="$refs.signPad.open()">
				<image v-if="form.signImage" class="sign-image" :src="form.signImage" mode="aspectFit"></image>
				<text v-else class="sign-tip">点击此处手写签名</text>
			</view>
			<view class="notice">合同中的甲方姓名、身份证号和电话取自您的房东认证信息。发起后租客填写身份信息并签名即生效。</view>
			<button type="primary" class="bottom-btn" :disabled="submitting || !candidates.length" @click="onSubmit()">发起签约</button>
		</scroll-view>
		<sign-pad ref="signPad" title="甲方签名" @confirm="form.signImage = $event"></sign-pad>
	</view>
</template>

<script>
import { formatDate } from '@/common/house.js'

export default {
	data() {
		return {
			houseId: null,
			house: {},
			candidates: [],
			tenantIdx: -1,
			today: formatDate(Date.now()),
			submitting: false,
			form: {
				rentPrice: '',
				deposit: '',
				payType: '',
				startDate: '',
				endDate: '',
				terms: '',
				signImage: ''
			}
		}
	},
	methods: {
		toast(title) {
			uni.showToast({ title, icon: 'none' });
		},
		async load() {
			const [house, candidates] = await Promise.all([
				this.$http({ url: '/house/find/' + this.houseId, method: 'GET' }),
				this.$http({ url: '/contract/candidates/' + this.houseId, method: 'GET' })
			]);
			this.house = house;
			this.candidates = candidates;
			if (this.preferredTenant) {
				this.tenantIdx = candidates.findIndex(c => c.id == this.preferredTenant);
			}
			this.form.rentPrice = String(house.price);
			this.form.deposit = String(house.price);
			this.form.payType = house.payType || '押一付三';
		},
		validForm() {
			const f = this.form;
			if (this.tenantIdx < 0) {
				this.toast('请选择租客');
				return false;
			}
			if (!(Number(f.rentPrice) > 0)) {
				this.toast('请输入正确的月租金');
				return false;
			}
			if (f.deposit === '' || Number(f.deposit) < 0) {
				this.toast('请输入正确的押金');
				return false;
			}
			if (!f.payType.trim()) {
				this.toast('请输入付款方式');
				return false;
			}
			if (!f.startDate || !f.endDate) {
				this.toast('请选择租期');
				return false;
			}
			if (f.endDate <= f.startDate) {
				this.toast('到期日期必须晚于起租日期');
				return false;
			}
			if (!f.signImage) {
				this.toast('请先签名');
				return false;
			}
			return true;
		},
		onSubmit() {
			if (!this.validForm()) {
				return;
			}
			const tenant = this.candidates[this.tenantIdx];
			uni.showModal({
				title: '确认发起签约?',
				content: `将向「${tenant.nickName}」发送租赁合同`,
				success: async (res) => {
					if (!res.confirm) {
						return;
					}
					this.submitting = true;
					try {
						const contract = await this.$http({
							url: '/contract/create',
							method: 'POST',
							data: {
								houseId: this.house.id,
								tenantId: tenant.id,
								rentPrice: Number(this.form.rentPrice),
								deposit: Number(this.form.deposit),
								payType: this.form.payType.trim(),
								startDate: this.form.startDate,
								endDate: this.form.endDate,
								terms: this.form.terms,
								signImage: this.form.signImage
							}
						});
						uni.redirectTo({ url: '/pages/house/contract-detail?id=' + contract.id });
					} finally {
						this.submitting = false;
					}
				}
			})
		}
	},
	onLoad(options) {
		this.preferredTenant = options.tenantId;
		this.houseId = options.houseId;
		this.load();
	}
}
</script>

<style scoped lang="scss">
.contract-create {
	background: $im-bg;

	.content {
		height: 100%;
		padding-top: 24rpx;
		box-sizing: border-box;
	}

	.house {
		display: flex;
		align-items: center;
		margin: 0 32rpx;
		padding: 20rpx;
		border-radius: 28rpx;
		background: #ffffff;

		.cover {
			width: 128rpx;
			height: 96rpx;
			border-radius: 16rpx;
			flex-shrink: 0;
			background: $im-bg;
		}

		.house-info {
			flex: 1;
			overflow: hidden;
			padding-left: 20rpx;

			.title {
				font-size: $im-font-size;
				font-weight: 600;
				color: $im-text-color;
				white-space: nowrap;
				overflow: hidden;
				text-overflow: ellipsis;
			}

			.desc {
				margin-top: 8rpx;
				font-size: $im-font-size-smaller;
				color: $im-text-color-light;
			}
		}
	}

	.group-title {
		padding: 32rpx 48rpx 12rpx;
		font-size: 26rpx;
		font-weight: 500;
		color: $im-text-color-light;
	}

	.form {
		margin: 0 32rpx;
		border-radius: 28rpx;
		overflow: hidden;
		background: #ffffff;

		.form-item {
			margin-left: 32rpx;
			padding-right: 32rpx;
			display: flex;
			align-items: center;
			min-height: 100rpx;
			border-bottom: 1rpx solid $im-border-light;

			.label {
				width: 220rpx;
				font-size: $im-font-size;
				color: $im-text-color;
			}

			.input {
				flex: 1;
				text-align: right;
				font-size: $im-font-size-small;
				color: $im-text-color;
				font-variant-numeric: tabular-nums;

				&.placeholder {
					color: $im-text-color-lighter;
				}
			}
		}

		> :last-child .form-item,
		> .form-item:last-child {
			border-bottom: 0;
		}

		.empty-tip {
			padding: 28rpx 32rpx;
			font-size: $im-font-size-small;
			color: $im-color-warning;
		}

		.terms {
			width: 100%;
			box-sizing: border-box;
			padding: 24rpx 32rpx;
			min-height: 184rpx;
			font-size: $im-font-size-small;
			color: $im-text-color;
		}
	}

	.sign {
		height: 224rpx;
		margin: 0 32rpx;
		display: flex;
		align-items: center;
		justify-content: center;
		border: 2rpx dashed $im-border-lighter;
		border-radius: 28rpx;
		background: #ffffff;

		.sign-image {
			width: 100%;
			height: 100%;
		}

		.sign-tip {
			font-size: $im-font-size-small;
			color: $im-text-color-lighter;
		}
	}

	.notice {
		padding: 20rpx 48rpx 0;
		font-size: 24rpx;
		line-height: 1.6;
		color: $im-text-color-lighter;
	}

	.bottom-btn {
		margin: 32rpx 32rpx calc(40rpx + env(safe-area-inset-bottom));
		height: 96rpx;
		line-height: 96rpx;
		font-weight: 600;
	}
}
</style>
