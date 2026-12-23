<template>
  <div class="share-page" :class="{ 'share-page--preview': previewMode }">
    <nav v-if="itinerary.length && !previewMode && !captureMode" class="share-navigator" aria-label="行程天数导航">
      <div class="share-navigator__title"><span>YOUR DAYS</span><strong>{{ travelForm.destination }} · {{ itinerary.length }} 天</strong></div>
      <div class="share-navigator__days">
        <button v-for="(day, index) in itinerary" :key="day.day ?? index" type="button" :class="{ 'is-active': activeDayIndex === index }" :aria-current="activeDayIndex === index ? 'step' : undefined" @click="jumpToDay(index)">第 {{ day.day }} 天</button>
      </div>
      <button type="button" class="share-navigator__preview" @click="previewMode = true">预览分享卡</button>
    </nav>
    <button v-if="previewMode" type="button" class="share-preview-exit" @click="previewMode = false">退出预览 <span aria-hidden="true">×</span></button>
    <div v-if="loadFailed" role="alert">
      无法加载这份行程，请检查登录状态或稍后重试。
      <el-button @click="loadData(route.query.id)">重新加载</el-button>
    </div>
    <div class="share-card" id="share-card" v-show="!loadFailed">
      <!-- 顶部装饰 -->
      <div class="card-decoration"></div>

      <!-- 品牌头部 -->
      <div class="brand-header">
        <div class="brand-left">
          <div class="logo-box">
            <img src="@/assets/logo2.png" class="brand-logo" alt="Logo" />
          </div>
          <div class="brand-text">
            <span class="app-name">出发啦</span>
            <span class="app-slogan">您的专属 AI 旅行规划师</span>
          </div>
        </div>
        <div class="brand-right">
          <div class="date-badge">
            <span class="date-label">生成日期</span>
            <span class="date-value">{{ currentDate }}</span>
          </div>
        </div>
      </div>

      <!-- 行程标题区 -->
      <div class="trip-header">
        <div class="header-content">
          <span v-if="travelForm.days" class="trip-eyebrow">已保存的行程快照 <template v-if="version">· 第 {{ version }} 版</template></span>
          <h1 class="trip-title">{{ travelForm.destination || '精彩' }} · {{ travelForm.days }}日探索之旅</h1>
          <div class="trip-route-mark" aria-hidden="true"><span></span><span></span><span></span></div>
          <div class="trip-meta">
            <div class="meta-item">
              <el-icon><User /></el-icon>
              <span>{{ travelForm.people }}人出行</span>
            </div>
            <div class="meta-divider"></div>
            <div class="meta-item">
              <el-icon><Wallet /></el-icon>
              <span v-if="budgetSummary?.total != null">{{ budgetLabel(budgetSummary) }} ¥{{ budgetSummary.total.toLocaleString('zh-CN') }}</span>
              <span v-else>暂无费用估算</span>
            </div>
            <div class="meta-divider" v-if="travelForm.preferences.length"></div>
            <div class="meta-tags" v-if="travelForm.preferences.length">
              <span v-for="pref in travelForm.preferences" :key="pref" class="pref-tag">#{{ pref }}</span>
            </div>
          </div>
        </div>
      </div>

      <!-- 主要内容区 -->
      <div class="card-body">
        <!-- 左侧：行程时间轴 -->
        <div class="left-column">
          <div class="column-header">
            <div class="header-icon-box"><el-icon><MapLocation /></el-icon></div>
            <span class="header-title">行程安排</span>
          </div>
          
          <div class="timeline-container">
            <el-timeline>
              <el-timeline-item 
                v-for="(day, index) in itinerary" 
                :key="index" 
                placement="top" 
                :hollow="true" 
                type="primary"
                size="large"
                class="custom-timeline-item"
              >
                <template #dot>
                  <div class="custom-dot">{{ index + 1 }}</div>
                </template>
                
                <div :id="`share-day-${index}`" class="day-header share-day-anchor">
                  <span class="day-label">DAY {{ day.day }}<template v-if="day.weatherDate"> · {{ day.weatherDate }}</template></span>
                  <div class="day-weather" v-if="day.weather">
                    <img v-if="weatherIcon(day.weather)" :src="weatherIcon(day.weather)" class="weather-icon" alt="">
                    <span class="weather-text">{{ day.temperature }} {{ day.weather }}</span>
                  </div>
                </div>

                <div class="day-activities">
                  <div v-for="(item, itemIndex) in day.activities" :key="item.id" class="activity-wrapper">
                    <div class="activity-card">
                      <div class="activity-time-badge">
                        {{ item.visit ? item.visit.start + '–' + item.visit.end : item.time }}
                      </div>
                      <div class="activity-main">
                        <div class="activity-info">
                          <div class="activity-title-row">
                            <span class="activity-name">{{ item.name }}</span>
                            <el-tag v-for="(tag,i) in item.tags" :key="tag" :type="types[i%types.length]" size="small" effect="light" round class="activity-tag">{{ tag }}</el-tag>
                          </div>
                          <p class="activity-desc">{{ item.description }}</p>
                          <p class="activity-tip" v-if="item.tip">📝 {{ item.tip }}</p>
                        </div>
                        <div class="activity-image-box" v-if="item.image">
                          <img :src="item.image" class="activity-img">
                        </div>
                      </div>
                    </div>
                    
                    <!-- 交通连接 -->
                    <div class="transport-connector" v-if="itemIndex < day.activities.length - 1">
                      <div class="transport-badge">
                        <el-icon><Van /></el-icon>
                        <span>{{ item.distance }} {{ item.drivingTime }}<template v-if="item.visit"> · 休息 {{ item.visit.restMinutes }} 分钟</template></span>
                      </div>
                    </div>
                  </div>
                </div>
              </el-timeline-item>
            </el-timeline>
            <WeatherCredits :days="itinerary" />
          </div>
        </div>

        <!-- 右侧：地图与预算 -->
        <div class="right-column">
           <!-- 地图 -->
           <div class="side-card map-card">
             <div class="side-card-header">
               <el-icon><MapLocation /></el-icon>
               <span>路线概览</span>
             </div>
             <div class="map-wrapper">
               <div id="amap-container" class="amap-box"></div>
             </div>
           </div>
           
           <!-- 预算 -->
           <div class="side-card budget-card" v-if="budgetSummary?.total != null">
             <div class="side-card-header">
               <el-icon><Wallet /></el-icon>
               <span>预算分析</span>
             </div>
             <div class="budget-content">
               <PlanningNotes :planning="planning" />
               <BudgetDetails :summary="budgetSummary" :limit="travelForm.budget" />
               <div v-if="budgetSummary.total > 0 && budgetSummary.breakdown?.length" ref="budgetChart" class="budget-chart"></div>
             </div>
           </div>
           
           <!-- 底部品牌区域 -->
           <div class="footer-card">
              <div class="footer-content">
                <div class="qr-placeholder">
                  <el-icon :size="32"><Picture /></el-icon>
                </div>
                <div class="footer-text">
                  <div class="footer-title">扫码查看详情</div>
                  <div class="footer-subtitle">Powered by 出发啦 App</div>
                </div>
              </div>
              <div class="footer-decoration"></div>
           </div>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup>
import WeatherCredits from '@/components/WeatherCredits.vue';
import { weatherIcon } from '@/utils/weather';
import { ref, onMounted, onUnmounted, nextTick } from 'vue';
import BudgetDetails from '@/components/BudgetDetails.vue';
import PlanningNotes from '@/components/PlanningNotes.vue';
import { budgetLabel } from '@/utils/plan';
import { useRoute } from 'vue-router';
import * as echarts from 'echarts';
import { loadAMap } from '@/utils/amap-loader';
import { getHistoricalItineraryService } from '@/api/agent';
import { User, Wallet, MapLocation, Picture, Van } from '@element-plus/icons-vue';

const route = useRoute();
const AMAP_KEY = import.meta.env.VITE_AMAP_API_KEY;
const captureMode = route.query.capture === '1';

const itinerary = ref([]);
const budgetSummary = ref(null);
const planning = ref(null);
const loadFailed = ref(false);
const travelForm = ref({ destination: '', days: 0, people: 0, budget: 0, preferences: [] });
const map = ref(null);
const markers = ref([]);
const budgetChart = ref(null);
const types = ["warning", "primary", "success", "danger"];
const currentDate = new Date().toLocaleDateString();
const activeDayIndex = ref(0);
const previewMode = ref(false);
let scrollFrame = 0;
const updateActiveDay = () => {
  cancelAnimationFrame(scrollFrame);
  scrollFrame = requestAnimationFrame(() => {
    const threshold = window.innerHeight * .42;
    itinerary.value.forEach((_, index) => {
      const day = document.getElementById(`share-day-${index}`);
      if (day && day.getBoundingClientRect().top <= threshold) activeDayIndex.value = index;
    });
  });
};
const jumpToDay = (index) => {
  activeDayIndex.value = index;
  document.getElementById(`share-day-${index}`)?.scrollIntoView({ behavior: window.matchMedia('(prefers-reduced-motion: reduce)').matches ? 'instant' : 'smooth', block: 'start' });
};
const onPreviewKeyDown = (event) => { if (event.key === 'Escape') previewMode.value = false; };

// 标记页面是否准备好供截图
window.screenshotReady = false;

onMounted(async () => {
  window.addEventListener('scroll', updateActiveDay, { passive: true });
  window.addEventListener('keydown', onPreviewKeyDown);
  const id = route.query.id;
  if (id) {
    void initMap();
    await loadData(id);
  }
});
onUnmounted(() => {
  window.removeEventListener('scroll', updateActiveDay);
  window.removeEventListener('keydown', onPreviewKeyDown);
  cancelAnimationFrame(scrollFrame);
});

const version = ref(null)
const loadData = async (id) => {
  try {
    const result = await getHistoricalItineraryService(id);
    const data = result.data;
    if (!data?.dailySchedules?.length) throw new Error('没有行程数据');
    loadFailed.value = false;

    // 填充行程数据
    itinerary.value = data.dailySchedules || [];
    version.value = data.version;
    planning.value = data.planning;
    budgetSummary.value = data.budgetSummary;
    
    // 填充元数据
    travelForm.value = {
      destination: data.destination,
      days: data.dayNum ?? itinerary.value.length,
      people: data.people,
      budget: data.budget,
      preferences: data.preferences || []
    };

    // 处理标签
    itinerary.value.forEach(day => {
      day.activities?.forEach(active => {
        if (typeof active.tags === 'string' && active.tags !== '') {
          active.tags = active.tags.split(',');
        } else if (!Array.isArray(active.tags)) {
          active.tags = [];
        }
      });
    });

    nextTick(() => {
      updateActiveDay();
      addMarkersToMap();
      renderBudgetChart();
      // 延迟一点点确保图片加载（实际生产中可能需要监听图片加载）
      setTimeout(() => {
        window.screenshotReady = true;
      }, 2000);
    });

  } catch (e) {
    loadFailed.value = true;
    console.error('加载行程失败', e);
    // 即使失败也标记为就绪，避免 Puppeteer 超时，这样截图能看到错误状态
    window.screenshotReady = true;
  }
};

const initMap = async () => {
  try {
    const AMap = await loadAMap(AMAP_KEY, ['AMap.ToolBar', 'AMap.Scale']);
    map.value = new AMap.Map('amap-container', {
      zoom: 11,
      center: [110.4800, 29.1167],
      viewMode: '3D',
      pitch: 45,
    });
    map.value.addControl(new AMap.Scale());
    map.value.addControl(new AMap.ToolBar());
    if (itinerary.value.length && !markers.value.length) addMarkersToMap();
  } catch (error) {
    console.error('地图初始化失败', error);
  }
};

const addMarkersToMap = () => {
  if (!map.value || !window.AMap || markers.value.length) return;
  
  itinerary.value.forEach(day => {
    day.activities?.forEach(activity => {
      if (activity.position && activity.name) {
        const marker = new window.AMap.Marker({
          position: activity.position,
          title: activity.name,
          icon: new window.AMap.Icon({
            size: new window.AMap.Size(24, 24),
            imageSize: new window.AMap.Size(24, 24),
            content: `<div style="width: 16px; height: 16px; border-radius: 50%; background-color: #2563eb; border: 2px solid white; box-shadow: 0 2px 4px rgba(0,0,0,0.2); margin: 4px auto;"></div>`
          }),
          anchor: new window.AMap.Pixel(12, 12)
        });
        marker.setMap(map.value);
        markers.value.push(marker);
      }
    });
  });

  if (markers.value.length > 0) {
    map.value.setFitView(markers.value);
  }
};

const getProgressColor = (category) => {
  const colors = {
    '门票费用': '#E6A23C', // 橙色-门票
    '住宿费用': '#67C23A', // 绿色-住宿
    '餐饮费用': '#F56C6C', // 红色-餐饮
    '交通费用': '#81D4FA', // 蓝色-交通
    '其他费用': '#909399'  // 灰色-其他
  };
  return colors[category] || '#2563eb'; // 默认蓝色（与设计令牌主色 #2563eb 保持一致）
};

const renderBudgetChart = () => {
  if (!budgetChart.value || !budgetSummary.value?.breakdown?.length) return;
  const chart = echarts.init(budgetChart.value);
  const pieData = budgetSummary.value.breakdown.map(item => ({
    value: item.amount,
    name: item.category,
    itemStyle: { 
      color: getProgressColor(item.category) // 匹配进度条颜色
    }
  }));
  
  chart.setOption({
    tooltip: {
      trigger: 'item',
      formatter: '{a} <br/>{b}: ¥{c} ({d}%)'
    },
    legend: {
      orient: 'vertical',
      right: 10,
      top: 'center',
      textStyle: { fontSize: 12 }
    },
    series: [{
      name: '预算分配',
      type: 'pie',
      radius: ['40%', '70%'],
      data: pieData,
      emphasis: {
        itemStyle: { shadowBlur: 10, shadowOffsetX: 0, shadowColor: 'rgba(0, 0, 0, 0.5)' }
      }
    }]
  });
};
</script>

<style>
body {
  margin: 0;
  padding: 0;
}

.share-page {
  min-height: 100vh;
  width: 100%;
  background-color: var(--c-bg-sub); 
  padding: 40px;
  display: flex;
  flex-direction: column;
  justify-content: center;
  align-items: center;
  gap: 16px;
  font-family: 'PingFang SC', 'Hiragino Sans GB', 'Microsoft YaHei', sans-serif;
  color: var(--c-ink);
  box-sizing: border-box;
  -webkit-print-color-adjust: exact;
  print-color-adjust: exact;
}
.share-page--preview { background-color: #152334; }
</style>

<style scoped>
.share-navigator { position: sticky; top: 16px; z-index: 20; display: flex; align-items: center; gap: var(--sp-4); width: min(1200px, 100%); min-height: 64px; padding: var(--sp-2) var(--sp-4); border: 1px solid #d9e6e8; border-radius: var(--r-lg); background: rgba(255, 255, 255, .96); box-shadow: var(--sh-2); -webkit-backdrop-filter: blur(14px); backdrop-filter: blur(14px); }
.share-navigator__title { display: flex; flex-direction: column; flex: none; }
.share-navigator__title span { color: var(--c-travel-blue); font-family: var(--font-num); font-size: 10px; font-weight: 700; letter-spacing: .16em; }
.share-navigator__title strong { font-size: var(--fs-body); }
.share-navigator__days { display: flex; gap: var(--sp-2); flex: 1; min-width: 0; overflow-x: auto; scrollbar-width: thin; }
.share-navigator__days button { flex: none; min-height: 34px; padding: 0 var(--sp-3); border: 1px solid var(--c-line); border-radius: var(--r-full); background: var(--c-bg-sub); color: var(--c-ink-3); font: inherit; font-size: var(--fs-caption); cursor: pointer; transition: color var(--dur-base) var(--ease-out), background var(--dur-base) var(--ease-out), border-color var(--dur-base) var(--ease-out); }
.share-navigator__days button:hover { border-color: var(--c-travel-blue); color: var(--c-travel-blue-deep); }
.share-navigator__days button.is-active { border-color: var(--c-travel-blue-deep); background: var(--c-travel-blue-deep); color: #fff; }
.share-navigator__preview { flex: none; min-height: 38px; padding: 0 var(--sp-3); border: 0; border-radius: var(--r-sm); background: var(--c-travel-blue-deep); color: #fff; font: inherit; cursor: pointer; }
.share-navigator__preview:hover { background: var(--c-travel-blue); }
.share-preview-exit { position: fixed; top: var(--sp-5); right: var(--sp-5); z-index: 30; min-height: 40px; padding: 0 var(--sp-4); border: 1px solid rgba(255,255,255,.4); border-radius: var(--r-full); background: rgba(15,23,42,.8); color: #fff; font: inherit; cursor: pointer; }
.share-preview-exit:hover { background: var(--c-travel-blue-deep); }
.share-day-anchor { scroll-margin-top: 96px; }
.share-page--preview .share-card { box-shadow: 0 24px 80px rgba(0,0,0,.36); }
@media (max-width: 800px) {
  .share-navigator { flex-wrap: wrap; }
  .share-navigator__days { order: 3; flex-basis: 100%; }
  .share-navigator__preview { margin-left: auto; }
}
.share-card {
  width: 1200px;
  background: #ffffff;
  border-radius: 24px;
  box-shadow: 0 20px 60px rgba(0,0,0,0.1);
  overflow: hidden;
  display: flex;
  flex-direction: column;
  position: relative;
}

.card-decoration {
  height: 8px;
  background: linear-gradient(90deg, var(--c-travel-blue-deep) 0%, var(--c-travel-blue) 68%, var(--c-travel-sun) 100%);
  width: 100%;
}

/* Header Styles */
.brand-header {
  padding: 30px 50px;
  display: flex;
  justify-content: space-between;
  align-items: center;
  border-bottom: 1px solid rgba(0,0,0,0.05);
  background: linear-gradient(90deg, #f4faf9 0%, #fff9ed 100%);
}

.brand-left {
  display: flex;
  align-items: center;
  gap: 16px;
}

.logo-box {
  width: 56px;
  height: 56px;
  background: var(--c-primary-50);
  border-radius: 16px;
  display: flex;
  align-items: center;
  justify-content: center;
}

.brand-logo {
  width: 40px;
  height: 40px;
}

.brand-text {
  display: flex;
  flex-direction: column;
}

.app-name {
  font-size: var(--fs-h3);
  font-weight: 800;
  color: var(--c-ink);
  line-height: 1.2;
  letter-spacing: -0.5px;
}

.app-slogan {
  font-size: var(--fs-body);
  color: var(--c-ink);
  letter-spacing: 1px;
  font-weight: 500;
}

.date-badge {
  background: var(--c-bg-sub);
  padding: 8px 16px;
  border-radius: 12px;
  display: flex;
  flex-direction: column;
  align-items: flex-end;
}

.date-label {
  font-size: var(--fs-caption);
  color: var(--c-ink-2);
  text-transform: uppercase;
  letter-spacing: 0.5px;
}

.date-value {
  font-size: var(--fs-h3);
  font-weight: 700;
  color: var(--c-ink);
  font-family: monospace;
  margin-top: 2px;
}

/* Trip Header */
.trip-header {
  padding: 50px 50px 30px;
  text-align: center;
  background: radial-gradient(circle at 84% 10%, rgba(247, 200, 117, .34), transparent 32%),
    linear-gradient(180deg, #eaf5f6 0%, #f8fbf7 100%);
}

.trip-eyebrow {
  display: block;
  margin-bottom: 14px;
  color: var(--c-travel-blue-deep);
  font-size: var(--fs-caption);
  font-weight: 700;
  letter-spacing: .2em;
}

.trip-title {
  font-size: 42px;
  color: var(--c-ink);
  margin-bottom: 18px;
  font-weight: 800;
  letter-spacing: -1px;
}

.trip-route-mark {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 7px;
  width: 164px;
  margin: 0 auto 24px;
}

.trip-route-mark span:first-child,
.trip-route-mark span:last-child {
  width: 9px;
  height: 9px;
  border-radius: 50%;
  background: var(--c-travel-blue);
  box-shadow: 0 0 0 4px rgba(38, 119, 155, .12);
}

.trip-route-mark span:nth-child(2) { flex: 1; border-top: 2px dashed #86b4bf; }
.trip-route-mark span:last-child { background: #c58c41; box-shadow: 0 0 0 4px rgba(247, 200, 117, .26); }

.trip-meta {
  display: inline-flex;
  align-items: center;
  background: rgba(255, 255, 255, 0.9);
  border: 1px solid var(--c-primary-100);
  border-radius: 50px;
  padding: 8px 24px;
  box-shadow: 0 4px 12px rgba(0,0,0,0.03);
  backdrop-filter: blur(4px);
}

.meta-item {
  display: flex;
  align-items: center;
  gap: 8px;
  color: var(--c-primary-600);
  font-weight: 600;
  font-size: var(--fs-body);
}

.meta-divider {
  width: 1px;
  height: 16px;
  background: var(--c-primary-100);
  margin: 0 20px;
}

.meta-tags {
  display: flex;
  gap: 12px;
}

.pref-tag {
  color: var(--c-primary-600);
  font-weight: 600;
  font-size: var(--fs-body);
}

/* Body Layout */
.card-body {
  display: flex;
  padding: 40px 50px 60px;
  gap: 50px;
  background: #f8fbf9;
}

.left-column {
  flex: 1;
}

.right-column {
  width: 360px;
  display: flex;
  flex-direction: column;
  gap: 24px;
}

.column-header {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 30px;
}

.header-icon-box {
  width: 36px;
  height: 36px;
  background: var(--c-primary-50);
  color: var(--c-primary-600);
  border-radius: 10px;
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: var(--fs-body-lg);
}

.header-title {
  font-size: var(--fs-h3);
  font-weight: 700;
  color: var(--c-ink);
}

/* Timeline Customization */
.timeline-container {
  padding-left: 10px;
}

:deep(.el-timeline-item__tail) {
  border-left: 2px dashed var(--c-line);
}

:deep(.el-timeline-item__node--primary) {
  background-color: transparent;
}

.custom-dot {
  width: 28px;
  height: 28px;
  background: var(--c-primary-600);
  color: #fff;
  border-radius: 50%;
  display: flex;
  align-items: center;
  justify-content: center;
  font-weight: bold;
  font-size: var(--fs-body);
  box-shadow: 0 0 0 4px var(--c-primary-50);
}

.day-header {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 20px;
  padding-bottom: 10px;
  border-bottom: 1px solid var(--c-line);
}

.day-label {
  font-size: var(--fs-body-lg);
  font-weight: 800;
  color: var(--c-ink);
}

.day-weather {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  background: var(--c-primary-50);
  padding: 4px 12px;
  border-radius: 20px;
}

.weather-icon {
  width: 24px;
  height: 24px;
}

.weather-text {
  font-size: var(--fs-caption);
  color: var(--c-primary-600);
  font-weight: 600;
}

/* Activity Cards */
.activity-wrapper {
  margin-bottom: 0;
}

.activity-card {
  display: flex;
  gap: 4px;
  background: #fff;
  border-radius: 16px;
  padding: 16px;
  box-shadow: 0 8px 24px rgba(149, 157, 165, 0.1);
  border: 1px solid var(--c-bg-sub);
  transition: transform 0.2s;
}

.activity-time-badge {
  font-size: var(--fs-body);
  font-weight: 700;
  color: var(--c-ink);
  min-width: 40px;
  padding-top: 2px;
}

.activity-main {
  flex: 1;
  display: flex;
  gap: 20px;
}

.activity-info {
  flex: 1;
}

.activity-title-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  margin-bottom: 8px;
}

.activity-name {
  font-size: var(--fs-body-lg);
  font-weight: 700;
  color: var(--c-ink);
}

.activity-desc {
  font-size: var(--fs-body);
  color: var(--c-ink-2);
  line-height: 1.6;
  margin: 0;
}

.activity-tip {
  font-size: var(--fs-caption);
  color: var(--c-accent);
  background: var(--c-accent-soft);
  padding: 8px 12px;
  border-radius: 8px;
  margin-top: 8px;
  line-height: 1.5;
  margin-bottom: 0;
}

.activity-image-box {
  width: 200px;
  height: 150px;
  border-radius: 10px;
  overflow: hidden;
  flex-shrink: 0;
}

.activity-img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

/* Transport Connector */
.transport-connector {
  padding: 16px 0 16px 80px;
  position: relative;
}

.transport-connector::before {
  content: '';
  position: absolute;
  left: 30px; /* Adjust based on timeline line position */
  top: 0;
  bottom: 0;
  width: 2px;
  background: transparent; /* Handled by timeline tail */
}

.transport-badge {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  background: var(--c-primary-50);
  padding: 6px 16px;
  border-radius: 20px;
  color: var(--c-primary-600);
  font-size: var(--fs-caption);
  font-weight: 500;
}

/* Side Cards */
.side-card {
  background: #fff;
  border-radius: 20px;
  padding: 24px;
  box-shadow: 0 8px 24px rgba(149, 157, 165, 0.1);
  border: 1px solid var(--c-bg-sub);
}

.side-card-header {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 20px;
  font-size: var(--fs-body-lg);
  font-weight: 700;
  color: var(--c-ink);
}

.map-wrapper {
  border-radius: 16px;
  overflow: hidden;
  border: 1px solid var(--c-line);
}

.amap-box {
  height: 280px;
  width: 100%;
}

.budget-content {
  text-align: center;
}

.budget-chart {
  height: 220px;
}

/* Footer Card */
.footer-card {
  background: var(--c-ink);
  border-radius: 20px;
  padding: 24px;
  color: #fff;
  position: relative;
  overflow: hidden;
}

.footer-content {
  display: flex;
  align-items: center;
  gap: 20px;
  position: relative;
  z-index: 2;
}

.qr-placeholder {
  width: 64px;
  height: 64px;
  background: #fff;
  border-radius: 12px;
  display: flex;
  align-items: center;
  justify-content: center;
  color: var(--c-ink);
}

.footer-text {
  flex: 1;
}

.footer-title {
  font-size: var(--fs-body-lg);
  font-weight: 700;
  margin-bottom: 4px;
}

.footer-subtitle {
  font-size: var(--fs-caption);
  opacity: 0.7;
}

.footer-decoration {
  position: absolute;
  top: -20px;
  right: -20px;
  width: 100px;
  height: 100px;
  background: rgba(255,255,255,0.1);
  border-radius: 50%;
  z-index: 1;
}
@media (max-width: 1280px) {
  .share-page { padding: 12px; min-width: 0; }
  .share-card { width: min(1200px, 100%); }
  .card-body { padding: 24px; gap: 24px; }
  .left-column { min-width: 0; }
}
@media (max-width: 900px) {
  .card-body { flex-direction: column; padding: 16px; }
  .right-column { width: 100%; }
  .brand-header, .trip-header { padding: 20px 14px; }
  .trip-title { font-size: 26px; }
  .trip-meta, .day-header, .activity-card { flex-wrap: wrap; gap: 8px; }
  .trip-meta { padding: 8px 12px; justify-content: center; }
  .meta-divider { margin: 0 4px; }
  .activity-main { flex-direction: column; min-width: 0; }
  .activity-name { overflow-wrap: anywhere; }
  .side-card { padding: 16px; }
}
</style>
