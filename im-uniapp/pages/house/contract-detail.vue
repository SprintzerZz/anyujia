<template>
	<view class="page contract-detail">
		<nav-bar back>租赁合同</nav-bar>
		<scroll-view v-if="c.id" class="content" scroll-y="true">
			<view class="status-bar" :class="'status-' + c.status">
				<view class="status-text">{{ c.statusText }}</view>
				<view v-if="c.rejectReason" class="status-desc">原因:{{ c.rejectReason }}</view>
				<view v-else-if="c.signedTime" class="status-desc">签署于 {{ formatDateTime(c.signedTime) }}</view>
			</view>
			<view class="house" @click="onOpenHouse()">
				<image class="cover" :src="c.houseCover" mode="aspectFill"></image>
				<view class="house-info">
					<view class="title">{{ c.houseTitle }}</view>
					<view class="desc">{{ c.houseAddress }}</view>
					<view class="desc">{{ c.houseLayout }}</view>
				</view>
			</view>
			<view class="section">
				<view class="section-title">合同条款</view>
				<view class="line"><text class="label">合同编号</text>{{ c.contractNo }}</view>
				<view class="line"><text class="label">月租金</text>{{ c.rentPrice }} 元</view>
				<view class="line"><text class="label">押金</text>{{ c.deposit }} 元</view>
				<view class="line"><text class="label">付款方式</text>{{ c.payType }}</view>
				<view class="line"><text class="label">租期</text>{{ c.startDate }} 至 {{ c.endDate }}</view>
				<view class="line"><text class="label">补充条款</text><text class="terms">{{ c.terms || '无' }}</text></view>
			</view>
			<view class="section">
				<view class="section-title">甲方(出租方)</view>
				<view class="line"><text class="label">姓名</text>{{ c.landlordName }}</view>
				<view class="line"><text class="label">身份证号</text>{{ c.landlordIdCard }}</view>
				<view class="line"><text class="label">电话</text>{{ c.landlordPhone }}</view>
				<image class="sign-image" :src="c.landlordSignUrl" mode="aspectFit" @click="onPreview(c.landlordSignUrl)"></image>
			</view>
			<view v-if="c.status == CONTRACT_STATUS.SIGNED" class="section">
				<view class="section-title">乙方(承租方)</view>
				<view class="line"><text class="label">姓名</text>{{ c.tenantName }}</view>
				<view class="line"><text class="label">身份证号</text>{{ c.tenantIdCard }}</view>
				<view class="line"><text class="label">电话</text>{{ c.tenantPhone }}</view>
				<image class="sign-image" :src="c.tenantSignUrl" mode="aspectFit" @click="onPreview(c.tenantSignUrl)"></image>
			</view>
			<view v-if="canSign" class="section">
				<view class="section-title">乙方(承租方)信息</view>
				<view class="form-item">
					<view class="label">真实姓名</view>
					<input class="input" maxlength="32" v-model="signForm.realName" placeholder="与身份证一致" />
				</view>
				<view class="form-item">
					<view class="label">身份证号</view>
					<input class="input" type="idcard" maxlength="18" v-model="signForm.idCardNo" placeholder="18位身份证号" />
				</view>
				<view class="form-item">
					<view class="label">手机号</view>
					<input class="input" type="number" maxlength="11" v-model="signForm.phone" placeholder="11位手机号" />
				</view>
				<view class="sign" @click="$refs.signPad.open()">
					<image v-if="signForm.signImage" class="sign-preview" :src="signForm.signImage" mode="aspectFit"></image>
					<text v-else class="sign-tip">点击此处手写签名</text>
				</view>
				<view class="notice">请仔细核对合同条款。签署后将生成正式的PDF合同,双方均可下载。</view>
			</view>
			<view class="actions">
				<button v-if="isTenant" @click="onLegalReview()">法律助手审查合同</button>
				<button v-if="isTenant" type="primary" plain @click="onOpenPersonalAgent()">交由 Personal Agent 法律审合同</button>
				<template v-if="canSign">
					<button type="primary" :disabled="processing" @click="onSign()">确认签署</button>
					<button :disabled="processing" @click="onReject()">拒签</button>
				</template>
				<button v-if="canCancel" type="warn" :disabled="processing" @click="onCancel()">撤销合同</button>
				<button v-if="c.hasPdf" type="primary" @click="onOpenPdf()">查看合同PDF</button>
				<button v-if="canReview" @click="onReview()">评价房源</button>
			</view>
		</scroll-view>
		<sign-pad ref="signPad" title="乙方签名" @confirm="signForm.signImage = $event"></sign-pad>
	</view>
</template>

<script>
import UNI_APP from '@/.env.js'
import { userStore } from '@/store/stores.js'
import { CONTRACT_STATUS, formatDateTime } from '@/common/house.js'

export default {
	data() {
		return {
			CONTRACT_STATUS,
			id: null,
			c: {},
			processing: false,
			signForm: {
				realName: '',
				idCardNo: '',
				phone: '',
				signImage: ''
			}
		}
	},
	methods: {
		onLegalReview() {
			uni.navigateTo({ url: '/pages/house/legal-agent?contractId=' + this.id });
		},
		onOpenPersonalAgent() {
			const deepLink = 'personalagent://review/contract?contract_id=' + encodeURIComponent(String(this.id || ''))
				+ '&contract_no=' + encodeURIComponent(String(this.c.contractNo || ''))
				+ '&provider=anyujia';
			// #ifdef APP-PLUS
			plus.runtime.openURL(deepLink, () => {
				this.toast('请先安装 Personal Agent App');
			});
			// #endif
			// #ifdef H5
			window.location.href = deepLink;
			// #endif
		},
		formatDateTime,
		async load() {
			this.c = await this.$http({ url: '/contract/find/' + this.id, method: 'GET' });
		},
		onOpenHouse() {
			uni.navigateTo({ url: '/pages/house/house-detail?id=' + this.c.houseId })
		},
		onPreview(url) {
			uni.previewImage({ urls: [url] })
		},
		toast(title) {
			uni.showToast({ title, icon: 'none' });
		},
		onSign() {
			const f = this.signForm;
			if (f.realName.trim().length < 2) {
				this.toast('请输入真实姓名');
				return;
			}
			if (!/^\d{17}[\dXx]$/.test(f.idCardNo)) {
				this.toast('身份证号格式不正确');
				return;
			}
			if (!/^1\d{10}$/.test(f.phone)) {
				this.toast('手机号格式不正确');
				return;
			}
			if (!f.signImage) {
				this.toast('请先签名');
				return;
			}
			uni.showModal({
				title: '确认签署合同?',
				content: '签署后合同立即生效,无法撤回',
				success: async (res) => {
					if (!res.confirm) {
						return;
					}
					this.processing = true;
					uni.showLoading({ title: '正在生成合同' });
					try {
						this.c = await this.$http({
							url: '/contract/sign',
							method: 'POST',
							data: Object.assign({ id: this.c.id }, f, { realName: f.realName.trim() })
						});
						uni.hideLoading();
						this.toast('签署成功');
					} catch (e) {
						uni.hideLoading();
					} finally {
						this.processing = false;
					}
				}
			})
		},
		onReject() {
			uni.showModal({
				title: '拒签原因',
				editable: true,
				placeholderText: '如:租金需要再协商',
				success: (res) => {
					if (!res.confirm) {
						return;
					}
					const reason = (res.content || '').trim();
					if (!reason) {
						this.toast('请填写拒签原因');
						return;
					}
					this.runAction({ url: '/contract/reject', method: 'PUT', data: { id: this.c.id, reason } }, '已拒签');
				}
			})
		},
		onCancel() {
			uni.showModal({
				title: '确认撤销该合同?',
				success: (res) => {
					if (res.confirm) {
						this.runAction({ url: '/contract/cancel/' + this.c.id, method: 'PUT' }, '已撤销');
					}
				}
			})
		},
		async runAction(req, tip) {
			this.processing = true;
			try {
				await this.$http(req);
				this.toast(tip);
				await this.load();
			} finally {
				this.processing = false;
			}
		},
		async onOpenPdf() {
			// 先发一次普通请求,确保 accessToken 已刷新,downloadFile 不走统一的刷新逻辑
			await this.load();
			const loginInfo = uni.getStorageSync('loginInfo');
			uni.showLoading({ title: '加载中' });
			uni.downloadFile({
				url: UNI_APP.BASE_URL + '/contract/pdf/' + this.c.id,
				header: { accessToken: loginInfo.accessToken },
				success: (res) => {
					uni.hideLoading();
					if (res.statusCode != 200) {
						this.toast('合同下载失败');
						return;
					}
					// #ifdef H5
					window.open(res.tempFilePath);
					// #endif
					// #ifndef H5
					uni.openDocument({
						filePath: res.tempFilePath,
						fileType: 'pdf',
						showMenu: true,
						fail: () => this.toast('无法打开PDF,请安装PDF阅读器')
					});
					// #endif
				},
				fail: () => {
					uni.hideLoading();
					this.toast('合同下载失败');
				}
			})
		},
		onReview() {
			uni.navigateTo({ url: `/pages/house/review-submit?contractId=${this.c.id}&title=${encodeURIComponent(this.c.houseTitle || '')}` })
		}
	},
	computed: {
		isTenant() {
			return this.c.tenantId == userStore.userInfo.id;
		},
		isLandlord() {
			return this.c.landlordId == userStore.userInfo.id;
		},
		canSign() {
			return this.isTenant && this.c.status == CONTRACT_STATUS.PENDING;
		},
		canCancel() {
			return this.isLandlord && this.c.status == CONTRACT_STATUS.PENDING;
		},
		canReview() {
			return this.isTenant && this.c.status == CONTRACT_STATUS.SIGNED && !this.c.reviewed;
		}
	},
	onLoad(options) {
		this.id = options.id;
	},
	onShow() {
		// 从评价页返回时刷新评价状态
		this.load();
	}
}
</script>

<style scoped lang="scss">
.contract-detail {
	.content {
		height: 100%;
	}

	.status-bar {
		padding: 32rpx 40rpx;
		color: white;
		background: $im-text-color-lighter;

		&.status-0 {
			background: $im-color-warning;
		}

		&.status-1 {
			background: $im-color-success;
		}

		.status-text {
			font-size: $im-font-size-larger;
			font-weight: 600;
		}

		.status-desc {
			margin-top: 8rpx;
			font-size: $im-font-size-smaller;
		}
	}

	.house {
		display: flex;
		padding: 24rpx 40rpx;
		margin-bottom: 16rpx;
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
			}

			.desc {
				margin-top: 6rpx;
				font-size: $im-font-size-smaller;
				color: $im-text-color-light;
			}
		}
	}

	.section {
		padding: 24rpx 40rpx;
		margin-bottom: 16rpx;
		background: white;

		.section-title {
			font-size: $im-font-size;
			font-weight: 600;
			margin-bottom: 12rpx;
		}

		.line {
			display: flex;
			font-size: $im-font-size-small;
			line-height: 1.8;

			.label {
				width: 160rpx;
				flex-shrink: 0;
				color: $im-text-color-lighter;
			}

			.terms {
				flex: 1;
				white-space: pre-wrap;
				word-break: break-all;
			}
		}

		.sign-image {
			margin-top: 12rpx;
			width: 300rpx;
			height: 120rpx;
			border: 1rpx solid $im-border;
			border-radius: 8rpx;
		}

		.form-item {
			display: flex;
			align-items: center;
			border-bottom: 1rpx solid $im-border;

			.label {
				width: 160rpx;
				line-height: 96rpx;
				font-size: $im-font-size;
			}

			.input {
				flex: 1;
				text-align: right;
				font-size: $im-font-size-small;
			}
		}

		.sign {
			height: 200rpx;
			margin-top: 24rpx;
			display: flex;
			align-items: center;
			justify-content: center;
			border: 2rpx dashed $im-border-lighter;
			border-radius: 12rpx;

			.sign-preview {
				width: 100%;
				height: 100%;
			}

			.sign-tip {
				font-size: $im-font-size-small;
				color: $im-text-color-lighter;
			}
		}

		.notice {
			margin-top: 16rpx;
			font-size: $im-font-size-smaller;
			line-height: 1.6;
			color: $im-text-color-lighter;
		}
	}

	.actions {
		padding: 16rpx 40rpx 60rpx;

		button + button {
			margin-top: 20rpx;
		}
	}
}
</style>
