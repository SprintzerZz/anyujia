<template>
		<uni-popup ref="appointPopup" type="bottom" background-color="transparent" :safe-area="false">
			<view class="appoint-popup">
				<view class="popup-title">预约看房 · {{ house.title }}</view>
				<view class="popup-item">
					<view class="label">看房时间</view>
					<uni-datetime-picker class="value" type="datetime" v-model="appoint.appointTime" return-type="timestamp"
						:border="false" :start="appointStart" :end="appointEnd" :hide-second="true" placeholder="请选择看房时间"></uni-datetime-picker>
				</view>
				<view class="popup-item">
					<view class="label">联系电话</view>
					<input class="value input" type="number" maxlength="20" v-model="appoint.phone" placeholder="方便房东联系您" />
				</view>
				<view class="popup-item">
					<view class="label">备注</view>
					<input class="value input" maxlength="255" v-model="appoint.remark" placeholder="选填，如：可提前联系" />
				</view>
				<button class="popup-btn" type="primary" :disabled="appointing" @click="onSubmitAppoint()">提交预约</button>
			</view>
		</uni-popup>
</template>
<script>
import { friendStore } from '@/store/stores.js'
export default {
	props: { house: Object },
	data() {
		return {
			appointing: false,
			appointStart: 0,
			appointEnd: 0,
			appoint: {
				appointTime: '',
				phone: '',
				remark: ''
			}
		}
	},
	methods: {
		open() {
			const now = Date.now();
			this.appointStart = now;
			this.appointEnd = now + 30 * 24 * 3600 * 1000;
			this.$refs.appointPopup.open();
		},
		async onSubmitAppoint() {
			if (this.appointing) return;
			const a = this.appoint;
			const time = Number(a.appointTime);
			if (!time) {
				uni.showToast({ title: '请选择看房时间', icon: 'none' });
				return;
			}
			if (time <= Date.now()) {
				uni.showToast({ title: '看房时间需晚于当前时间', icon: 'none' });
				return;
			}
			if (!/^1\d{10}$/.test(a.phone)) {
				uni.showToast({ title: '请输入正确的手机号', icon: 'none' });
				return;
			}
			this.appointing = true;
			try {
				await this.$http({
					url: '/appointment/create',
					method: 'POST',
					data: {
						houseId: this.house.id,
						appointTime: time,
						phone: a.phone,
						remark: a.remark
					}
				});
				// 房东会被自动加为好友,刷新好友列表以便聊天页能显示
				friendStore.loadFriend().catch((e) => console.log(e));
				this.$refs.appointPopup.close();
				this.appoint.appointTime = '';
				this.appoint.remark = '';
				uni.showModal({
					title: '预约已提交',
					content: '房东确认后会通知您,可在"我的-看房预约"中查看',
					showCancel: false
				});
			} finally {
				this.appointing = false;
			}
		},
	}
}
</script>
<style lang="scss" scoped>
	.appoint-popup {
		background: #ffffff;
		border-radius: 40rpx 40rpx 0 0;
		padding: 24rpx 32rpx calc(32rpx + env(safe-area-inset-bottom));

		&::before {
			content: "";
			display: block;
			width: 72rpx;
			height: 8rpx;
			background: $im-border-lighter;
			border-radius: 8rpx;
			margin: 0 auto 24rpx;
		}
		.popup-title {
			text-align: center;
			font-size: $im-font-size-larger;
			font-weight: 600;
			color: $im-text-color;
			margin-bottom: 24rpx;
		}

		.popup-item {
			display: flex;
			align-items: center;
			min-height: 104rpx;
			border-bottom: 1rpx solid $im-border-light;

			&:last-of-type {
				border-bottom: 0;
			}

			.label {
				width: 160rpx;
				font-size: $im-font-size;
				color: $im-text-color;
			}

			.value {
				flex: 1;
				min-width: 0;
			}

			:deep(.uni-date-x--border) {
				border: 0 !important;
			}

			:deep(.uni-date-x) {
				background: transparent !important;
				padding: 0 !important;
				justify-content: flex-end;
			}

			:deep(.uni-date__x-input) {
				text-align: right;
				font-size: $im-font-size-small;
				color: $im-text-color;
				font-variant-numeric: tabular-nums;
			}

			.input {
				text-align: right;
				font-size: $im-font-size-small;
				color: $im-text-color;
				font-variant-numeric: tabular-nums;
			}
		}

		.popup-btn {
			margin-top: 32rpx;
			height: 96rpx;
			line-height: 96rpx;
			font-weight: 600;
		}
	}
</style>
