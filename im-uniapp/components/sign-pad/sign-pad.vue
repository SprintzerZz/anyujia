<template>
	<uni-popup ref="popup" type="center" :mask-click="false">
		<view class="sign-pad">
			<view class="title">{{ title }}</view>
			<canvas class="canvas" canvas-id="signPadCanvas" id="signPadCanvas" disable-scroll="true"
				@touchstart="onTouchStart" @touchmove="onTouchMove" @touchend="onTouchEnd"></canvas>
			<view class="tip">请在上方区域内书写签名</view>
			<view class="actions">
				<button class="btn" size="mini" @click="onCancel()">取消</button>
				<button class="btn" size="mini" @click="clear()">重写</button>
				<button class="btn" size="mini" type="primary" :disabled="uploading" @click="onConfirm()">
					{{ uploading ? '上传中' : '确定' }}
				</button>
			</view>
		</view>
	</uni-popup>
</template>

<script>
import { uploadRequest } from '@/common/request'

const CANVAS_ID = 'signPadCanvas';

/**
 * 手写签名弹窗。open() 打开,确认后把签名PNG上传为永久图片,通过 confirm 事件返回图片地址
 */
export default {
	name: 'sign-pad',
	props: {
		title: { type: String, default: '手写签名' }
	},
	emits: ['confirm'],
	data() {
		return {
			ctx: null,
			last: null,
			strokes: 0,
			uploading: false
		}
	},
	methods: {
		open() {
			this.$refs.popup.open();
			// 弹窗渲染后canvas才存在
			setTimeout(() => {
				this.ctx = uni.createCanvasContext(CANVAS_ID, this);
				this.clear();
			}, 100);
		},
		close() {
			this.$refs.popup.close();
		},
		clear() {
			this.strokes = 0;
			if (this.ctx) {
				this.ctx.clearRect(0, 0, 2000, 2000);
				this.ctx.draw();
			}
		},
		point(e) {
			const t = e.touches[0] || e.changedTouches[0];
			return { x: t.x, y: t.y };
		},
		onTouchStart(e) {
			this.last = this.point(e);
		},
		onTouchMove(e) {
			if (!this.ctx || !this.last) {
				return;
			}
			const p = this.point(e);
			const ctx = this.ctx;
			ctx.setStrokeStyle('#000000');
			ctx.setLineWidth(4);
			ctx.setLineCap('round');
			ctx.setLineJoin('round');
			ctx.beginPath();
			ctx.moveTo(this.last.x, this.last.y);
			ctx.lineTo(p.x, p.y);
			ctx.stroke();
			ctx.draw(true);
			this.last = p;
			this.strokes++;
		},
		onTouchEnd() {
			this.last = null;
		},
		onCancel() {
			this.close();
		},
		exportImage() {
			return new Promise((resolve, reject) => {
				uni.canvasToTempFilePath({
					canvasId: CANVAS_ID,
					fileType: 'png',
					success: (res) => resolve(res.tempFilePath),
					fail: reject
				}, this);
			});
		},
		dataUrlToFile(dataUrl) {
			const [meta, base64] = dataUrl.split(',');
			const mime = meta.match(/:(.*?);/)[1];
			const binary = atob(base64);
			const bytes = new Uint8Array(binary.length);
			for (let i = 0; i < binary.length; i++) {
				bytes[i] = binary.charCodeAt(i);
			}
			return new File([bytes], 'sign.png', { type: mime });
		},
		async onConfirm() {
			// 少量笔画通常是误触
			if (this.strokes < 5) {
				uni.showToast({ title: '请先书写签名', icon: 'none' });
				return;
			}
			this.uploading = true;
			try {
				const path = await this.exportImage();
				const options = { url: '/image/upload?isPermanent=true&thumbSize=50', name: 'file' };
				// H5 导出的是 base64,uploadFile 需要 File 对象
				if (path.startsWith('data:')) {
					options.file = this.dataUrlToFile(path);
				} else {
					options.filePath = path;
				}
				const res = await uploadRequest(options);
				this.$emit('confirm', res.data.originUrl);
				this.close();
			} catch (e) {
				console.log(e);
				uni.showToast({ title: '签名上传失败,请重试', icon: 'none' });
			} finally {
				this.uploading = false;
			}
		}
	}
}
</script>

<style scoped lang="scss">
.sign-pad {
	width: 660rpx;
	padding: 24rpx;
	box-sizing: border-box;
	border-radius: 16rpx;
	background: white;

	.title {
		text-align: center;
		font-size: $im-font-size-large;
		font-weight: 600;
		margin-bottom: 16rpx;
	}

	.canvas {
		width: 612rpx;
		height: 360rpx;
		border: 2rpx dashed $im-border-lighter;
		border-radius: 12rpx;
		background: #fafafa;
	}

	.tip {
		margin-top: 8rpx;
		text-align: center;
		font-size: $im-font-size-smaller-extra;
		color: $im-text-color-lighter;
	}

	.actions {
		display: flex;
		justify-content: space-around;
		margin-top: 24rpx;

		.btn {
			margin: 0;
			min-width: 160rpx;
		}
	}
}
</style>
