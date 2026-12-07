<template>
  <div class="rent-admin-page">
    <div class="page-header">
      <span class="page-title">租房管理后台</span>
      <el-button v-if="isAdmin" :icon="Refresh" size="small" @click="refreshCurrent">刷新</el-button>
    </div>
    <div v-if="!userLoaded" class="page-tip">加载中...</div>
    <div v-else-if="!isAdmin" class="page-tip">
      <el-result icon="warning" title="无权限" sub-title="仅管理员可访问租房管理后台">
        <template #extra>
          <el-button type="primary" @click="goHome">返回首页</el-button>
        </template>
      </el-result>
    </div>
    <div v-else class="page-body">
      <el-tabs v-model="activeTab" class="admin-tabs" @tab-change="onTabChange">
        <el-tab-pane name="stats" label="数据统计">
          <div v-loading="statsLoading" class="stats-pane">
            <div class="metric-grid">
              <el-card v-for="item in metricItems" :key="item.label" shadow="hover" class="metric-card">
                <el-statistic :title="item.label" :value="item.value" :precision="item.precision ?? 0" />
              </el-card>
            </div>
            <div class="chart-row">
              <el-card shadow="never" class="chart-card trend-card">
                <template #header>
                  <div class="card-header">
                    <span>近7天新增趋势</span>
                    <div class="legend">
                      <span class="legend-item"><i class="dot houses" />房源</span>
                      <span class="legend-item"><i class="dot appointments" />预约</span>
                      <span class="legend-item"><i class="dot contracts" />合同</span>
                    </div>
                  </div>
                </template>
                <div v-if="trend.length" class="trend-chart">
                  <div v-for="day in trend" :key="day.date" class="trend-day">
                    <div class="bars">
                      <div class="bar houses" :style="{ height: barHeight(day.houses) }" :title="`房源 ${day.houses}`">
                        <span class="bar-value">{{ day.houses }}</span>
                      </div>
                      <div class="bar appointments" :style="{ height: barHeight(day.appointments) }" :title="`预约 ${day.appointments}`">
                        <span class="bar-value">{{ day.appointments }}</span>
                      </div>
                      <div class="bar contracts" :style="{ height: barHeight(day.contracts) }" :title="`合同 ${day.contracts}`">
                        <span class="bar-value">{{ day.contracts }}</span>
                      </div>
                    </div>
                    <div class="day-label">{{ day.date.slice(5) }}</div>
                  </div>
                </div>
                <el-empty v-else description="暂无数据" :image-size="80" />
              </el-card>
              <el-card shadow="never" class="chart-card city-card">
                <template #header>
                  <div class="card-header">
                    <span>在架房源城市排行</span>
                    <span class="rating">平均评分 <b>{{ ratingText }}</b></span>
                  </div>
                </template>
                <div v-if="topCities.length" class="city-list">
                  <div v-for="(item, index) in topCities" :key="item.city" class="city-item">
                    <span class="city-rank">{{ index + 1 }}</span>
                    <span class="city-name" :title="item.city">{{ item.city || '未知' }}</span>
                    <div class="city-bar-wrap">
                      <div class="city-bar" :style="{ width: cityWidth(item.count) }" />
                    </div>
                    <span class="city-count">{{ item.count }}</span>
                  </div>
                </div>
                <el-empty v-else description="暂无数据" :image-size="80" />
              </el-card>
            </div>
          </div>
        </el-tab-pane>

        <el-tab-pane name="house">
          <template #label>
            <el-badge :value="stats?.housePending ?? 0" :hidden="!stats?.housePending" :max="99" class="tab-badge">房源审核</el-badge>
          </template>
          <el-table v-loading="house.loading" :data="house.records" border stripe height="100%" class="admin-table">
            <el-table-column label="封面" width="100" align="center">
              <template #default="{ row }">
                <el-image
                  v-if="row.coverImage"
                  :src="row.coverImage"
                  :preview-src-list="[row.coverImage]"
                  preview-teleported
                  fit="cover"
                  class="thumb" />
                <span v-else class="muted">无</span>
              </template>
            </el-table-column>
            <el-table-column prop="title" label="标题" min-width="160" show-overflow-tooltip />
            <el-table-column label="位置" min-width="160" show-overflow-tooltip>
              <template #default="{ row }">{{ houseLocation(row) }}</template>
            </el-table-column>
            <el-table-column label="户型" width="150">
              <template #default="{ row }">{{ houseLayout(row) }}</template>
            </el-table-column>
            <el-table-column label="租金" width="100">
              <template #default="{ row }">{{ row.price != null ? `${row.price}元/月` : '-' }}</template>
            </el-table-column>
            <el-table-column prop="landlordNickName" label="房东" width="110" show-overflow-tooltip />
            <el-table-column label="提交时间" width="160">
              <template #default="{ row }">{{ formatTime(row.createdTime) }}</template>
            </el-table-column>
            <el-table-column label="操作" width="190" fixed="right" align="center">
              <template #default="{ row }">
                <el-button link type="primary" @click="openHouseDetail(row)">详情</el-button>
                <el-button link type="success" @click="onApproveHouse(row)">通过</el-button>
                <el-button link type="danger" @click="onRejectHouse(row)">驳回</el-button>
              </template>
            </el-table-column>
          </el-table>
          <el-pagination
            v-model:current-page="house.pageNo"
            :page-size="pageSize"
            :total="house.total"
            layout="total, prev, pager, next"
            class="pager"
            @current-change="loadHouses" />
        </el-tab-pane>

        <el-tab-pane name="landlord">
          <template #label>
            <el-badge :value="stats?.applyPending ?? 0" :hidden="!stats?.applyPending" :max="99" class="tab-badge">房东认证</el-badge>
          </template>
          <el-table v-loading="apply.loading" :data="apply.records" border stripe height="100%" class="admin-table">
            <el-table-column prop="nickName" label="用户昵称" min-width="110" show-overflow-tooltip />
            <el-table-column prop="realName" label="真实姓名" width="110" />
            <el-table-column prop="phone" label="联系电话" width="130" />
            <el-table-column prop="idCardNo" label="身份证号" min-width="170" />
            <el-table-column label="证明材料" width="110" align="center">
              <template #default="{ row }">
                <el-image
                  v-if="row.proofImage"
                  :src="row.proofImage"
                  :preview-src-list="[row.proofImage]"
                  preview-teleported
                  fit="cover"
                  class="thumb" />
                <span v-else class="muted">无</span>
              </template>
            </el-table-column>
            <el-table-column label="申请时间" width="160">
              <template #default="{ row }">{{ formatTime(row.createdTime) }}</template>
            </el-table-column>
            <el-table-column label="操作" width="140" fixed="right" align="center">
              <template #default="{ row }">
                <el-button link type="success" @click="onApproveApply(row)">通过</el-button>
                <el-button link type="danger" @click="onRejectApply(row)">驳回</el-button>
              </template>
            </el-table-column>
          </el-table>
          <el-pagination
            v-model:current-page="apply.pageNo"
            :page-size="pageSize"
            :total="apply.total"
            layout="total, prev, pager, next"
            class="pager"
            @current-change="loadApplies" />
        </el-tab-pane>

        <el-tab-pane name="report">
          <template #label>
            <el-badge :value="stats?.reportPending ?? 0" :hidden="!stats?.reportPending" :max="99" class="tab-badge">举报处理</el-badge>
          </template>
          <div class="filter-bar">
            <el-radio-group v-model="reportStatus" size="small" @change="onReportStatusChange">
              <el-radio-button :value="0">待处理</el-radio-button>
              <el-radio-button :value="1">已下架</el-radio-button>
              <el-radio-button :value="2">不成立</el-radio-button>
              <el-radio-button :value="-1">全部</el-radio-button>
            </el-radio-group>
          </div>
          <el-table v-loading="report.loading" :data="report.records" border stripe height="100%" class="admin-table">
            <el-table-column label="房源" min-width="200">
              <template #default="{ row }">
                <div class="house-cell">
                  <el-image
                    v-if="row.houseCover"
                    :src="row.houseCover"
                    :preview-src-list="[row.houseCover]"
                    preview-teleported
                    fit="cover"
                    class="thumb small" />
                  <div class="house-cell-text">
                    <div class="ellipsis" :title="row.houseTitle">{{ row.houseTitle || '-' }}</div>
                    <div class="muted">
                      房东：{{ row.landlordNickName || '-' }}
                      <el-tag size="small" :type="houseStatusTag(row.houseStatus)">{{ houseStatusText(row.houseStatus) }}</el-tag>
                    </div>
                  </div>
                </div>
              </template>
            </el-table-column>
            <el-table-column prop="reporterNickName" label="举报人" width="110" show-overflow-tooltip />
            <el-table-column prop="reasonText" label="举报原因" width="120" show-overflow-tooltip />
            <el-table-column prop="description" label="描述" min-width="160" show-overflow-tooltip />
            <el-table-column label="证据" width="150">
              <template #default="{ row }">
                <div v-if="row.images?.length" class="evidence">
                  <el-image
                    v-for="(img, i) in row.images"
                    :key="img"
                    :src="img"
                    :preview-src-list="row.images"
                    :initial-index="i"
                    preview-teleported
                    fit="cover"
                    class="thumb small" />
                </div>
                <span v-else class="muted">无</span>
              </template>
            </el-table-column>
            <el-table-column label="举报时间" width="160">
              <template #default="{ row }">{{ formatTime(row.createdTime) }}</template>
            </el-table-column>
            <el-table-column label="状态" width="150">
              <template #default="{ row }">
                <el-tag size="small" :type="reportStatusTag(row.status)">{{ reportStatusText(row.status) }}</el-tag>
                <div v-if="row.handleResult" class="muted ellipsis" :title="row.handleResult">{{ row.handleResult }}</div>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="170" fixed="right" align="center">
              <template #default="{ row }">
                <template v-if="row.status === 0">
                  <el-button link type="danger" @click="onHandleReport(row, true)">属实下架</el-button>
                  <el-button link type="info" @click="onHandleReport(row, false)">举报不成立</el-button>
                </template>
                <span v-else class="muted">已处理</span>
              </template>
            </el-table-column>
          </el-table>
          <el-pagination
            v-model:current-page="report.pageNo"
            :page-size="pageSize"
            :total="report.total"
            layout="total, prev, pager, next"
            class="pager"
            @current-change="loadReports" />
        </el-tab-pane>
      </el-tabs>
    </div>

    <el-drawer v-model="detailVisible" title="房源详情" size="520px" append-to-body>
      <div v-loading="detailLoading" class="house-detail">
        <template v-if="detail">
          <h3 class="detail-title">{{ detail.title }}</h3>
          <div v-if="detailImages.length" class="detail-images">
            <el-image
              v-for="(img, i) in detailImages"
              :key="img.url + i"
              :src="img.thumbUrl || img.url"
              :preview-src-list="detailImages.map((m) => m.url)"
              :initial-index="i"
              preview-teleported
              fit="cover"
              class="detail-image" />
          </div>
          <el-descriptions :column="2" border size="small" class="detail-desc">
            <el-descriptions-item label="位置" :span="2">{{ houseLocation(detail) }}</el-descriptions-item>
            <el-descriptions-item label="详细地址" :span="2">{{ detail.address || '-' }}</el-descriptions-item>
            <el-descriptions-item label="出租方式">{{ rentTypeText(detail.rentType) }}</el-descriptions-item>
            <el-descriptions-item label="户型">{{ houseLayout(detail) }}</el-descriptions-item>
            <el-descriptions-item label="面积">{{ detail.area != null ? `${detail.area}㎡` : '-' }}</el-descriptions-item>
            <el-descriptions-item label="楼层">{{ detail.floor || '-' }}</el-descriptions-item>
            <el-descriptions-item label="朝向">{{ detail.orientation || '-' }}</el-descriptions-item>
            <el-descriptions-item label="租金">{{ detail.price != null ? `${detail.price}元/月` : '-' }}</el-descriptions-item>
            <el-descriptions-item label="付款方式">{{ detail.payType || '-' }}</el-descriptions-item>
            <el-descriptions-item label="房东">{{ detail.landlordNickName || '-' }}</el-descriptions-item>
            <el-descriptions-item label="配套设施" :span="2">
              <template v-if="facilityList.length">
                <el-tag v-for="f in facilityList" :key="f" size="small" class="facility-tag">{{ f }}</el-tag>
              </template>
              <span v-else>-</span>
            </el-descriptions-item>
          </el-descriptions>
          <div class="detail-section-title">房源描述</div>
          <div class="detail-description">{{ detail.description || '暂无描述' }}</div>
        </template>
      </div>
      <template v-if="detail && detail.status === 0" #footer>
        <el-button type="danger" @click="onRejectHouse(detail)">驳回</el-button>
        <el-button type="primary" @click="onApproveHouse(detail)">通过</el-button>
      </template>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue';
import { useRouter } from 'vue-router';
import { storeToRefs } from 'pinia';
import { ElMessage, ElMessageBox } from 'element-plus';
import { Refresh } from '@element-plus/icons-vue';
import { useUserStore } from '@/stores/user';
import {
  findHouse,
  getRentStats,
  handleReport,
  listLandlordApply,
  listPendingHouse,
  listReport,
  reviewHouse,
  reviewLandlordApply
} from '@/api/rentAdmin';
import type { HouseImageVO, HouseReportVO, HouseVO, LandlordApplyVO, RentStatsVO } from '@/api/rentAdmin/types';

type TabName = 'stats' | 'house' | 'landlord' | 'report';
type TagType = 'success' | 'warning' | 'info' | 'danger' | 'primary';

interface PageState<T> {
  loading: boolean;
  pageNo: number;
  total: number;
  records: T[];
}

const router = useRouter();
const userStore = useUserStore();
const { userInfo } = storeToRefs(userStore);
const userLoaded = computed(() => !!userInfo.value.id);
const isAdmin = computed(() => !!userInfo.value.isAdmin);

const pageSize = 10;
const activeTab = ref<TabName>('stats');
const stats = ref<RentStatsVO>();
const statsLoading = ref(false);

const house = reactive<PageState<HouseVO>>({ loading: false, pageNo: 1, total: 0, records: [] });
const apply = reactive<PageState<LandlordApplyVO>>({ loading: false, pageNo: 1, total: 0, records: [] });
const report = reactive<PageState<HouseReportVO>>({ loading: false, pageNo: 1, total: 0, records: [] });
const reportStatus = ref(0);

const detailVisible = ref(false);
const detailLoading = ref(false);
const detail = ref<HouseVO>();

const metricItems = computed(() => {
  const s = stats.value;
  return [
    { label: '用户总数', value: s?.userCount ?? 0 },
    { label: '认证房东', value: s?.landlordCount ?? 0 },
    { label: '房源总数', value: s?.houseTotal ?? 0 },
    { label: '在架房源', value: s?.houseOnline ?? 0 },
    { label: '待审核房源', value: s?.housePending ?? 0 },
    { label: '待审核房东', value: s?.applyPending ?? 0 },
    { label: '待处理举报', value: s?.reportPending ?? 0 },
    { label: '预约总数', value: s?.appointmentTotal ?? 0 },
    { label: '待确认预约', value: s?.appointmentPending ?? 0 },
    { label: '已签合同', value: s?.contractSigned ?? 0 },
    { label: '待签合同', value: s?.contractPending ?? 0 },
    { label: '评价总数', value: s?.reviewCount ?? 0 },
    { label: '平均评分', value: s?.ratingAvg ?? 0, precision: 1 }
  ];
});

const trend = computed(() => stats.value?.trend ?? []);
const topCities = computed(() => stats.value?.topCities ?? []);
const trendMax = computed(() => Math.max(1, ...trend.value.map((d) => Math.max(d.houses, d.appointments, d.contracts))));
const cityMax = computed(() => Math.max(1, ...topCities.value.map((c) => c.count)));
const ratingText = computed(() => {
  const avg = stats.value?.ratingAvg;
  return avg ? avg.toFixed(1) : '-';
});

const detailImages = computed<HouseImageVO[]>(() => {
  const images = detail.value?.images ?? [];
  if (images.length) {
    return images;
  }
  return detail.value?.coverImage ? [{ url: detail.value.coverImage }] : [];
});
const facilityList = computed(() =>
  (detail.value?.facilities || '')
    .split(',')
    .map((f) => f.trim())
    .filter((f) => f)
);

const barHeight = (value: number) => `${Math.round(((value || 0) / trendMax.value) * 100)}%`;
const cityWidth = (value: number) => `${Math.max(2, Math.round(((value || 0) / cityMax.value) * 100))}%`;

const pad = (n: number) => (n < 10 ? `0${n}` : String(n));
const formatTime = (time?: number | string) => {
  if (!time) {
    return '-';
  }
  const d = new Date(time);
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
};

const houseLocation = (h: HouseVO) => [h.city, h.district, h.community].filter((v) => v).join(' ') || '-';
const rentTypeText = (t?: number) => (t === 1 ? '整租' : t === 2 ? '合租' : '-');
const houseLayout = (h: HouseVO) => {
  const layout = `${h.rooms ?? 0}室${h.halls ?? 0}厅${h.baths ?? 0}卫`;
  const type = rentTypeText(h.rentType);
  return type === '-' ? layout : `${type} ${layout}`;
};

const houseStatusText = (s?: number) => ['待审核', '已上架', '已驳回', '已下架'][s ?? -1] ?? '未知';
const houseStatusTag = (s?: number): TagType => (s === 1 ? 'success' : s === 0 ? 'warning' : 'info');
const reportStatusText = (s?: number) => ['待处理', '已下架', '不成立'][s ?? -1] ?? '未知';
const reportStatusTag = (s?: number): TagType => (s === 0 ? 'warning' : s === 1 ? 'danger' : 'info');

const isCancel = (e: unknown) => e === 'cancel' || e === 'close';

const loadStats = async () => {
  statsLoading.value = true;
  try {
    stats.value = await getRentStats();
  } catch {
    // 错误提示由请求拦截器处理
  } finally {
    statsLoading.value = false;
  }
};

const fixPageNo = (state: PageState<unknown>) => {
  // 当前页数据处理完后可能为空，回退到最后一页
  const maxPage = Math.max(1, Math.ceil(state.total / pageSize));
  if (state.pageNo > maxPage) {
    state.pageNo = maxPage;
    return true;
  }
  return false;
};

const loadHouses = async () => {
  house.loading = true;
  try {
    const page = await listPendingHouse(house.pageNo, pageSize);
    house.total = page.total ?? 0;
    house.records = page.records ?? [];
    if (!house.records.length && fixPageNo(house as PageState<unknown>)) {
      await loadHouses();
    }
  } catch {
    // 错误提示由请求拦截器处理
  } finally {
    house.loading = false;
  }
};

const loadApplies = async () => {
  apply.loading = true;
  try {
    const page = await listLandlordApply(0, apply.pageNo, pageSize);
    apply.total = page.total ?? 0;
    apply.records = page.records ?? [];
    if (!apply.records.length && fixPageNo(apply as PageState<unknown>)) {
      await loadApplies();
    }
  } catch {
    // 错误提示由请求拦截器处理
  } finally {
    apply.loading = false;
  }
};

const loadReports = async () => {
  report.loading = true;
  try {
    const status = reportStatus.value >= 0 ? reportStatus.value : undefined;
    const page = await listReport(status, report.pageNo, pageSize);
    report.total = page.total ?? 0;
    report.records = page.records ?? [];
    if (!report.records.length && fixPageNo(report as PageState<unknown>)) {
      await loadReports();
    }
  } catch {
    // 错误提示由请求拦截器处理
  } finally {
    report.loading = false;
  }
};

const loadTab = (tab: TabName) => {
  if (tab === 'stats') {
    void loadStats();
  } else if (tab === 'house') {
    void loadHouses();
  } else if (tab === 'landlord') {
    void loadApplies();
  } else if (tab === 'report') {
    void loadReports();
  }
};

const onTabChange = (name: string | number) => {
  loadTab(name as TabName);
};

const refreshCurrent = () => {
  loadTab(activeTab.value);
  if (activeTab.value !== 'stats') {
    void loadStats();
  }
};

const onReportStatusChange = () => {
  report.pageNo = 1;
  void loadReports();
};

const promptText = async (message: string, title: string, placeholder: string) => {
  const { value } = await ElMessageBox.prompt(message, title, {
    confirmButtonText: '确定',
    cancelButtonText: '取消',
    inputType: 'textarea',
    inputPlaceholder: placeholder,
    inputValidator: (v: string) => {
      if (!v || !v.trim()) {
        return '请填写内容';
      }
      if (v.length > 255) {
        return '不能超过255个字符';
      }
      return true;
    }
  });
  return value.trim();
};

const openHouseDetail = async (row: HouseVO) => {
  detail.value = { ...row };
  detailVisible.value = true;
  detailLoading.value = true;
  try {
    detail.value = await findHouse(row.id);
  } catch {
    // 详情加载失败时仍展示列表数据
  } finally {
    detailLoading.value = false;
  }
};

const afterHouseReviewed = (id: number) => {
  if (detail.value?.id === id) {
    detailVisible.value = false;
  }
  void loadHouses();
  void loadStats();
};

const onApproveHouse = async (row: HouseVO) => {
  try {
    await ElMessageBox.confirm(`确定通过房源「${row.title}」的审核并上架吗？`, '审核通过', {
      confirmButtonText: '通过',
      cancelButtonText: '取消',
      type: 'success'
    });
    await reviewHouse({ id: row.id, approved: true });
    ElMessage.success('已通过');
    afterHouseReviewed(row.id);
  } catch (e) {
    if (!isCancel(e)) {
      console.log(e);
    }
  }
};

const onRejectHouse = async (row: HouseVO) => {
  try {
    const reason = await promptText(`请输入驳回房源「${row.title}」的原因`, '驳回房源', '驳回原因');
    await reviewHouse({ id: row.id, approved: false, reason });
    ElMessage.success('已驳回');
    afterHouseReviewed(row.id);
  } catch (e) {
    if (!isCancel(e)) {
      console.log(e);
    }
  }
};

const onApproveApply = async (row: LandlordApplyVO) => {
  try {
    await ElMessageBox.confirm(`确定通过「${row.realName || row.nickName}」的房东认证吗？`, '认证通过', {
      confirmButtonText: '通过',
      cancelButtonText: '取消',
      type: 'success'
    });
    await reviewLandlordApply({ id: row.id, approved: true });
    ElMessage.success('已通过');
    void loadApplies();
    void loadStats();
  } catch (e) {
    if (!isCancel(e)) {
      console.log(e);
    }
  }
};

const onRejectApply = async (row: LandlordApplyVO) => {
  try {
    const reason = await promptText(`请输入驳回「${row.realName || row.nickName}」认证申请的原因`, '驳回认证', '驳回原因');
    await reviewLandlordApply({ id: row.id, approved: false, reason });
    ElMessage.success('已驳回');
    void loadApplies();
    void loadStats();
  } catch (e) {
    if (!isCancel(e)) {
      console.log(e);
    }
  }
};

const onHandleReport = async (row: HouseReportVO, offline: boolean) => {
  try {
    const title = offline ? '举报属实，下架房源' : '举报不成立';
    const message = offline
      ? `房源「${row.houseTitle || ''}」将被下架，该房源的其他待处理举报也会一并处理。请输入处理说明`
      : '请输入处理说明';
    const result = await promptText(message, title, '处理说明');
    await handleReport({ id: row.id, offline, result });
    ElMessage.success('处理成功');
    void loadReports();
    void loadStats();
  } catch (e) {
    if (!isCancel(e)) {
      console.log(e);
    }
  }
};

const goHome = () => {
  void router.push('/home/chat');
};

// 用户信息由 HomeView 异步加载，需等加载完成后再判断权限
watch(
  isAdmin,
  (admin) => {
    if (admin) {
      void loadStats();
    }
  },
  { immediate: true }
);
</script>

<style scoped lang="scss">
.rent-admin-page {
  height: 100%;
  display: flex;
  flex-direction: column;
  text-align: left;
  background: #fafbfc;

  .page-header {
    height: 60px;
    flex-shrink: 0;
    display: flex;
    align-items: center;
    justify-content: space-between;
    padding: 0 20px;
    border-bottom: var(--im-border);
    background: white;

    .page-title {
      font-size: var(--im-font-size-larger);
      font-weight: 600;
      color: #333;
    }
  }

  .page-tip {
    flex: 1;
    display: flex;
    align-items: center;
    justify-content: center;
    color: #999;
  }

  .page-body {
    flex: 1;
    min-height: 0;
    padding: 0 16px 12px;
    display: flex;
    flex-direction: column;
  }

  .admin-tabs {
    flex: 1;
    min-height: 0;
    display: flex;
    flex-direction: column;

    :deep(.el-tabs__content) {
      flex: 1;
      min-height: 0;
    }

    :deep(.el-tab-pane) {
      height: 100%;
      display: flex;
      flex-direction: column;
    }
  }

  .tab-badge :deep(.el-badge__content) {
    top: 10px;
    right: 2px;
  }

  .admin-table {
    flex: 1;
    min-height: 0;
  }

  .pager {
    margin-top: 10px;
    justify-content: flex-end;
  }

  .filter-bar {
    margin-bottom: 10px;
  }

  .thumb {
    width: 64px;
    height: 48px;
    border-radius: 4px;
    vertical-align: middle;

    &.small {
      width: 40px;
      height: 40px;
      flex-shrink: 0;
    }
  }

  .muted {
    color: #999;
    font-size: 12px;
  }

  .ellipsis {
    overflow: hidden;
    white-space: nowrap;
    text-overflow: ellipsis;
  }

  .house-cell {
    display: flex;
    align-items: center;
    gap: 8px;
    min-width: 0;

    .house-cell-text {
      flex: 1;
      min-width: 0;
    }
  }

  .evidence {
    display: flex;
    flex-wrap: wrap;
    gap: 4px;
  }

  .stats-pane {
    height: 100%;
    overflow-y: auto;
    padding-bottom: 8px;
  }

  .metric-grid {
    display: grid;
    grid-template-columns: repeat(auto-fill, minmax(140px, 1fr));
    gap: 12px;

    .metric-card :deep(.el-card__body) {
      padding: 14px 16px;
    }
  }

  .chart-row {
    display: flex;
    gap: 12px;
    margin-top: 12px;

    .trend-card {
      flex: 3;
      min-width: 0;
    }

    .city-card {
      flex: 2;
      min-width: 0;
    }
  }

  .card-header {
    display: flex;
    align-items: center;
    justify-content: space-between;
    font-weight: 600;

    .legend {
      display: flex;
      gap: 12px;
      font-weight: normal;
      font-size: 12px;
      color: #666;
    }

    .legend-item {
      display: flex;
      align-items: center;
      gap: 4px;
    }

    .rating {
      font-weight: normal;
      font-size: 13px;
      color: #666;

      b {
        color: #f7ba2a;
        font-size: 16px;
      }
    }
  }

  .dot {
    display: inline-block;
    width: 10px;
    height: 10px;
    border-radius: 2px;
  }

  .houses {
    background: var(--im-color-primary, #409eff);
  }

  .appointments {
    background: #67c23a;
  }

  .contracts {
    background: #e6a23c;
  }

  .trend-chart {
    height: 220px;
    display: flex;
    align-items: stretch;
    gap: 8px;

    .trend-day {
      flex: 1;
      display: flex;
      flex-direction: column;
      min-width: 0;
    }

    .bars {
      flex: 1;
      display: flex;
      align-items: flex-end;
      justify-content: center;
      gap: 3px;
      padding-top: 18px;
      border-bottom: 1px solid #e4e7ed;
    }

    .bar {
      position: relative;
      width: 12px;
      min-height: 1px;
      border-radius: 3px 3px 0 0;
      transition: height 0.3s;

      .bar-value {
        position: absolute;
        top: -16px;
        left: 50%;
        transform: translateX(-50%);
        font-size: 10px;
        color: #666;
      }
    }

    .day-label {
      text-align: center;
      font-size: 12px;
      color: #999;
      margin-top: 6px;
    }
  }

  .city-list {
    display: flex;
    flex-direction: column;
    gap: 10px;

    .city-item {
      display: flex;
      align-items: center;
      gap: 8px;
      font-size: 13px;
    }

    .city-rank {
      width: 18px;
      height: 18px;
      line-height: 18px;
      text-align: center;
      border-radius: 50%;
      background: #f0f2f5;
      color: #666;
      font-size: 11px;
      flex-shrink: 0;
    }

    .city-name {
      width: 70px;
      flex-shrink: 0;
      overflow: hidden;
      white-space: nowrap;
      text-overflow: ellipsis;
    }

    .city-bar-wrap {
      flex: 1;
      height: 10px;
      background: #f0f2f5;
      border-radius: 5px;
      overflow: hidden;
    }

    .city-bar {
      height: 100%;
      border-radius: 5px;
      background: var(--im-color-primary, #409eff);
      transition: width 0.3s;
    }

    .city-count {
      width: 36px;
      text-align: right;
      color: #666;
      flex-shrink: 0;
    }
  }
}

.house-detail {
  min-height: 200px;
  text-align: left;

  .detail-title {
    margin: 0 0 12px;
    font-size: 16px;
  }

  .detail-images {
    display: grid;
    grid-template-columns: repeat(3, 1fr);
    gap: 6px;
    margin-bottom: 14px;

    .detail-image {
      width: 100%;
      height: 100px;
      border-radius: 4px;
    }
  }

  .detail-desc {
    margin-bottom: 14px;
  }

  .facility-tag {
    margin: 2px 4px 2px 0;
  }

  .detail-section-title {
    font-weight: 600;
    margin-bottom: 6px;
  }

  .detail-description {
    white-space: pre-wrap;
    line-height: 1.6;
    color: #555;
    font-size: 13px;
  }
}
</style>
