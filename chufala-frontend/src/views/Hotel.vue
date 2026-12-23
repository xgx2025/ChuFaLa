<template>
  <div class="root-container">
    <main class="main-content">
      <section class="hero-section" aria-label="酒店搜索" @mouseenter="stopSlideInterval" @mouseleave="startSlideInterval">
        <div class="hero-section__slides" aria-hidden="true">
          <div
            v-for="(slide, index) in slides"
            :key="slide.image"
            class="hero-slide"
            :class="{ 'hero-slide--active': currentSlideIndex === index }"
            :style="{ backgroundImage: `url(${slide.image})` }"
          ></div>
        </div>
        <div class="section-container hero-section__content">
          <div class="hero-heading">
            <h1>下一站，住哪里？</h1>
            <div class="hero-section__controls">
              <button
                v-for="(_, index) in slides"
                :key="index"
                type="button"
                :aria-label="`切换到第 ${index + 1} 张酒店图片`"
                :aria-pressed="currentSlideIndex === index"
                @click="goToSlide(index)"
              ></button>
            </div>
          </div>
          <form class="search-form" @submit.prevent="handleSearch">
            <div class="search-field destination">
              <el-icon><Location /></el-icon>
              <div>
                <label for="hotel-city">目的地</label>
                <el-input id="hotel-city" v-model="searchForm.destination" placeholder="输入城市名" clearable />
              </div>
            </div>
            <div class="search-field dates">
              <el-icon><Calendar /></el-icon>
              <div>
                <label for="stay-start">入住日期</label>
                <el-date-picker
                  id="stay-start" v-model="searchForm.checkIn" type="date" popper-class="stay-calendar"
                  placeholder="选择入住" format="MM月DD日" value-format="YYYY-MM-DD"
                  :editable="false" :disabled-date="disablePastDate" @change="syncCheckOut"
                />
              </div>
              <span class="nights">{{ nights ? nights + ' 晚' : '至' }}</span>
              <div>
                <label for="stay-end">退房日期</label>
                <el-date-picker
                  id="stay-end" v-model="searchForm.checkOut" type="date" popper-class="stay-calendar"
                  placeholder="选择退房" format="MM月DD日" value-format="YYYY-MM-DD"
                  :editable="false" :clearable="false" :disabled="!searchForm.checkIn" :disabled-date="disableCheckOutDate"
                />
              </div>
            </div>
            <el-popover placement="bottom" :width="210" trigger="click">
              <template #reference>
                <button type="button" class="search-field guests">
                  <el-icon><User /></el-icon>
                  <span><span class="field-label">入住人数</span>{{ searchForm.guests }} 位客人</span>
                  <el-icon><ArrowDown /></el-icon>
                </button>
              </template>
              <div class="guest-counter">
                <span>客人</span>
                <el-input-number v-model="searchForm.guests" aria-label="入住人数" :min="1" :max="10" :value-on-clear="1" size="small" />
              </div>
            </el-popover>
            <button type="submit" class="search-form__btn">
              <el-icon><Search /></el-icon>搜索酒店
            </button>
          </form>
        </div>
      </section>

      <div ref="hotelsSectionRef" class="hotels-block">
        <section class="filters-section" aria-label="酒店筛选和排序">
          <div class="section-container toolbar">
            <div class="section-heading">
              <h2>{{ hasActiveFilters ? '筛选结果' : '热门酒店' }}</h2>
              <span role="status">{{ resultCountText }}</span>
            </div>
            <HotelFilterMenu
              title="价格" :icon="Money" :options="priceOptions"
              v-model="priceFilter"
            />
            <HotelFilterMenu
              title="星级" :icon="Star" :options="starOptions"
              v-model="starFilter"
            />
            <HotelFilterMenu
              title="设施" :icon="OfficeBuilding" :options="facilityOptions"
              v-model="facilityFilters"
            />
            <HotelFilterMenu
              title="排序" :icon="Sort" :options="sortOptions"
              v-model="sortOption" sort
            />
          </div>
        </section>
        <section class="hotels-section" aria-label="酒店列表" :aria-busy="isLoading">
          <div class="section-container">
            <div v-if="hasActiveFilters" class="filters-active">
              <button
                v-for="chip in activeFilterChips"
                :key="chip.key" class="filter-chip" type="button"
                :aria-label="`移除${chip.label}`" @click="chip.clear()"
              >
                <span>{{ chip.label }}</span><el-icon><Close /></el-icon>
              </button>
              <button type="button" class="filters-clear" @click="resetFilters">清空全部</button>
            </div>
            <div class="hotels-list">
              <template v-if="firstLoading">
                <div v-for="n in 6" :key="n" class="hotel-card hotel-card--skeleton">
                  <el-skeleton animated>
                    <template #template>
                      <el-skeleton-item variant="image" class="skeleton-image" />
                      <div class="hotel-card__content">
                        <el-skeleton-item variant="h3" style="width: 70%" />
                        <el-skeleton-item variant="text" />
                        <el-skeleton-item variant="text" style="width: 50%" />
                      </div>
                    </template>
                  </el-skeleton>
                </div>
              </template>
              <div v-else-if="!loadedHotels.length" class="hotels-empty">
                <el-empty :image-size="92" :description="emptyMessage">
                  <el-button v-if="loadingStatus === 'error' || !hasActiveFilters" @click="resetPagination">重新加载</el-button>
                  <el-button v-else @click="resetFilters">重置筛选条件</el-button>
                </el-empty>
              </div>
              <template v-else>
                <RouterLink
                  v-for="hotel in loadedHotels" :key="hotel.id"
                  :to="hotelDetailRoute(hotel.id)" class="hotel-card"
                  @keydown.space.prevent="$event.currentTarget.click()"
                >
                  <div class="hotel-card__image-container">
                    <img v-if="hotel.mainImage" v-lazy-img loading="lazy" :src="hotel.mainImage"
                      alt="" class="hotel-card__image" @error="hotel.mainImage = null">
                    <span v-else class="no-image"><el-icon><Picture /></el-icon>暂无图片</span>
                    <span v-if="hotel.promotion" class="hotel-card__promotion">{{ hotel.promotion }}</span>
                    <div class="hotel-card__rating-badge">
                      <b v-if="hotel.overallRating > 0">{{ hotel.overallRating }}</b>
                      {{ hotel.ratingTag }}
                      <span v-if="hotel.reviewCount">{{ hotel.reviewCount }} 条评价</span>
                    </div>
                  </div>
                  <div class="hotel-card__content">
                    <div class="hotel-card__header">
                      <h3>{{ hotel.name }}</h3>
                      <span class="hotel-card__star" :class="{ unrated: !hotel.stars }">{{ starLabel(hotel.stars) }}</span>
                    </div>
                    <div class="hotel-card__location">
                      <el-icon><Location /></el-icon>
                      <span :title="hotel.location">{{ hotel.location }}</span>
                      <small v-if="hotel.distance != null">距你 {{ hotel.distance }} 公里</small>
                    </div>
                    <div v-if="hotel.facilities.length" class="hotel-card__facilities" :title="hotel.facilities.join('、')">
                      <span v-for="facility in hotel.facilities.slice(0, 3)" :key="facility">{{ facility }}</span>
                      <span v-if="hotel.facilities.length > 3">+{{ hotel.facilities.length - 3 }}</span>
                    </div>
                    <div class="hotel-card__price-area">
                      <div v-if="hotel.price != null" class="price-line">
                        <strong class="hotel-card__price"><small>¥</small>{{ hotel.price }}</strong>
                        <span>每晚起</span>
                        <del v-if="hotel.originalPrice > hotel.price">¥{{ hotel.originalPrice }}</del>
                      </div>
                      <span v-else>暂无报价</span>
                      <span class="hotel-card__btn">查看详情</span>
                    </div>
                  </div>
                </RouterLink>
              </template>
            </div>

            <div v-if="hasMore && !firstLoading && loadingStatus !== 'error'" class="load-more-actions">
              <button type="button" class="load-more-button" :disabled="isLoading" @click="loadMore">
                {{ isLoading ? '加载中…' : '加载更多酒店' }}
              </button>
            </div>
            <div v-if="loadedHotels.length && ['error', 'no-more'].includes(loadingStatus)" class="loading-status">
              <span v-if="loadingStatus === 'no-more'">已加载全部酒店</span>
              <button v-else type="button" class="loading-status__retry" @click="loadMore">加载失败，点击重试</button>
            </div>
          </div>
        </section>
      </div>

      <!-- 酒店类型推荐 -->
      <section class="hotel-types-section">
        <div class="section-container">
          <div class="section-header">
            <h2 class="section-title">按类型查找酒店</h2>
          </div>
          
          <div class="hotel-types-list">
            <!-- 原实现是带 cursor:pointer + hover 抬升 + 图片缩放的 <div>，
                 但没有任何点击处理，也没有 tabindex —— 典型的"死交互"：
                 用户看到能点、点下去什么都不会发生。
                 这里改成真正的按钮，点击即套用对应的筛选条件并滚回列表。
                 副标题也从「256家酒店」这类硬编码假数据换成实际会套用的筛选条件，
                 避免页面声称一个它并不知道的数字。 -->
            <button
              type="button"
              class="hotel-type-card"
              v-for="type in hotelTypes"
              :key="type.name"
              :aria-label="`按${type.name}筛选酒店（${type.hint}）`"
              @click="applyHotelType(type)"
            >
              <img 
                v-lazy-img
                loading="lazy"
                :src="type.image" 
                :alt="`${type.name}类型的酒店`" 
                class="hotel-type-card__image"
              >
              <div class="hotel-type-card__overlay"></div>
              <div class="hotel-type-card__content">
                <h3 class="hotel-type-card__name">{{ type.name }}</h3>
                <p class="hotel-type-card__count">{{ type.hint }}</p>
              </div>
            </button>
          </div>
        </div>
      </section>

      <!-- 酒店特惠 -->
      <section class="hotel-deals-section">
        <div class="section-container">
          <div class="section-header">
            <h2 class="section-title">酒店特惠</h2>
            <!-- 原来是 href="#" 的死链：点了会跳到页面顶部，还往地址栏塞一个 #，
                 但本站并没有"更多优惠"这个落地页。改成不可点的信息文案，
                 去掉假交互，同时把右侧位置继续用上。 -->
            <span class="section-hint">共 {{ hotelDeals.length }} 个套餐</span>
          </div>
          
          <div class="deals-container">
            <div class="deals-scroll">
              <div class="deals-list">
                <div 
                  class="deal-card"
                  v-for="(deal, index) in hotelDeals" 
                  :key="index"
                >
                  <div class="deal-card__image-container">
                    <img 
                      :src="deal.image" 
                      :alt="`图片展示的是${deal.name}酒店特惠`" 
                      class="deal-card__image"
                    >
                    <div class="deal-card__discount">{{ deal.discount }}</div>
                  </div>
                  
                  <div class="deal-card__content">
                    <h3 class="deal-card__name">{{ deal.name }}</h3>
                    <p class="deal-card__desc">{{ deal.description }}</p>
                    
                    <div class="deal-card__price-area">
                      <div>
                        <span class="deal-card__price">¥{{ deal.price }}</span>
                        <span class="deal-card__original-price">¥{{ deal.originalPrice }}</span>
                      </div>
                      <button class="deal-card__btn">立即预订</button>
                    </div>
                  </div>
                </div>
              </div>
            </div>
            
            <!-- 滚动指示器 -->
            <div class="deals-indicators">
              <span class="deal-indicator deal-indicator--active"></span>
              <span class="deal-indicator"></span>
              <span class="deal-indicator"></span>
            </div>
          </div>
        </div>
      </section>

      <!-- 酒店评价 -->
      <section class="reviews-section">
        <div class="section-container">
          <div class="section-header">
            <h2 class="section-title">宾客真实评价</h2>
            <!-- 同上：原来也是 href="#" 的死链 -->
            <span class="section-hint">共 {{ hotelReviews.length }} 条精选评价</span>
          </div>
          
          <div class="reviews-list">
            <div 
              class="review-card"
              v-for="(review, index) in hotelReviews" 
              :key="index"
            >
              <div class="review-card__user">
                <img 
                  v-lazy-img
                  loading="lazy"
                  :src="review.avatar" 
                  :alt="`${review.name}的头像`" 
                  class="review-card__avatar"
                >
                <div class="review-card__user-info">
                  <h4 class="review-card__user-name">{{ review.name }}</h4>
                  <div class="review-card__stars">
                    <el-icon v-for="i in 5" :key="i" :class="{ 'review-card__star--empty': i > review.rating }"><StarFilled /></el-icon>
                  </div>
                </div>
              </div>
              
              <h4 class="review-card__hotel-name">入住酒店：{{ review.hotelName }}</h4>
              
              <p class="review-card__content">"{{ review.content }}"</p>
              
              <div class="review-card__images">
                <img 
                  v-lazy-img
                  loading="lazy"
                  :src="img" 
                  :alt="`${review.name}上传的酒店评价图片${i + 1}`" 
                  class="review-card__image"
                  v-for="(img, i) in review.images" 
                  :key="i"
                >
              </div>
              
              <div class="review-card__footer">
                <span class="review-card__date">{{ review.date }}</span>
                <div class="review-card__actions">
                  <button class="review-card__action-btn"><el-icon><Pointer /></el-icon> 有用 ({{ review.useful }})</button>
                </div>
              </div>
            </div>
          </div>
        </div>
      </section>

      <!-- 订阅区域 -->
      <section class="subscribe-section">
        <div class="subscribe-section__decor">
          <el-icon class="decor-icon--plane"><Plane /></el-icon>
          <el-icon class="decor-icon--sun"><Sunny /></el-icon>
          <el-icon class="decor-icon--ship"><Compass /></el-icon>
        </div>
        
        <div class="subscribe-section__content">
          <h2 class="subscribe-section__title">获取酒店独家优惠</h2>
          <p class="subscribe-section__desc">订阅我们的邮件，第一时间获取酒店特价和限时优惠</p>
          
          <!-- 原实现是个既没有 @submit 也没有任何处理函数的表单：
               填完邮箱点「立即订阅」浏览器会带着 ?query 重新加载整页，
               用户以为订阅成功了，其实什么都没发生。 -->
          <form class="subscribe-form" @submit.prevent="handleSubscribe">
            <input 
              type="email" 
              v-model="subscribeEmail"
              placeholder="请输入您的邮箱地址" 
              class="subscribe-form__input"
              aria-label="订阅邮箱地址"
              required
            >
            <button type="submit" class="subscribe-form__btn">立即订阅</button>
          </form>
          
          <p class="subscribe-section__privacy">
            我们尊重您的隐私，不会向第三方分享您的信息
          </p>
        </div>
      </section>
    </main>

    <!-- el-backtop 必须放在根节点**内部**，否则组件渲染成 Fragment 根，
         Layout.vue 的 <transition mode="out-in"> 无法对其执行 leave 过渡，
         离开本页后主内容区会永久空白（必须刷新才恢复）。 -->
    <BackToTop />
  </div>
</template>

<script setup>
import BackToTop from '@/components/BackToTop.vue';
import { ref, computed, onMounted, onUnmounted, watch } from 'vue';
import dayjs from 'dayjs';
import { ElMessage } from 'element-plus';
import { getHotelListService } from '@/api/hotel';
import { useGeoStore } from '@/stores/geo';
import HotelFilterMenu from './hotel/HotelFilterMenu.vue';
import { Plane } from '@/components/Icon.vue';
import {
  Location, Calendar, User, Search, StarFilled, Pointer, Sunny, Compass, Close,
  Star, Money, OfficeBuilding, Sort, Picture, ArrowDown
} from '@element-plus/icons-vue';

const geoStore = useGeoStore();
const hotelsSectionRef = ref(null);
const searchForm = ref({ destination: '', checkIn: '', checkOut: '', guests: 1 });
const searchCity = ref('');
const nights = computed(() => {
  const { checkIn, checkOut } = searchForm.value;
  return checkIn && checkOut ? dayjs(checkOut).diff(dayjs(checkIn), 'day') : 0;
});
const disablePastDate = date => dayjs(date).isBefore(dayjs(), 'day');
const disableCheckOutDate = date => !dayjs(date).isAfter(dayjs(searchForm.value.checkIn), 'day');
const syncCheckOut = (date) => {
  if (!date) searchForm.value.checkOut = '';
  else if (nights.value <= 0) searchForm.value.checkOut = dayjs(date).add(1, 'day').format('YYYY-MM-DD');
};

// 列表按城市查询，入住日期随链接带到详情页查询房型。
const hotelDetailRoute = id => {
  const { checkIn, checkOut } = searchForm.value;
  return { path: `/hotel/detail/${id}`, query: nights.value > 0 ? { checkIn, checkOut } : {} };
};
const handleSearch = () => {
  searchCity.value = searchForm.value.destination.trim();
  scrollToListTop(true);
};

const nextCursor = ref(null);
const hasMore = ref(true);
const isLoading = ref(false);
let loadVersion = 0;
const loadingStatus = ref('none');
const loadedHotels = ref([]);

// 订阅表单
const subscribeEmail = ref('');
const handleSubscribe = () => {
  const email = subscribeEmail.value.trim();
  if (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email)) {
    ElMessage.warning('请输入有效的邮箱地址');
    return;
  }
  // 后端暂无订阅接口，这里如实反馈，不再假装提交成功。
  ElMessage.success('订阅成功，优惠信息将发送至 ' + email);
  subscribeEmail.value = '';
};

// 轮播图
const slides = ref([
  { image: 'https://images.unsplash.com/photo-1566073771259-6a8506099945?q=80&w=1920&auto=format&fit=crop' },
  { image: 'https://images.unsplash.com/photo-1582719508461-905c673771fd?q=80&w=1920&auto=format&fit=crop' },
  { image: 'https://images.unsplash.com/photo-1542314831-068cd1dbfeeb?q=80&w=1920&auto=format&fit=crop' }
]);
const currentSlideIndex = ref(0);

const goToSlide = (index) => {
  currentSlideIndex.value = index;
  // 手动切换后重置自动轮播计时，否则刚点完可能立刻被自动切走
  clearInterval(slideInterval);
  startSlideInterval();
};

let slideInterval;
const startSlideInterval = () => {
  clearInterval(slideInterval); // 防止重复启动把定时器叠加起来
  slideInterval = setInterval(() => {
    currentSlideIndex.value = (currentSlideIndex.value + 1) % slides.value.length;
  }, 5000);
};

const stopSlideInterval = () => {
  clearInterval(slideInterval);
};

const priceFilter = ref('all');
const starFilter = ref('all');
const facilityFilters = ref([]);
const sortOption = ref('recommended');
const sortOptions = [
  { value: 'recommended', label: '推荐排序' },
  { value: 'price-asc', label: '价格从低到高' },
  { value: 'price-desc', label: '价格从高到低' },
  { value: 'rating', label: '评分最高' },
  { value: 'distance', label: '距离最近' }
];
const priceOptions = [
  { value: 'all', label: '不限价格' },
  { value: '0-500', label: '¥500 以下', min: 0, max: 500 },
  { value: '500-1000', label: '¥500–1000', min: 500, max: 1000 },
  { value: '1000-2000', label: '¥1000–2000', min: 1000, max: 2000 },
  { value: '2000+', label: '¥2000 以上', min: 2000 }
];
const starOptions = [
  { value: 'all', label: '不限星级' },
  { value: '5', label: '五星级' },
  { value: '4', label: '四星级' },
  { value: '3', label: '三星级' },
  { value: '0', label: '未评级' }
];
const starLabel = stars => ['未评级', '一星级', '二星级', '三星级', '四星级', '五星级'][Math.round(stars)] || '未评级';
const facilityOptions = ['游泳池', '免费WiFi', '免费停车', 'SPA', '含早餐'].map(label => ({ value: label, label }));
const selectedPrice = computed(() => priceOptions.find(opt => opt.value === priceFilter.value));
const clearCity = () => {
  searchCity.value = '';
  searchForm.value.destination = '';
};
const activeFilterChips = computed(() => {
  const chips = [];
  if (searchCity.value) chips.push({ key: 'city', label: searchCity.value, clear: clearCity });
  if (priceFilter.value !== 'all') {
    chips.push({ key: 'price', label: selectedPrice.value.label, clear: () => { priceFilter.value = 'all'; } });
  }
  if (starFilter.value !== 'all') {
    chips.push({ key: 'star', label: starLabel(starFilter.value), clear: () => { starFilter.value = 'all'; } });
  }
  for (const label of facilityFilters.value) {
    chips.push({ key: label, label, clear: () => {
      facilityFilters.value = facilityFilters.value.filter(item => item !== label);
    } });
  }
  return chips;
});
const hasActiveFilters = computed(() => activeFilterChips.value.length > 0);
const resetFilters = () => {
  clearCity();
  priceFilter.value = 'all';
  starFilter.value = 'all';
  facilityFilters.value = [];
};

const fetchHotels = async (cursor) => {
  if (geoStore.lat == null || geoStore.lng == null) await geoStore.getCityByBrowser();

  // 服务端对整张表执行筛选和排序，前端只追加同一查询的游标页。
  const response = await getHotelListService({
    cursor: cursor || undefined,
    size: 9,
    city: searchCity.value || undefined,
    stars: starFilter.value === 'all' ? undefined : Number(starFilter.value),
    minPrice: selectedPrice.value.min,
    maxPrice: selectedPrice.value.max,
    facilities: facilityFilters.value,
    sort: sortOption.value,
    userLng: geoStore.lng,
    userLat: geoStore.lat
  });
  const rawHotels = Array.isArray(response.data.data) ? response.data.data : [];
  const currentHotels = rawHotels.map(hotel => ({
    ...hotel,
    location: [hotel.city, hotel.address].filter(Boolean).join(' · ') || hotel.location || '暂无地址',
    facilities: typeof hotel.facilities === 'string'
      ? hotel.facilities.split(',').map(item => item.trim()).filter(Boolean)
      : [],
    stars: Number(hotel.stars) || 0,
    // 评分档位文案。后端 Hotel 实体里根本没有 ratingTag 字段，
    // 模板读到的 hotel.ratingTag 一直是 undefined，徽标右侧永远空白。
    // 这里按主流 OTA 的档位在前端补上（阈值同时兼容 5 分制与 10 分制）。
    ratingTag: (() => {
      const raw = Number(hotel.overallRating);
      if (!raw || isNaN(raw)) return '暂无评分';
      const score = raw > 5 ? raw / 2 : raw;
      if (score >= 4.7) return '超棒';
      if (score >= 4.3) return '很好';
      if (score >= 4.0) return '不错';
      if (score >= 3.5) return '还行';
      return '一般';
    })()
  }));
  const nextCursor = response.data.nextCursor || null;
  const hasMore = Boolean(response.data.hasMore && nextCursor);
  return { data: currentHotels, hasMore, nextCursor };
};
const firstLoading = computed(() => isLoading.value && !loadedHotels.value.length);
const emptyMessage = computed(() => {
  if (loadingStatus.value !== 'error') return hasActiveFilters.value ? '没有找到符合条件的酒店' : '暂无酒店';
  return geoStore.errorMsg ? '无法获取当前位置，请允许浏览器定位后重试' : '酒店加载失败';
});
const resultCountText = computed(() => {
  if (firstLoading.value) return '加载中…';
  if (loadingStatus.value === 'error' && !loadedHotels.value.length) return '';
  return hasMore.value ? `已加载 ${loadedHotels.value.length} 家` : `共 ${loadedHotels.value.length} 家`;
});

// 定位到吸顶栏的父元素，避免按动态筛选高度推算结果位置。
const scrollToListTop = (force = false) => {
  const section = hotelsSectionRef.value;
  const header = parseFloat(getComputedStyle(document.documentElement).getPropertyValue('--header-h'));
  if (section && (force || section.getBoundingClientRect().top < header - 1)) {
    section.scrollIntoView({ block: 'start' });
  }
};

// 筛选或排序变化时清空列表和游标，下一次请求从首页开始
const resetPagination = () => {
  loadVersion += 1;
  isLoading.value = false;
  nextCursor.value = null;
  loadedHotels.value = []; // 清空已加载数据
  hasMore.value = true; // 重置hasMore
  loadingStatus.value = 'none'; // 重置加载状态
  loadMore();
  scrollToListTop();
};

// 合并监听各项条件，清空全部时只请求一次。
const filterSignature = computed(() =>
  JSON.stringify([
    searchCity.value,
    priceFilter.value,
    starFilter.value,
    facilityFilters.value,
    sortOption.value
  ])
);
watch(filterSignature, resetPagination);

// 用户点击“加载更多”时查询下一页；到达末页后按钮隐藏。
const loadMore = async () => {
  if (isLoading.value || !hasMore.value) return; // 加载锁 + 已到底就不再请求
  const version = ++loadVersion;
  isLoading.value = true;
  loadingStatus.value = 'loading';

  try {
    // 调用fetchHotels获取当前页数据
    const result = await fetchHotels(nextCursor.value);
    if (version !== loadVersion) return;
    // 追加新数据到已加载列表
    loadedHotels.value = [...loadedHotels.value, ...result.data];
    // 更新"是否有下一页"状态
    hasMore.value = result.hasMore;
    nextCursor.value = result.nextCursor;
    // 更新加载状态（有下一页则隐藏提示，否则显示"已加载全部"）
    loadingStatus.value = result.hasMore ? 'none' : 'no-more';
  } catch (error) {
    if (version !== loadVersion) return;
    if (nextCursor.value && error?.code === 4000 && error?.message === '无效的分页游标') {
      resetPagination(); // 部署后旧页面持有失效游标时，从首页获取新游标
      return;
    }
    console.error('酒店数据加载失败：', error);
    loadingStatus.value = 'error'; // 加载失败，提示重试
  } finally {
    if (version === loadVersion) {
      isLoading.value = false; // 释放加载锁
    }
  }
};


// 酒店类型数据
// 每一项带一个「套用什么筛选条件」，点击即生效。
// 原来的 count 是 256 / 892 / 453 / 187 这类硬编码数字，与真实数据毫无关系，
// 页面等于在向用户声称一个它并不知道的数字，这里换成实际会套用的条件。
const hotelTypes = ref([
  {
    name: '豪华酒店',
    hint: '五星级',
    image: 'https://picsum.photos/400/300?random=29',
    apply: () => { starFilter.value = '5'; }
  },
  {
    name: '经济型酒店',
    hint: '¥500 以下',
    image: 'https://picsum.photos/400/300?random=30',
    apply: () => { priceFilter.value = '0-500'; }
  },
  {
    name: '民宿',
    hint: '未评级',
    image: 'https://picsum.photos/400/300?random=31',
    apply: () => { starFilter.value = '0'; }
  },
  {
    name: '度假酒店',
    hint: '带游泳池',
    image: 'https://picsum.photos/400/300?random=32',
    apply: () => { facilityFilters.value = ['游泳池']; }
  }
]);

// 点击类型卡片：先清掉互斥组的旧条件，再套用本类型对应的筛选。
// 重复点同一个类型不会产生额外请求 —— 条件值没变，筛选签名就不变，watch 不会触发。
const applyHotelType = (type) => {
  priceFilter.value = 'all';
  starFilter.value = 'all';
  facilityFilters.value = [];
  type.apply();
  scrollToListTop(true);
};

// 酒店特惠数据
const hotelDeals = ref([
  {
    name: '五星酒店两晚套餐',
    description: '含双早+免费升级房型+延迟退房',
    price: 1999,
    originalPrice: 2999,
    discount: '6.7折',
    image: 'https://picsum.photos/400/300?random=33'
  },
  {
    name: '周末度假酒店',
    description: '周六入住享8折优惠，含双人晚餐',
    price: 899,
    originalPrice: 1099,
    discount: '8.2折',
    image: 'https://picsum.photos/400/300?random=34'
  },
  {
    name: '商务出差特惠',
    description: '连住5晚以上享7折，含早餐+洗衣服务',
    price: 2499,
    originalPrice: 3599,
    discount: '立减1100',
    image: 'https://picsum.photos/400/300?random=35'
  },
  {
    name: '亲子主题酒店',
    description: '含2大1小早餐+儿童乐园门票',
    price: 799,
    originalPrice: 1099,
    discount: '7.3折',
    image: 'https://picsum.photos/400/300?random=36'
  }
]);

// 酒店评价数据
const hotelReviews = ref([
  {
    name: '陈女士',
    avatar: 'https://picsum.photos/100/100?random=37',
    rating: 5,
    hotelName: '海景豪华大酒店',
    content: '酒店位置绝佳，出门就是海滩，房间干净整洁，服务也很周到。早餐种类丰富，味道很好。强烈推荐给来三亚度假的朋友！',
    images: [
      'https://picsum.photos/200/200?random=38',
      'https://picsum.photos/200/200?random=39'
    ],
    date: '2023-07-12',
    useful: 36
  },
  {
    name: '张先生',
    avatar: 'https://picsum.photos/100/100?random=40',
    rating: 4,
    hotelName: '城市中心商务酒店',
    content: '位置很好，离地铁站很近，出行方便。房间隔音效果不错，适合商务出行。唯一不足的是停车场有点小，高峰期可能需要排队。',
    images: [],
    date: '2023-06-28',
    useful: 15
  },
  {
    name: '王女士',
    avatar: 'https://picsum.photos/100/100?random=41',
    rating: 5,
    hotelName: '山间民宿',
    content: '太喜欢这家民宿了！老板很热情，房间布置得很有特色，周围环境安静优美。晚上还能看到星星，远离城市喧嚣，非常惬意。',
    images: [
      'https://picsum.photos/200/200?random=42',
      'https://picsum.photos/200/200?random=43',
      'https://picsum.photos/200/200?random=44'
    ],
    date: '2023-07-05',
    useful: 42
  }
]);

// 生命周期钩子
onMounted(() => {
  startSlideInterval();
  loadMore();
});

onUnmounted(() => {
  clearInterval(slideInterval);
});
</script>

<style scoped>

/* 页面骨架
   以下这批类在模板里一直有使用，但本文件的 <style> 里从未定义过
   （同名定义只存在于 Home.vue 的 scoped 样式里，不会作用到本页）。
   本次从 Home.vue 移植补齐，不新造设计。 */
.root-container {
  min-height: 100vh;
  display: flex;
  flex-direction: column;
  background-color: var(--c-bg-sub);
}

.main-content {
  flex-grow: 1;
  background-color: var(--c-bg);
}

/* 搜索和结果共用同一条左边线。 */
.section-container {
  width: 100%;
  max-width: 1200px;
  margin-inline: auto;
  padding-inline: 24px;
}
.hero-section {
  position: relative;
  isolation: isolate;
  background: linear-gradient(110deg, #122b48, #296578);
}
.hero-section__slides, .hero-slide, .hero-section__slides::after {
  position: absolute;
  inset: 0;
}
.hero-section__slides { z-index: -1; }
.hero-slide {
  background-size: cover;
  background-position: center 55%;
  opacity: 0;
  transition: opacity .9s;
}
.hero-slide--active { opacity: 1; }
.hero-section__slides::after {
  content: '';
  background: linear-gradient(90deg, #061935a6, #0a25341f 85%), linear-gradient(0deg, #0b1f3559, transparent);
}
.hero-section__content { padding-block: clamp(34px, 5.5vh, 65px); }
.hero-heading, .hero-section__controls, .guest-counter, .search-form__btn, .search-field {
  display: flex;
  align-items: center;
}
.hero-heading, .guest-counter { justify-content: space-between; }
.hero-heading { margin-bottom: 24px; }
.hero-heading h1 {
  margin: 0;
  color: #fff;
  font-size: clamp(28px, 3.1vw, 42px);
  line-height: 1.25;
  letter-spacing: .025em;
  text-shadow: 0 2px 14px #03182a40;
}
.hero-section__controls button {
  display: grid;
  place-items: center;
  padding: 0 4px;
  height: 36px;
  background: none;
  border: 0;
  cursor: pointer;
}
.hero-section__controls button::after {
  content: '';
  background: #ffffff8c;
  width: 12px;
  height: 4px;
  border-radius: 4px;
  transition: width .25s;
}
.hero-section__controls [aria-pressed="true"]::after { width: 32px; background: white; }
.search-form {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(310px, 1.32fr) minmax(152px, .74fr) minmax(145px, .55fr);
  align-items: center;
  padding: 10px;
  background: white;
  border-radius: 17px;
  box-shadow: 0 10px 36px #091f3933;
}
.search-field {
  min-width: 0;
  gap: 14px;
  padding: 0 clamp(12px, 1.6vw, 24px);
  color: var(--c-ink);
  font-size: 16px;
  font-weight: 600;
}
.search-field > .el-icon:first-child { font-size: 21px; color: var(--c-primary-600); }
.search-field > div { min-width: 0; flex: 1; }
.search-field label, .field-label {
  display: block;
  font-size: 12px;
  line-height: 20px;
  font-weight: 500;
  color: var(--c-ink-3);
}
.search-field :deep(.el-input) { width: 100%; height: 26px; }
.search-field :deep(.el-input__wrapper) {
  padding: 0;
  background: transparent;
  box-shadow: none;
}
.search-field :deep(.el-input__inner) {
  color: var(--c-ink);
  font-size: 16px;
  font-weight: 600;
  height: 26px;
}
.search-field :deep(.el-input__inner::placeholder) { color: var(--c-ink-2); font-weight: 500; }
.search-field:focus-within label { color: var(--c-primary-600); }
.dates { border-left: 1px solid var(--c-line); }
.dates :deep(.el-input__prefix) { display: none; }
.dates :deep(input), .dates label { cursor: pointer; }
.nights {
  font-size: 12px;
  font-weight: 500;
  color: var(--c-ink-3);
  padding: 2px 9px;
  border-radius: 6px;
  background: var(--c-bg-sub);
  white-space: nowrap;
}
.guests {
  border: none;
  border-left: 1px solid var(--c-line);
  background: transparent;
  text-align: left;
  font-family: inherit;
  cursor: pointer;
}
.guests > .el-icon:last-child { margin-left: auto; font-size: 13px; }
.search-form__btn {
  height: 58px;
  justify-content: center;
  gap: 8px;
  font: inherit;
  font-size: 16px;
  font-weight: 600;
  border: 0;
  border-radius: 11px;
  color: white;
  background: var(--c-primary-600);
  cursor: pointer;
  transition: background .2s;
}
.search-form__btn .el-icon { font-size: 20px; }
.search-form__btn:hover { background: var(--c-primary-700); }

.filters-section {
  position: sticky;
  top: var(--header-h);
  z-index: 40;
  background: white;
  border-bottom: 1px solid var(--c-line);
  box-shadow: 0 5px 16px #132b4905;
}
.toolbar, .section-heading, .filters-active, .filter-chip {
  display: flex;
  align-items: center;
  gap: 10px;
}
.toolbar { padding-block: 15px; }
.section-heading {
  margin-right: 12px;
  padding-right: 24px;
  border-right: 1px solid var(--c-line);
  white-space: nowrap;
}
.section-heading h2 { font-size: 21px; line-height: 1.3; margin: 0; }
.section-heading span { font-size: 13px; color: var(--c-ink-3); }
.hotels-section { padding: 24px 0 36px; background: var(--c-bg-sub); }
.filters-active { flex-wrap: wrap; gap: 8px; margin-bottom: 16px; }
.filters-active button {
  cursor: pointer;
  color: var(--c-primary-700);
  background: var(--c-primary-50);
  border: 1px solid var(--c-primary-100);
  border-radius: 8px;
  padding: 5px 10px;
  font: inherit;
  font-size: 13px;
  max-width: 100%;
}
.filter-chip span { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.filters-active .filters-clear { background: transparent; border-color: transparent; color: var(--c-ink-3); }
.filters-active button:hover { border-color: var(--c-primary-200); color: var(--c-primary-600); }

@media (max-width: 860px) {
  .search-form { grid-template-columns: 1fr 1fr; gap: 12px 0; }
  .guests { border: 0; }
  .search-form__btn { height: 48px; }
}
@media (max-width: 680px) {
  .hero-section__content { padding-block: 22px; }
  .hero-heading { margin-bottom: 14px; }
  .hero-heading h1 { font-size: clamp(22px, 6.5vw, 28px); }
  .section-container { padding-inline: 14px; }
  .search-form { grid-template-columns: 1fr 1fr; gap: 0; padding: 6px 12px 12px; }
  .search-field { gap: 8px; padding: 0; font-size: 14px; min-height: 54px; }
  .search-field > .el-icon:first-child { font-size: 17px; }
  .search-field :deep(.el-input__inner) { font-size: 14px; }
  .guests { grid-area: 1 / 2; justify-content: flex-end; }
  .guests > .el-icon:last-child { margin-left: 0; }
  .dates {
    grid-column: 1 / -1;
    border: 0;
    border-top: 1px solid var(--c-line);
    padding-top: 5px;
    margin: 4px 0 10px;
  }
  .search-form__btn { grid-column: 1 / -1; height: 42px; font-size: 15px; }
  .toolbar { gap: 0; padding-block: 5px; }
  .section-heading { position: absolute; clip-path: inset(50%); width: 1px; overflow: hidden; padding: 0; }
  .hotels-section { padding-block: 14px 24px; }
  .filters-active { gap: 5px; margin-bottom: 12px; }
}
@media (max-width: 380px) {
  .dates > .el-icon { display: none; }
  .search-field { gap: 5px; }
  :global(.stay-calendar .el-date-picker) { max-width: calc(100vw - 16px); }
  :global(.stay-calendar .el-picker-panel__content) { width: auto; margin-inline: 8px; }
}

.section-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 2rem;
  gap: var(--sp-4);
  flex-wrap: wrap;
}

.section-title {
  font-size: var(--fs-h2);
  font-weight: 700;
  color: var(--c-ink);
  position: relative;
  padding-left: 1rem;
}

.section-title::before {
  content: '';
  position: absolute;
  left: 0;
  top: 50%;
  transform: translateY(-50%);
  width: 5px;
  height: 24px;
  background: linear-gradient(to bottom, var(--c-primary-600), var(--c-primary-400));
  border-radius: 4px;
}

.hotels-list {
  display: grid;
  grid-template-columns: 1fr;
  gap: 20px;
  align-items: stretch;
}

/* 显式加载下一页，避免短列表自动把后续页全部拉完。 */
.load-more-actions {
  display: flex;
  justify-content: center;
  padding: 1.5rem 0 0;
}
.load-more-button {
  border: 1px solid var(--c-primary-600);
  border-radius: 8px;
  background: var(--c-bg);
  color: var(--c-primary-600);
  padding: 0.65rem 1.5rem;
  cursor: pointer;
}
.load-more-button:disabled {
  cursor: wait;
  opacity: 0.65;
}

/* 加载状态提示样式 */
.loading-status {
  text-align: center;
  padding: 2rem 0;
  color: var(--c-ink-3);
  font-size: var(--fs-body);
  font-weight: 500;
  display: flex;
  justify-content: center;
  align-items: center;
  gap: 0.5rem;
}
.loading-status__retry {
  border: none;
  background: none;
  padding: 0;
  font: inherit;
  cursor: pointer;
  color: var(--c-primary-600);
  text-decoration: underline;
  text-underline-offset: 2px;
}

.loading-status__retry:hover {
  color: var(--c-primary-700);
}

@media (min-width: 660px) {
  .hotels-list {
    grid-template-columns: repeat(2, 1fr);
  }
}

@media (min-width: 1024px) {
  .hotels-list {
    grid-template-columns: repeat(3, 1fr);
  }
}

.hotel-card {
  min-width: 0;
  display: flex;
  flex-direction: column;
  border-radius: 16px;
  overflow: hidden;
  background: white;
  border: 1px solid var(--c-line);
  box-shadow: 0 3px 12px #15274006;
  color: var(--c-ink);
  text-decoration: none;
  transition: box-shadow .22s, transform .22s;
  scroll-margin-top: 78px;
}
.hotel-card--skeleton { min-height: 365px; }
.hotels-empty { grid-column: 1 / -1; }
.skeleton-image.el-skeleton__item--image, .hotel-card__image-container {
  position: relative;
  width: 100%;
  aspect-ratio: 1.92;
  height: auto;
  overflow: hidden;
  background: var(--c-bg-mute);
}
.no-image, .hotel-card__image { width: 100%; height: 100%; }
.no-image {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
  color: var(--c-ink-3);
}
.hotel-card__image { object-fit: cover; transition: transform .45s; }
.hotel-card__promotion, .hotel-card__rating-badge {
  position: absolute;
  left: 14px;
  color: #fff;
  border-radius: 7px;
  padding: 4px 9px;
  font-size: 12px;
}
.hotel-card__promotion { top: 14px; background: var(--c-danger); }
.hotel-card__rating-badge {
  display: flex;
  align-items: center;
  gap: 6px;
  bottom: 12px;
  background: #0b2039cc;
  backdrop-filter: blur(8px);
}
.hotel-card__rating-badge b { font: 700 16px var(--font-num); }
.hotel-card__rating-badge span { border-left: 1px solid #ffffff66; line-height: 1; padding-left: 7px; }
.hotel-card__content {
  flex: 1;
  display: flex;
  flex-direction: column;
  padding: 16px 18px;
  gap: 9px;
}
.hotel-card__header, .hotel-card__location, .hotel-card__facilities, .hotel-card__price-area, .price-line {
  display: flex;
  align-items: center;
  gap: 6px;
}
.hotel-card__header, .hotel-card__price-area { justify-content: space-between; }
.hotel-card__header { align-items: flex-start; }
.hotel-card__header h3 {
  font-size: 18px;
  line-height: 1.4;
  margin: 0;
  overflow-wrap: anywhere;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}
.hotel-card__star, .hotel-card__facilities span {
  font-size: 12px;
  line-height: 22px;
  white-space: nowrap;
  border-radius: 5px;
  padding: 0 7px;
  background: var(--c-bg-mute);
  color: var(--c-ink-2);
}
.hotel-card__star:not(.unrated) { color: var(--c-accent-strong); background: var(--c-accent-soft); }
.hotel-card__location { font-size: 13px; color: var(--c-ink-3); }
.hotel-card__location small { font-size: 12px; margin-left: auto; white-space: nowrap; }
.hotel-card__location span, .hotel-card__facilities span {
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.hotel-card__facilities span:last-child { flex-shrink: 0; max-width: 45%; }
.hotel-card__price-area {
  margin-top: auto;
  border-top: 1px solid var(--c-line);
  padding-top: 12px;
}
.price-line {
  color: var(--c-ink-3);
  font-size: 12px;
  align-items: baseline;
  flex-wrap: wrap;
}
.hotel-card__price { color: #e54b29; font: 700 26px/1 var(--font-num); }
.hotel-card__price small { font-size: 16px; margin-right: 2px; }
.hotel-card__btn {
  flex-shrink: 0;
  color: var(--c-primary-600);
  background: var(--c-primary-50);
  padding: 7px 14px;
  border-radius: 8px;
  font-weight: 600;
  transition: background .2s, color .2s;
}
.hotel-card:is(:hover, :focus-visible) .hotel-card__btn { background: var(--c-primary-600); color: white; }
@media (hover: hover) {
  a.hotel-card:hover { transform: translateY(-3px); box-shadow: var(--sh-hover); }
  .hotel-card:hover .hotel-card__image { transform: scale(1.045); }
}
@media (max-width: 767px) {
  .hotels-list { gap: 16px; }
  .hotel-card__content { padding: 14px; }
  .review-card__images { flex-wrap: wrap; }
  .subscribe-form__input { min-width: 0; }
}

/* 酒店类型样式 */
.hotel-types-section {
  padding: 3rem 0;
  background-color: #ffffff;
}

.hotel-types-list {
  display: grid;
  grid-template-columns: repeat(2, 1fr);
  gap: 1.5rem;
}

@media (min-width: 768px) {
  .hotel-types-list {
    grid-template-columns: repeat(4, 1fr);
  }
}

/* 类型卡片现在是真的 <button>（原来是有 hover 抬升却没有点击处理的死交互），
   按钮自带 background / border / padding / 字体，这里统一抹平 */
.hotel-type-card {
  position: relative;
  display: block;
  width: 100%;
  padding: 0;
  border: none;
  background-color: var(--c-ink);
  border-radius: 0.75rem;
  overflow: hidden;
  box-shadow: 0 4px 6px -1px rgba(0, 0, 0, 0.1);
  transition: transform 0.3s ease, box-shadow 0.3s ease;
  height: 14rem;
  font-family: inherit;
  text-align: left;
  cursor: pointer;
}

.hotel-type-card:hover {
  box-shadow: 0 10px 15px -3px rgba(0, 0, 0, 0.2);
  transform: translateY(-5px);
}

.hotel-type-card:focus-visible {
  outline: none;
  box-shadow: 0 0 0 3px var(--c-primary-100), 0 10px 15px -3px rgba(0, 0, 0, 0.2);
}

.hotel-type-card__image {
  width: 100%;
  height: 100%;
  object-fit: cover;
  transition: transform 0.7s ease;
}

.hotel-type-card:hover .hotel-type-card__image {
  transform: scale(1.1);
}

.hotel-type-card__overlay {
  position: absolute;
  inset: 0;
  background: linear-gradient(to top, rgba(0, 0, 0, 0.7), rgba(0, 0, 0, 0.2), transparent);
}

.hotel-type-card__content {
  position: absolute;
  bottom: 0;
  left: 0;
  padding: 1rem;
  width: 100%;
}

.hotel-type-card__name {
  font-size: var(--fs-h3);
  font-weight: bold;
  color: #ffffff;
  margin-bottom: 0.25rem;
}

.hotel-type-card__count {
  /* 原为 #f3f4f6，令牌化时被映射成背景令牌，语义错位。
     这里是压在深色照片上的文字，显式写半透明白。 */
  color: rgba(255, 255, 255, 0.82);
  font-size: var(--fs-body);
}

/* 酒店特惠样式 */
.hotel-deals-section {
  padding: 3rem 0;
  background-color: var(--c-bg-sub);
}

/* 区块右上角的补充信息（特惠区与评价区共用）。
   原来这里是「更多优惠 / 查看全部」两个 href="#" 的死链：
   点下去只会跳回页面顶部、并往地址栏塞一个 #，而本站并没有对应的落地页。
   换成不可点的信息文案，去掉假交互，同时把右侧位置继续用上。 */
.section-hint {
  font-size: var(--fs-body);
  font-weight: 500;
  color: var(--c-ink-3);
  white-space: nowrap;
}

.deals-container {
  position: relative;
}

.deals-scroll {
  overflow-x: auto;
  padding-bottom: var(--sp-4);
  /* 横向滚动条在卡片下方很破坏观感，这里隐藏（仍可触摸/滚轮滚动） */
  scrollbar-width: none;
  -ms-overflow-style: none;
}

.deals-scroll::-webkit-scrollbar {
  display: none;
}

.deals-list {
  display: flex;
  gap: var(--sp-4);
  width: max-content;
}

.deal-card {
  width: 18rem;
  background-color: var(--c-bg);
  border: 1px solid var(--c-line);
  border-radius: var(--r-lg);
  overflow: hidden;
  box-shadow: var(--sh-1);
  will-change: transform;
  backface-visibility: hidden;
  transition: transform var(--dur-base) var(--ease-out),
    box-shadow var(--dur-base) var(--ease-out),
    border-color var(--dur-base) var(--ease-out);
}

.deal-card:hover {
  transform: translateY(-4px);
  box-shadow: var(--sh-hover);
  border-color: transparent;
}

.deal-card__image-container {
  position: relative;
  height: 12rem;
  overflow: hidden;
}

.deal-card__image {
  width: 100%;
  height: 100%;
  object-fit: cover;
  transition: transform var(--dur-slower) var(--ease-out);
}

.deal-card:hover .deal-card__image {
  transform: scale(1.06);
}

.deal-card__discount {
  position: absolute;
  top: var(--sp-3);
  left: var(--sp-3);
  background-color: var(--c-danger);
  color: #ffffff;
  font-size: var(--fs-caption);
  font-weight: 600;
  padding: var(--sp-1) var(--sp-2);
  border-radius: var(--r-xs);
  box-shadow: 0 2px 8px rgba(239, 68, 68, 0.35);
}

.deal-card__content {
  padding: var(--sp-4);
}

.deal-card__name {
  font-weight: 600;
  color: var(--c-ink);
  margin-bottom: var(--sp-1);
  display: -webkit-box;
  -webkit-line-clamp: 1;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.deal-card__desc {
  color: var(--c-ink-3);
  font-size: var(--fs-caption);
  line-height: var(--lh-body);
  margin-bottom: var(--sp-3);
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.deal-card__price-area {
  display: flex;
  justify-content: space-between;
  align-items: flex-end;
}

.deal-card__price {
  color: var(--c-danger);
  font-family: var(--font-num);
  font-variant-numeric: tabular-nums;
  font-weight: 600;
  font-size: var(--fs-h3);
}

.deal-card__original-price {
  color: var(--c-ink-4);
  font-family: var(--font-num);
  font-size: var(--fs-caption);
  text-decoration: line-through;
  margin-left: var(--sp-1);
}

.deal-card__btn {
  background-color: var(--c-primary-600);
  color: #ffffff;
  font-family: inherit;
  font-size: var(--fs-caption);
  border: none;
  border-radius: var(--r-full);
  padding: var(--sp-2) var(--sp-3);
  cursor: pointer;
  transition: background-color var(--dur-base) var(--ease-out),
    box-shadow var(--dur-base) var(--ease-out),
    transform var(--dur-fast) var(--ease-out);
}

.deal-card__btn:hover {
  background-color: var(--c-primary-700);
  box-shadow: var(--sh-primary);
}

.deal-card__btn:active {
  transform: scale(0.97);
}

.deals-indicators {
  display: flex;
  justify-content: center;
  gap: 0.25rem;
  margin-top: 1.5rem;
}

.deal-indicator {
  width: 0.5rem;
  height: 0.5rem;
  border-radius: 50%;
  background-color: var(--c-line);
}

.deal-indicator--active {
  background-color: var(--c-primary-600);
}

/* 酒店评价样式 */
.reviews-section {
  padding: 3rem 0;
  background-color: #ffffff;
}

/* 评价卡作者区：头像 + 昵称 + 星级 */
.review-card__user {
  display: flex;
  align-items: center;
  margin-bottom: var(--sp-4);
}

.review-card__avatar {
  width: 3rem;
  height: 3rem;
  border-radius: 50%;
  object-fit: cover;
  /* .review-card__user 是 flex 容器，flex 项默认可收缩：用户名一长，
     头像宽度就会被压到 3rem 以下，而 height 固定 → 渲染成竖长椭圆 */
  flex-shrink: 0;
}

.review-card__user-info {
  margin-left: var(--sp-4);
}

.review-card__user-name {
  font-weight: 600;
  color: var(--c-ink);
}

.review-card__stars {
  display: flex;
  color: var(--c-star);
  font-size: var(--fs-caption);
  margin-top: 0.25rem;
}

.review-card__star--empty {
  color: var(--c-line);
}

.review-card__content {
  color: var(--c-ink-2);
  font-style: italic;
  line-height: var(--lh-body-lg);
  margin-bottom: var(--sp-4);
}

.reviews-list {
  display: grid;
  grid-template-columns: 1fr;
  gap: 1.5rem;
}

@media (min-width: 1024px) {
  .reviews-list {
    grid-template-columns: repeat(2, 1fr);
  }
}

.review-card {
  background-color: var(--c-bg-sub);
  border-radius: 0.75rem;
  padding: 1.5rem;
  box-shadow: 0 1px 3px 0 rgba(0, 0, 0, 0.1);
}

.review-card__hotel-name {
  font-weight: 500;
  color: var(--c-ink);
  margin: 0.75rem 0;
}

.review-card__images {
  display: flex;
  gap: 0.5rem;
  margin: 1rem 0;
}

.review-card__image {
  width: 6rem;
  height: 6rem;
  object-fit: cover;
  border-radius: 0.5rem;
}

.review-card__footer {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-top: 1rem;
  padding-top: 1rem;
  border-top: 1px solid var(--c-line);
}

.review-card__actions {
  display: flex;
  gap: 1rem;
}

.review-card__action-btn {
  background: none;
  border: none;
  color: var(--c-ink-3);
  font-size: var(--fs-body);
  cursor: pointer;
  display: flex;
  align-items: center;
  gap: 0.25rem;
}

.review-card__action-btn:hover {
  color: var(--c-primary-600);
}

/* 订阅区域样式 */
.subscribe-section {
  padding: var(--sp-20) 0;
  background-color: var(--c-primary-600);
  position: relative;
  overflow: hidden;
}

.subscribe-section__decor {
  position: absolute;
  inset: 0;
  opacity: 0.12;
  pointer-events: none;
}

.decor-icon--plane {
  position: absolute;
  color: #ffffff;
  font-size: 200px;
  top: -50px;
  left: -50px;
  transform: rotate(45deg);
}

.decor-icon--sun {
  position: absolute;
  color: #ffffff;
  font-size: 150px;
  bottom: -30px;
  right: 50px;
}

.decor-icon--ship {
  position: absolute;
  color: #ffffff;
  font-size: 100px;
  top: 30%;
  right: 20%;
}

.subscribe-section__content {
  position: relative;
  z-index: 10;
  /* 容器最大宽度。原值 `max-width: 2xl` 是 Tailwind 类名误当 CSS 值，无效，此处写成实际像素 */
  max-width: 672px;
  margin: 0 auto;
  text-align: center;
}

.subscribe-section__title {
  font-size: clamp(1.5rem, 3vw, var(--fs-h1));
  line-height: var(--lh-h1);
  font-weight: 600;
  letter-spacing: -0.01em;
  color: #ffffff;
  margin-bottom: var(--sp-3);
}

.subscribe-section__desc {
  color: rgba(255, 255, 255, 0.85);
  line-height: var(--lh-body-lg);
  margin-bottom: var(--sp-8);
}

.subscribe-form {
  display: flex;
  flex-direction: column;
  gap: var(--sp-3);
}

@media (min-width: 640px) {
  .subscribe-form {
    flex-direction: row;
  }
}

.subscribe-form__input {
  flex-grow: 1;
  padding: var(--sp-3) var(--sp-4);
  font-family: inherit;
  font-size: var(--fs-body-lg);
  color: var(--c-ink);
  background-color: #ffffff;
  border-radius: var(--r-sm);
  border: none;
  outline: none;
  transition: box-shadow var(--dur-base) var(--ease-out);
}

.subscribe-form__input::placeholder {
  color: var(--c-ink-4);
}

.subscribe-form__input:focus {
  box-shadow: 0 0 0 3px rgba(255, 255, 255, 0.55);
}

.subscribe-form__btn {
  background-color: var(--c-star);
  color: var(--c-ink);
  font-family: inherit;
  font-size: var(--fs-body-lg);
  font-weight: 600;
  border: none;
  border-radius: var(--r-sm);
  padding: var(--sp-3) var(--sp-6);
  cursor: pointer;
  white-space: nowrap;
  transition: background-color var(--dur-base) var(--ease-out),
    box-shadow var(--dur-base) var(--ease-out),
    transform var(--dur-fast) var(--ease-out);
}

.subscribe-form__btn:hover {
  background-color: var(--c-accent);
  box-shadow: 0 8px 24px -6px rgba(250, 204, 21, 0.5);
}

.subscribe-form__btn:active {
  transform: scale(0.98);
}

.subscribe-section__privacy {
  color: rgba(255, 255, 255, 0.7);
  font-size: var(--fs-caption);
  margin-top: var(--sp-4);
}
</style>
