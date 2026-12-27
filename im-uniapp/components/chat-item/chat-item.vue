<template>
	<view class="chat-item" :class="active ? 'active' : ''">
		<!--rich-text中的表情包会屏蔽事件，所以这里用一个遮罩层捕获点击事件 -->
		<view class="mask" @tap="showChatBox()"></view>
		<view class="left">
			<head-image :id="conversation.targetId" :url="conversation.headImage" :name="conversation.showName"
				:online="online"></head-image>
		</view>
		<view class="chat-right">
			<view class="chat-name">
				<view class="chat-name-text">
					<view>{{ conversation.showName }}</view>
				</view>
				<view class="chat-time">{{ $date.toTimeText(conversation.lastSendTime, true) }}</view>
			</view>
			<view class="chat-content">
				<view class="chat-at-text">{{ atText }}</view>
				<view class="chat-send-name" v-if="isShowSendName">{{ conversation.sendNickName + ':&nbsp;' }}</view>
				<rich-text class="chat-content-text" :nodes="nodesText"></rich-text>
				<view v-if="conversation.isDnd" class="icon iconfont icon-dnd"></view>
				<uni-badge v-else-if="conversation.unreadCount > 0" class="chat-unread" :max-num="99"
					:text="conversation.unreadCount" />
			</view>
			<view v-if="conversation.isTop" class="chat-top">
				<text class="icon iconfont icon-top-message"></text>
			</view>
		</view>
	</view>
</template>

<script>
import { friendStore } from '@/store/stores.js'
export default {
	name: "chatItem",
	data() {
		return {}
	},
	props: {
		conversation: {
			type: Object
		},
		active: {
			type: Boolean,
			default: false
		}
	},
	methods: {
		showChatBox() {
			uni.navigateTo({
				url: "/pages/chat/chat-box?convKey=" + this.conversation.key
			})
		}
	},
	computed: {
		isShowSendName() {
			return this.conversation.sendNickName;
		},
		atText() {
			if (this.conversation.atMe) {
				return "[有人@我]"
			} else if (this.conversation.atAll) {
				return "[@全体成员]"
			}
			return "";
		},
		nodesText() {
			let text = this.$str.html2Escape(this.conversation.lastContent);
			return this.$emo.transform(text, 'emoji-small')
		},
		online() {
			if (this.isPrivate) {
				const friend = friendStore.findFriend(this.conversation.targetId);
				return friend && friend.online;
			}
			return false;
		},
		isPrivate() {
			return this.$enums.CONVERSATION_TYPE.PRIVATE == this.conversation.type
		},
		isGroup() {
			return this.$enums.CONVERSATION_TYPE.GROUP == this.conversation.type
		},
	}
}

</script>

<style scoped lang="scss">
.chat-item {
	height: 144rpx;
	display: flex;
	position: relative;
	padding: 0 0 0 32rpx;
	align-items: center;
	background: #ffffff;
	white-space: nowrap;
	box-sizing: border-box;
	transition: background-color 0.14s ease;

	&:active,
	&.active {
		background: $im-bg;
	}

	.mask {
		position: absolute;
		width: 100%;
		height: 100%;
		left: 0;
		right: 0;
		z-index: 99;
	}

	.left {
		position: relative;
		display: flex;
		justify-content: center;
		align-items: center;
		width: 104rpx;
		height: 104rpx;
		flex-shrink: 0;
	}

	.chat-right {
		flex: 1;
		height: 100%;
		display: flex;
		flex-direction: column;
		justify-content: center;
		overflow: hidden;
		margin-left: 24rpx;
		padding-right: 32rpx;
		text-align: left;
		box-sizing: border-box;
		border-bottom: 1rpx solid $im-border-light;

		.chat-name {
			display: flex;
			align-items: baseline;
			overflow: hidden;

			.chat-name-text {
				flex: 1;
				font-size: $im-font-size-large;
				font-weight: 600;
				color: $im-text-color;
				line-height: 1.25;
				white-space: nowrap;
				overflow: hidden;
				display: flex;
				align-items: center;
			}

			.chat-time {
				font-size: 24rpx;
				color: $im-text-color-lighter;
				text-align: right;
				white-space: nowrap;
				overflow: hidden;
				margin-left: 16rpx;
				min-width: 80rpx;
				flex-shrink: 0;
				font-variant-numeric: tabular-nums;
			}
		}

		.chat-content {
			display: flex;
			font-size: $im-font-size-small;
			color: $im-text-color-light;
			margin-top: 8rpx;
			align-items: center;
			line-height: 1.35;
			min-height: 36rpx;

			.chat-at-text {
				color: $im-color-danger;
			}

			.chat-send-name {
				font-size: $im-font-size-small;
			}

			.chat-content-text {
				flex: 1;
				white-space: nowrap;
				overflow: hidden;
				text-overflow: ellipsis;
			}

			.chat-unread {
				margin-left: 24rpx;
			}

			.icon {
				margin-left: 24rpx;
				font-size: $im-font-size;
			}
		}

		.chat-top {
			position: absolute;
			top: 0;
			right: 0;
			width: 32rpx;
			height: 32rpx;
			background: $im-color-primary;
			clip-path: polygon(0% 0%, 100% 100%, 100% 0%);

			.icon {
				position: absolute;
				top: 2rpx;
				right: 0;
				color: #ffffff;
				text-align: right;
				font-size: 18rpx;
			}
		}
	}
}
</style>
