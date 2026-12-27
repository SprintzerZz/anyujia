<template>
	<view class="btn-bar" :class="type">
		<text v-if="icon" class="icon iconfont" :class="icon"></text>
		<text class="title">{{ title }}</text>
	</view>
</template>

<script>
export default {
	name: "btn-bar",
	props: {
		title: {
			type: String,
			required: true
		},
		icon: {
			type: String,
			required: false
		},
		type: {
			type: String,
			default: "normal"
		}
	}
}

</script>

<style lang="scss" scoped>
.btn-bar {
	height: 96rpx;
	background-color: #ffffff;
	display: flex;
	align-items: center;
	justify-content: center;
	color: $im-text-color;
	transition: background-color 0.14s ease;

	&:active {
		background-color: $im-bg;
	}

	.icon {
		font-size: 36rpx;
		font-weight: 500;
		margin-right: 12rpx;
	}

	.title {
		font-size: $im-font-size;
		font-weight: 500;
	}

	&.primary {
		color: $im-color-primary;
	}

	&.danger {
		color: $im-color-danger;
	}
}
</style>
