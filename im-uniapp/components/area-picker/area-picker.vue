<template>
	<picker mode="multiSelector" :range="columns" :value="indexes" @columnchange="onColumnChange" @change="onChange"
		@cancel="reset()">
		<slot></slot>
	</picker>
</template>

<script>
import AREA from '@/common/area.js'

const ALL = '不限';

export default {
	name: 'area-picker',
	props: {
		province: { type: String, default: '' },
		city: { type: String, default: '' },
		district: { type: String, default: '' },
		// 搜索场景允许"不限",发布场景必须选到区县
		allowAll: { type: Boolean, default: false }
	},
	data() {
		return {
			columns: [[], [], []],
			indexes: [0, 0, 0]
		}
	},
	created() {
		this.reset();
	},
	watch: {
		province() { this.reset(); },
		city() { this.reset(); },
		district() { this.reset(); }
	},
	methods: {
		provinceList() {
			const list = Object.keys(AREA);
			return this.allowAll ? [ALL].concat(list) : list;
		},
		cityList(province) {
			const list = AREA[province] ? Object.keys(AREA[province]) : [];
			return this.allowAll ? [ALL].concat(list) : list;
		},
		districtList(province, city) {
			const list = AREA[province] && AREA[province][city] ? AREA[province][city] : [];
			return this.allowAll ? [ALL].concat(list) : list;
		},
		indexOf(list, value) {
			const idx = list.indexOf(value);
			return idx < 0 ? 0 : idx;
		},
		reset() {
			const provinces = this.provinceList();
			const pi = this.indexOf(provinces, this.province);
			const cities = this.cityList(provinces[pi]);
			const ci = this.indexOf(cities, this.city);
			const districts = this.districtList(provinces[pi], cities[ci]);
			const di = this.indexOf(districts, this.district);
			this.columns = [provinces, cities, districts];
			this.indexes = [pi, ci, di];
		},
		onColumnChange(e) {
			const col = e.detail.column;
			const idx = e.detail.value;
			const indexes = this.indexes.slice();
			const columns = this.columns.slice();
			indexes[col] = idx;
			if (col == 0) {
				columns[1] = this.cityList(columns[0][idx]);
				indexes[1] = 0;
			}
			if (col <= 1) {
				columns[2] = this.districtList(columns[0][indexes[0]], columns[1][indexes[1]]);
				indexes[2] = 0;
			}
			this.columns = columns;
			this.indexes = indexes;
		},
		onChange(e) {
			const v = e.detail.value;
			const pick = (col) => {
				const s = this.columns[col][v[col]] || '';
				return s == ALL ? '' : s;
			}
			const province = pick(0);
			const city = province ? pick(1) : '';
			const district = city ? pick(2) : '';
			this.$emit('change', { province, city, district });
		}
	}
}
</script>
