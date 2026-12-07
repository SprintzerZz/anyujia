<template>
	<view class="page house-admin">
		<nav-bar back>审核管理</nav-bar>
		<view class="tabs">
			<uni-segmented-control :current="tab" :values="['房源审核', '房东认证', '举报处理']" styleType="button"
				@clickItem="onTabChange"></uni-segmented-control>
		</view>
		<scroll-view class="content" scroll-y="true" @scrolltolower="loadMore()">
			<template v-if="tab == 0">
				<view v-for="h in items" :key="h.id" class="item-wrap">
					<house-item :house="h" @click="onOpenHouse(h)"></house-item>
					<view class="extra">房东：{{ h.landlordNickName }}</view>
					<view class="actions">
						<text class="action" @click="onReview(h, true)">通过</text>
						<text class="action danger" @click="onReview(h, false)">驳回</text>
					</view>
				</view>
			</template>
			<template v-else-if="tab == 2">
				<view v-for="r in items" :key="r.id" class="item-wrap apply">
					<view class="report-house" @click="onOpenHouse({ id: r.houseId })">
						<image class="report-cover" :src="r.houseCover" mode="aspectFill"></image>
						<view class="report-title">{{ r.houseTitle }}</view>
					</view>
					<view class="apply-info">
						<view class="line"><text class="label">房东</text>{{ r.landlordNickName }}</view>
						<view class="line"><text class="label">举报人</text>{{ r.reporterNickName }}</view>
						<view class="line"><text class="label">原因</text>{{ r.reasonText }}</view>
						<view v-if="r.description" class="line"><text class="label">说明</text>{{ r.description }}</view>
						<view class="line"><text class="label">举报时间</text>{{ $date.toTimeText(r.createdTime) }}</view>
					</view>
					<view v-if="r.images && r.images.length" class="report-images">
						<image v-for="(img, idx) in r.images" :key="idx" class="report-image" :src="img" mode="aspectFill"
							@click="onPreviewList(r.images, idx)"></image>
					</view>
					<view class="actions">
						<text class="action danger" @click="onHandleReport(r, true)">属实,下架房源</text>
						<text class="action" @click="onHandleReport(r, false)">举报不成立</text>
					</view>
				</view>
			</template>
			<template v-else>
				<view v-for="a in items" :key="a.id" class="item-wrap apply">
					<view class="apply-info">
						<view class="line"><text class="label">用户</text>{{ a.nickName }}</view>
						<view class="line"><text class="label">姓名</text>{{ a.realName }}</view>
						<view class="line"><text class="label">电话</text>{{ a.phone }}</view>
						<view class="line"><text class="label">身份证</text>{{ a.idCardNo }}</view>
						<view class="line"><text class="label">申请时间</text>{{ $date.toTimeText(a.createdTime) }}</view>
					</view>
					<image class="proof-image" :src="a.proofImage" mode="aspectFill" @click="onPreview(a.proofImage)"></image>
					<view class="actions">
						<text class="action" @click="onReview(a, true)">通过</text>
						<text class="action danger" @click="onReview(a, false)">驳回</text>
					</view>
				</view>
			</template>
			<no-data-tip v-if="!loading && items.length == 0" tip="暂无待审核内容"></no-data-tip>
			<uni-load-more v-else :status="loadStatus"></uni-load-more>
		</scroll-view>
	</view>
</template>

<script>
import { REVIEW_STATUS, REPORT_STATUS } from '@/common/house.js'

export default {
	data() {
		return {
			tab: 0,
			items: [],
			total: 0,
			pageNo: 1,
			pageSize: 10,
			loading: false
		}
	},
	methods: {
		onTabChange(e) {
			if (this.tab != e.currentIndex) {
				this.tab = e.currentIndex;
				this.items = [];
				this.total = 0;
				this.load(true);
			}
		},
		async load(reset) {
			if (this.loading) {
				return;
			}
			const pageNo = reset ? 1 : this.pageNo + 1;
			const tab = this.tab;
			const page = `pageNo=${pageNo}&pageSize=${this.pageSize}`;
			const urls = [
				`/house/admin/pending?${page}`,
				`/landlord/admin/apply/list?status=${REVIEW_STATUS.PENDING}&${page}`,
				`/report/admin/list?status=${REPORT_STATUS.PENDING}&${page}`
			];
			const url = urls[tab];
			this.loading = true;
			try {
				const page = await this.$http({ url, method: 'GET' });
				if (tab != this.tab) {
					return;
				}
				this.pageNo = pageNo;
				this.total = page.total;
				this.items = reset ? page.records : this.items.concat(page.records);
			} finally {
				this.loading = false;
			}
		},
		loadMore() {
			if (!this.loading && !this.noMore) {
				this.load(false);
			}
		},
		onOpenHouse(h) {
			uni.navigateTo({ url: '/pages/house/house-detail?id=' + h.id })
		},
		onPreview(url) {
			uni.previewImage({ urls: [url] })
		},
		onPreviewList(urls, idx) {
			uni.previewImage({ current: idx, urls })
		},
		onHandleReport(r, offline) {
			uni.showModal({
				title: offline ? '确认下架该房源?' : '确认举报不成立?',
				editable: true,
				placeholderText: '请输入处理说明(将通知相关用户)',
				success: (res) => {
					if (!res.confirm) {
						return;
					}
					const result = (res.content || '').trim();
					if (!result) {
						uni.showToast({ title: '请填写处理说明', icon: 'none' });
						return;
					}
					this.$http({
						url: '/report/admin/handle',
						method: 'POST',
						data: { id: r.id, offline, result }
					}).then(() => {
						// 下架会一并处理该房源的其他待处理举报
						this.load(true);
						uni.showToast({ title: '已处理', icon: 'none' });
					})
				}
			})
		},
		onReview(item, approved) {
			if (approved) {
				uni.showModal({
					title: '确认通过?',
					success: (res) => res.confirm && this.submitReview(item, true, '')
				});
			} else {
				uni.showModal({
					title: '驳回原因',
					editable: true,
					placeholderText: '请输入驳回原因',
					success: (res) => {
						if (!res.confirm) {
							return;
						}
						if (!res.content || !res.content.trim()) {
							uni.showToast({ title: '请填写驳回原因', icon: 'none' });
							return;
						}
						this.submitReview(item, false, res.content.trim());
					}
				});
			}
		},
		submitReview(item, approved, reason) {
			const url = this.tab == 0 ? '/house/admin/review' : '/landlord/admin/apply/review';
			this.$http({
				url: url,
				method: 'POST',
				data: { id: item.id, approved, reason }
			}).then(() => {
				this.items = this.items.filter(i => i.id != item.id);
				this.total--;
				uni.showToast({ title: approved ? '已通过' : '已驳回', icon: 'none' });
			})
		}
	},
	computed: {
		noMore() {
			return this.items.length >= this.total;
		},
		loadStatus() {
			if (this.loading) {
				return 'loading';
			}
			return this.noMore ? 'noMore' : 'more';
		}
	},
	onShow() {
		this.load(true);
	}
}
</script>

<style scoped lang="scss">
.house-admin {
	display: flex;
	flex-direction: column;

	.tabs {
		padding: 20rpx 40rpx;
		background: white;
	}

	.content {
		flex: 1;
		overflow: hidden;
	}

	.item-wrap {
		margin-top: 16rpx;
		background: white;

		.extra {
			padding: 0 24rpx 12rpx;
			font-size: $im-font-size-smaller;
			color: $im-text-color-light;
		}

		&.apply {
			padding-top: 20rpx;

			.apply-info {
				padding: 0 32rpx;

				.line {
					font-size: $im-font-size-small;
					line-height: 1.8;

					.label {
						display: inline-block;
						width: 150rpx;
						color: $im-text-color-lighter;
					}
				}
			}

			.report-house {
				display: flex;
				align-items: center;
				padding: 0 32rpx 12rpx;

				.report-cover {
					width: 100rpx;
					height: 100rpx;
					border-radius: 8rpx;
					flex-shrink: 0;
				}

				.report-title {
					flex: 1;
					margin-left: 20rpx;
					font-size: $im-font-size;
					font-weight: 600;
					overflow: hidden;
					white-space: nowrap;
					text-overflow: ellipsis;
				}
			}

			.report-images {
				display: flex;
				gap: 12rpx;
				padding: 12rpx 32rpx;

				.report-image {
					width: 160rpx;
					height: 160rpx;
					border-radius: 8rpx;
				}
			}

			.proof-image {
				margin: 12rpx 32rpx;
				width: 300rpx;
				height: 220rpx;
				border-radius: 12rpx;
			}
		}

		.actions {
			display: flex;
			justify-content: flex-end;
			padding: 16rpx 24rpx;
			border-top: 1rpx solid $im-border;

			.action {
				margin-left: 40rpx;
				font-size: $im-font-size-small;
				color: $im-color-primary;

				&.danger {
					color: $im-color-danger;
				}
			}
		}
	}
}
</style>
