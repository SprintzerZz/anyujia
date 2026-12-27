<template>
	<view class="page house-edit">
		<nav-bar back>{{ form.id ? '编辑房源' : '发布房源' }}</nav-bar>
		<scroll-view class="content" scroll-y="true">
			<view class="group-title">房源图片(第一张为封面,最多9张)</view>
			<view class="images">
				<view v-for="(img, idx) in form.images" :key="img.url" class="image-item">
					<image class="image" :src="img.thumbUrl" mode="aspectFill" @click="onPreviewImage(idx)"></image>
					<view v-if="idx == 0" class="cover-tag">封面</view>
					<view class="remove" @click.stop="onRemoveImage(idx)">×</view>
				</view>
				<image-upload v-if="form.images.length + uploading < 9" :maxCount="9 - form.images.length - uploading"
					:isPermanent="true" :onBefore="onBeforeUpload" :onSuccess="onUploadSuccess" :onError="onUploadError">
					<view class="image-add">{{ uploading > 0 ? '上传中' : '+' }}</view>
				</image-upload>
			</view>
			<view class="group-title">基本信息</view>
			<view class="form">
				<view class="form-item">
					<view class="label">标题</view>
					<input class="input" maxlength="64" v-model="form.title" placeholder="如:地铁口精装两居室" />
				</view>
				<view class="form-item">
					<view class="label">出租方式</view>
					<radio-group class="radio-group" @change="onRentTypeChange">
						<radio class="radio" :value="1" :checked="form.rentType == 1">整租</radio>
						<radio class="radio" :value="2" :checked="form.rentType == 2">合租</radio>
					</radio-group>
				</view>
				<view class="form-item">
					<view class="label">月租金(元)</view>
					<input class="input" type="number" v-model="form.price" placeholder="请输入月租金" />
				</view>
				<view class="form-item">
					<view class="label">付款方式</view>
					<input class="input" maxlength="32" v-model="form.payType" placeholder="如:押一付三" />
				</view>
				<view class="form-item">
					<view class="label">户型</view>
					<view class="layout">
						<input class="layout-input" type="number" v-model="form.rooms" />室
						<input class="layout-input" type="number" v-model="form.halls" />厅
						<input class="layout-input" type="number" v-model="form.baths" />卫
					</view>
				</view>
				<view class="form-item">
					<view class="label">面积(㎡)</view>
					<input class="input" type="digit" v-model="form.area" placeholder="请输入面积" />
				</view>
				<view class="form-item">
					<view class="label">楼层</view>
					<input class="input" maxlength="32" v-model="form.floor" placeholder="如:8/18层" />
				</view>
				<view class="form-item">
					<view class="label">朝向</view>
					<input class="input" maxlength="16" v-model="form.orientation" placeholder="如:南北通透" />
				</view>
			</view>
			<view class="group-title">位置</view>
			<view class="form">
				<area-picker class="form-item-picker" :province="form.province" :city="form.city"
					:district="form.district" @change="onAreaChange">
					<view class="form-item">
						<view class="label">所在地区</view>
						<view class="input" :class="{ placeholder: !form.district }">
							{{ form.district ? areaText : '请选择省/市/区' }} ›
						</view>
					</view>
				</area-picker>
				<view class="form-item">
					<view class="label">小区</view>
					<input class="input" maxlength="64" v-model="form.community" placeholder="请输入小区名称" />
				</view>
				<view class="form-item" @click="onChooseLocation()">
					<view class="label">地图位置</view>
					<view class="input" :class="{ placeholder: !hasLocation }">
						{{ hasLocation ? (locationName || '已选择') : '在地图上选择房源位置' }} ›
					</view>
				</view>
				<view class="form-item">
					<view class="label">详细地址</view>
					<input class="input" maxlength="255" v-model="form.address" placeholder="选填" />
				</view>
			</view>
			<view class="group-title">配套设施</view>
			<view class="facilities">
				<text v-for="f in FACILITIES" :key="f" class="facility" :class="{ active: facilitySet.includes(f) }"
					@click="onToggleFacility(f)">{{ f }}</text>
			</view>
			<view class="group-title">房源描述</view>
			<view class="form">
				<textarea class="description" maxlength="2048" v-model="form.description"
					placeholder="介绍一下房源的亮点、周边交通、入住要求等"></textarea>
			</view>
			<button type="primary" class="bottom-btn" :disabled="submitting" @click="onSubmit()">
				{{ form.id ? '保存并重新提交审核' : '提交审核' }}
			</button>
		</scroll-view>
	</view>
</template>

<script>
import { FACILITIES, RENT_TYPE } from '@/common/house.js'

// 回填表单时保持数值类型的字段,其余数值转字符串以适配 input
const NUMERIC_KEYS = ['id', 'rentType', 'longitude', 'latitude'];

export default {
	data() {
		return {
			FACILITIES,
			uploading: 0,
			submitting: false,
			facilitySet: [],
			locationName: '',
			form: {
				id: null,
				title: '',
				rentType: RENT_TYPE.WHOLE,
				price: '',
				payType: '',
				rooms: '1',
				halls: '1',
				baths: '1',
				area: '',
				floor: '',
				orientation: '',
				province: '',
				city: '',
				district: '',
				community: '',
				address: '',
				longitude: null,
				latitude: null,
				description: '',
				images: []
			}
		}
	},
	methods: {
		onAreaChange(area) {
			this.form.province = area.province;
			this.form.city = area.city;
			this.form.district = area.district;
		},
		onChooseLocation() {
			const options = {};
			if (this.hasLocation) {
				options.latitude = Number(this.form.latitude);
				options.longitude = Number(this.form.longitude);
			}
			uni.chooseLocation(Object.assign(options, {
				success: (res) => {
					this.form.longitude = Number(res.longitude.toFixed(6));
					this.form.latitude = Number(res.latitude.toFixed(6));
					this.locationName = res.name || res.address || '';
					if (!this.form.address && res.address) {
						this.form.address = res.address.substring(0, 255);
					}
				},
				fail: (e) => {
					if (e.errMsg && e.errMsg.indexOf('cancel') < 0) {
						this.toast('无法打开地图,请检查定位权限或地图Key配置');
					}
				}
			}));
		},
		onRentTypeChange(e) {
			this.form.rentType = Number(e.detail.value);
		},
		onToggleFacility(f) {
			const idx = this.facilitySet.indexOf(f);
			if (idx >= 0) {
				this.facilitySet.splice(idx, 1);
			} else {
				this.facilitySet.push(f);
			}
		},
		onBeforeUpload() {
			this.uploading++;
			return true;
		},
		onUploadSuccess(file, res) {
			this.uploading--;
			if (this.form.images.length >= 9) {
				return;
			}
			this.form.images.push({
				url: res.data.originUrl,
				thumbUrl: res.data.thumbUrl
			});
		},
		onUploadError() {
			this.uploading--;
		},
		onRemoveImage(idx) {
			this.form.images.splice(idx, 1);
		},
		onPreviewImage(idx) {
			uni.previewImage({
				current: idx,
				urls: this.form.images.map(i => i.url)
			})
		},
		toast(title) {
			uni.showToast({ title, icon: 'none' });
		},
		validForm() {
			const f = this.form;
			if (f.images.length == 0) {
				this.toast('请至少上传一张房源图片');
				return false;
			}
			if (this.uploading > 0) {
				this.toast('图片正在上传,请稍候');
				return false;
			}
			if (!f.title.trim()) {
				this.toast('请输入标题');
				return false;
			}
			if (!(Number(f.price) > 0)) {
				this.toast('请输入正确的租金');
				return false;
			}
			if (!(Number(f.area) >= 1)) {
				this.toast('请输入正确的面积');
				return false;
			}
			if (!f.province || !f.city || !f.district) {
				this.toast('请选择所在地区');
				return false;
			}
			if (!this.hasLocation) {
				this.toast('请在地图上选择房源位置');
				return false;
			}
			if (!f.community.trim()) {
				this.toast('请输入小区名称');
				return false;
			}
			return true;
		},
		async onSubmit() {
			if (!this.validForm()) {
				return;
			}
			const data = Object.assign({}, this.form, {
				price: Number(this.form.price),
				area: Number(this.form.area),
				rooms: Number(this.form.rooms) || 0,
				halls: Number(this.form.halls) || 0,
				baths: Number(this.form.baths) || 0,
				facilities: this.facilitySet.join(',')
			});
			this.submitting = true;
			try {
				await this.$http({
					url: data.id ? '/house/modify' : '/house/publish',
					method: data.id ? 'PUT' : 'POST',
					data: data
				});
				uni.showToast({
					title: '已提交,等待管理员审核',
					icon: 'none'
				});
				setTimeout(() => {
					if (data.id || this.fromList) {
						uni.navigateBack();
					} else {
						uni.redirectTo({ url: '/pages/house/house-mine' });
					}
				}, 800);
			} finally {
				this.submitting = false;
			}
		},
		loadHouse(id) {
			this.$http({
				url: '/house/find/' + id,
				method: 'GET'
			}).then((h) => {
				Object.keys(this.form).forEach(key => {
					if (key == 'images') {
						this.form.images = (h.images || []).map(i => ({ url: i.url, thumbUrl: i.thumbUrl }));
					} else if (h[key] !== null && h[key] !== undefined) {
						this.form[key] = typeof h[key] == 'number' && !NUMERIC_KEYS.includes(key) ? String(h[key]) : h[key];
					}
				});
				this.facilitySet = h.facilities ? h.facilities.split(',').filter(f => f) : [];
				if (this.hasLocation) {
					this.locationName = h.community;
				}
			})
		}
	},
	computed: {
		hasLocation() {
			return this.form.longitude !== null && this.form.latitude !== null;
		},
		areaText() {
			const f = this.form;
			// 直辖市省、市同名,只显示一次
			const parts = f.province == f.city ? [f.city, f.district] : [f.province, f.city, f.district];
			return parts.filter(p => p).join(' ');
		}
	},
	onLoad(options) {
		this.fromList = options.from === "list";
		if (options.id) {
			this.loadHouse(options.id);
		}
	}
}
</script>

<style scoped lang="scss">
.house-edit {
	.content {
		height: 100%;
	}

	.group-title {
		padding: 24rpx 40rpx 12rpx;
		font-size: $im-font-size-smaller;
		color: $im-text-color-lighter;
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

			.cover-tag {
				position: absolute;
				left: 0;
				bottom: 0;
				padding: 2rpx 12rpx;
				font-size: $im-font-size-smaller-extra;
				color: white;
				background: rgba(0, 0, 0, 0.5);
				border-radius: 0 12rpx 0 12rpx;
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

			.radio-group {
				flex: 1;
				text-align: right;

				.radio {
					margin-left: 50rpx;
				}
			}

			.layout {
				flex: 1;
				display: flex;
				justify-content: flex-end;
				align-items: center;
				font-size: $im-font-size-small;

				.layout-input {
					width: 70rpx;
					text-align: center;
					border-bottom: 1rpx solid $im-border-lighter;
					margin: 0 8rpx;
				}
			}
		}

		.description {
			width: 100%;
			box-sizing: border-box;
			padding: 24rpx 40rpx;
			min-height: 240rpx;
			font-size: $im-font-size-small;
		}
	}

	.facilities {
		display: flex;
		flex-wrap: wrap;
		gap: 16rpx;
		padding: 24rpx 40rpx;
		background: white;

		.facility {
			padding: 8rpx 24rpx;
			border-radius: 8rpx;
			font-size: $im-font-size-smaller;
			color: $im-text-color-light;
			background: $im-bg;

			&.active {
				color: white;
				background: $im-color-primary;
			}
		}
	}
}
</style>
