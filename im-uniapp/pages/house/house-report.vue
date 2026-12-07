<template>
	<view class="page house-report">
		<nav-bar back>举报房源</nav-bar>
		<scroll-view class="content" scroll-y="true">
			<view class="group-title">举报原因</view>
			<radio-group class="reasons" @change="onReasonChange">
				<label v-for="r in REPORT_REASONS" :key="r.value" class="reason">
					<radio :value="String(r.value)" :checked="reasonType == r.value" />
					<text class="reason-text">{{ r.label }}</text>
				</label>
			</radio-group>
			<view class="group-title">补充说明</view>
			<view class="form">
				<textarea class="description" maxlength="512" v-model="description"
					placeholder="请描述具体情况,便于管理员核实"></textarea>
			</view>
			<view class="group-title">证据截图(选填,最多3张)</view>
			<view class="images">
				<view v-for="(img, idx) in images" :key="img.url" class="image-item">
					<image class="image" :src="img.thumbUrl" mode="aspectFill" @click="onPreview(idx)"></image>
					<view class="remove" @click.stop="images.splice(idx, 1)">×</view>
				</view>
				<image-upload v-if="images.length + uploading < 3" :maxCount="3 - images.length - uploading"
					:isPermanent="true" :onBefore="onBeforeUpload" :onSuccess="onUploadSuccess" :onError="onUploadError">
					<view class="image-add">{{ uploading > 0 ? '上传中' : '+' }}</view>
				</image-upload>
			</view>
			<button type="primary" class="bottom-btn" :disabled="submitting" @click="onSubmit()">提交举报</button>
		</scroll-view>
	</view>
</template>

<script>
import { REPORT_REASONS } from '@/common/house.js'

export default {
	data() {
		return {
			REPORT_REASONS,
			houseId: null,
			reasonType: null,
			description: '',
			images: [],
			uploading: 0,
			submitting: false
		}
	},
	methods: {
		onReasonChange(e) {
			this.reasonType = Number(e.detail.value);
		},
		onBeforeUpload() {
			this.uploading++;
			return true;
		},
		onUploadSuccess(file, res) {
			this.uploading--;
			if (this.images.length < 3) {
				this.images.push({ url: res.data.originUrl, thumbUrl: res.data.thumbUrl });
			}
		},
		onUploadError() {
			this.uploading--;
		},
		onPreview(idx) {
			uni.previewImage({ current: idx, urls: this.images.map(i => i.url) })
		},
		async onSubmit() {
			if (!this.reasonType) {
				uni.showToast({ title: '请选择举报原因', icon: 'none' });
				return;
			}
			if (this.uploading > 0) {
				uni.showToast({ title: '图片正在上传,请稍候', icon: 'none' });
				return;
			}
			this.submitting = true;
			try {
				await this.$http({
					url: '/report/submit',
					method: 'POST',
					data: {
						houseId: this.houseId,
						reasonType: this.reasonType,
						description: this.description.trim(),
						images: this.images.map(i => i.url)
					}
				});
				uni.showToast({ title: '举报已提交,处理结果将通知您', icon: 'none' });
				setTimeout(() => uni.navigateBack(), 800);
			} finally {
				this.submitting = false;
			}
		}
	},
	onLoad(options) {
		this.houseId = options.houseId;
	}
}
</script>

<style scoped lang="scss">
.house-report {
	.content {
		height: 100%;
	}

	.group-title {
		padding: 24rpx 40rpx 12rpx;
		font-size: $im-font-size-smaller;
		color: $im-text-color-lighter;
	}

	.reasons {
		background: white;

		.reason {
			display: flex;
			align-items: center;
			padding: 0 40rpx;
			line-height: 96rpx;
			border-bottom: 1rpx solid $im-border;

			.reason-text {
				margin-left: 16rpx;
				font-size: $im-font-size;
			}
		}
	}

	.form {
		background: white;

		.description {
			width: 100%;
			box-sizing: border-box;
			padding: 24rpx 40rpx;
			min-height: 200rpx;
			font-size: $im-font-size-small;
		}
	}

	.images {
		display: flex;
		flex-wrap: wrap;
		gap: 16rpx;
		padding: 24rpx 40rpx;
		background: white;

		.image-item {
			position: relative;
			width: 200rpx;
			height: 200rpx;

			.image {
				width: 100%;
				height: 100%;
				border-radius: 12rpx;
			}

			.remove {
				position: absolute;
				right: -12rpx;
				top: -12rpx;
				width: 40rpx;
				height: 40rpx;
				line-height: 36rpx;
				text-align: center;
				border-radius: 50%;
				color: white;
				background: $im-color-danger;
			}
		}

		.image-add {
			width: 200rpx;
			height: 200rpx;
			line-height: 200rpx;
			text-align: center;
			font-size: 60rpx;
			color: $im-text-color-lighter;
			border: 2rpx dashed $im-border-lighter;
			border-radius: 12rpx;
		}
	}
}
</style>
