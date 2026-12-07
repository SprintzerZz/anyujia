<template>
	<view class="page mine-blacklist">
		<nav-bar back>黑名单</nav-bar>
		<scroll-view class="content" scroll-y="true">
			<view v-for="u in users" :key="u.userId" class="item">
				<view class="user" @click="onOpenUser(u)">
					<head-image :id="u.userId" :name="u.nickName" :url="u.headImage" :size="80"></head-image>
					<text class="nick-name">{{ u.nickName || '未知用户' }}</text>
				</view>
				<text class="remove" @click="onRemove(u)">移出</text>
			</view>
			<no-data-tip v-if="!loading && users.length == 0" tip="黑名单为空"></no-data-tip>
		</scroll-view>
	</view>
</template>

<script>
export default {
	data() {
		return {
			users: [],
			loading: false
		}
	},
	methods: {
		load() {
			this.loading = true;
			this.$http({
				url: '/blacklist/list',
				method: 'GET'
			}).then((users) => {
				this.users = users || [];
			}).finally(() => {
				this.loading = false;
			})
		},
		onOpenUser(u) {
			uni.navigateTo({
				url: '/pages/common/user-info?id=' + u.userId
			})
		},
		onRemove(u) {
			this.$http({
				url: '/blacklist/remove/' + u.userId,
				method: 'DELETE'
			}).then(() => {
				this.users = this.users.filter(item => item.userId != u.userId);
				uni.showToast({
					title: '已移出黑名单',
					icon: 'none'
				})
			})
		}
	},
	onShow() {
		this.load();
	}
}
</script>

<style scoped lang="scss">
.mine-blacklist {
	display: flex;
	flex-direction: column;

	.content {
		flex: 1;
		height: 0;
	}

	.item {
		display: flex;
		align-items: center;
		justify-content: space-between;
		padding: 20rpx 32rpx;
		background: white;
		border-bottom: 1px solid $im-border-light;

		.user {
			display: flex;
			align-items: center;
			flex: 1;
			overflow: hidden;

			.nick-name {
				margin-left: 24rpx;
				font-size: $im-font-size;
				color: $im-text-color;
				overflow: hidden;
				text-overflow: ellipsis;
				white-space: nowrap;
			}
		}

		.remove {
			padding: 8rpx 24rpx;
			font-size: $im-font-size-small;
			color: $im-color-primary;
			border: 1px solid $im-color-primary;
			border-radius: 8rpx;
		}
	}
}
</style>
