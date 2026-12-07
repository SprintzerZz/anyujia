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
				<view v-else class="empty-tip">暂无咨询或预约过该房源的租客,租客联系您后即可发起签约</view>
			</view>
			<view class="group-title">合同条款</view>
			<view class="form">
				<view class="form-item">
					<view class="label">月租金(元)</view>
					<input class="input" type="number" v-model="form.rentPrice" placeholder="请输入月租金" />
				</view>
				<view class="form-item">
					<view class="label">押金(元)</view>
					<input class="input" type="number" v-model="form.deposit" placeholder="请输入押金" />
				</view>
				<view class="form-item">
					<view class="label">付款方式</view>
					<input class="input" maxlength="32" v-model="form.payType" placeholder="如:押一付三" />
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
			<view class="group-title">补充条款(选填)</view>
			<view class="form">
				<textarea class="terms" maxlength="2000" v-model="form.terms" placeholder="如:可养宠物、水电费结算方式等"></textarea>
			</view>
			<view class="group-title">甲方(出租方)签名</view>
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
		this.houseId = options.houseId;
		this.load();
	}
}
</script>

<style scoped lang="scss">
.contract-create {
	.content {
		height: 100%;
	}

	.house {
		display: flex;
		padding: 24rpx 40rpx;
		background: white;

		.cover {
			width: 140rpx;
			height: 110rpx;
			border-radius: 12rpx;
			flex-shrink: 0;
		}

		.house-info {
			flex: 1;
			overflow: hidden;
			padding-left: 20rpx;

			.title {
				font-size: $im-font-size;
				font-weight: 600;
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
		padding: 24rpx 40rpx 12rpx;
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

				&.placeholder {
					color: $im-text-color-lighter;
				}
			}
		}

		.empty-tip {
			padding: 32rpx 40rpx;
			font-size: $im-font-size-small;
			color: $im-color-warning;
		}

		.terms {
			width: 100%;
			box-sizing: border-box;
			padding: 24rpx 40rpx;
			min-height: 200rpx;
			font-size: $im-font-size-small;
		}
	}

	.sign {
		height: 220rpx;
		margin: 0 40rpx;
		display: flex;
		align-items: center;
		justify-content: center;
		border: 2rpx dashed $im-border-lighter;
		border-radius: 12rpx;
		background: white;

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
		padding: 20rpx 40rpx 0;
		font-size: $im-font-size-smaller;
		line-height: 1.6;
		color: $im-text-color-lighter;
	}
}
</style>
