<template>
  <div class="travel-planner">
    <div class="guide-wrap">
      <header v-if="!budget.panel" class="guide-toolbar">
        <span class="folio">
          <el-icon><Notebook v-if="viewing" /><Compass v-else /></el-icon>{{ viewing ? '旅行手册' : '旅行规划' }}
        </span>
        <button v-if="viewing && today && !loadingDetail && !detailError" @click="toggleToday">
          <el-icon><Compass /></el-icon>{{ todayMode ? '返回手册' : '今日模式' }}
        </button>
        <button v-if="viewing && !detailError && !loadingDetail" @click="editPlan(true)"><el-icon><Plus /></el-icon>新建行程</button>
        <button v-else-if="currentHistoryId && !viewing && !isPlanning && !loadingDetail" @click="backToPlan">返回原行程</button>
        <button v-if="!viewing && !isPlanning && !planningFailure && !currentHistoryId" @click="openBrief()"><el-icon><EditPen /></el-icon>一句话规划</button>
        <button v-if="!viewing && !isPlanning" @click="ask(false)"><el-icon><ChatDotRound /></el-icon>旅行顾问</button>
        <button v-if="budget.capability || budget.list.length || budget.listError" class="task-btn"
          :disabled="isPlanning || loadingDetail || isGenerating" @click="budget.drawer = true; budget.load()">
          <el-icon><Wallet /></el-icon>预算任务{{ budget.todo ? ' · 1 待办' : '' }}
        </button>
        <button class="history-btn" :disabled="isPlanning || loadingDetail || isGenerating" @click="showHistory = true">
          <el-icon><Clock /></el-icon>规划历史
        </button>
      </header>

      <el-drawer class="journal-drawer" v-model="budget.drawer" title="我的预算任务" :size="compact ? '94%' : 410"
        append-to-body @closed="budgetChoice?.focusTitle()">
        <p v-if="budget.listing" role="status">正在读取任务…</p>
        <button v-else-if="budget.listError" @click="budget.load()">任务读取失败，重新加载</button>
        <el-empty v-else-if="!budget.list.length" description="暂无预算任务" />
        <div v-for="item in budget.list" :key="item.taskId" class="entry">
          <button class="history-item" @click="budget.open(item.taskId, item.destination)">
            <strong>{{ item.destination }} · {{ labels[item.status] }}</strong>
            <small>{{ dayjs(item.updatedAt).format('YYYY-MM-DD HH:mm') }} 更新
              <template v-if="item.expiresAt"> · {{ dayjs(item.expiresAt).format('MM-DD HH:mm') }} 截止</template>
            </small>
          </button>
        </div>
        <button v-if="budget.cursor" :disabled="budget.listing" @click="budget.load(true)">加载更多任务</button>
      </el-drawer>
      <el-drawer class="journal-drawer" v-model="showHistory" title="规划历史" :size="compact ? Math.round(viewportWidth * .94) : 410" append-to-body>
        <p v-if="loadingHistory">正在读取历史…</p>
        <button v-else-if="historyError" @click="loadHistory">读取失败，重新加载</button>
        <el-empty v-else-if="!historyList.length" description="暂无历史记录" />
        <div v-for="item in historyList" :key="item.id" class="entry">
          <button class="history-item" :disabled="loadingDetail" @click="applyHistory(item)">
            <strong>{{ item.destination }} · {{ item.dayNum }} 天</strong>
            <span><el-icon><Calendar /></el-icon>{{ item.startDate }} 出发 · {{ item.people }} 人 · ¥{{ item.budget }}</span>
            <small v-if="item.preferences?.length || item.createTime">
              {{ item.preferences?.join('、') }} <template v-if="item.createTime">{{ dayjs(item.createTime).format('YYYY.MM.DD') }} 创建</template>
            </small>
          </button>
        </div>
      </el-drawer>

      <GuideBudgetChoice v-if="budget.panel" ref="budgetChoice" :state="budget" />
      <div v-else-if="loadingDetail || detailError" class="paper" role="status">
        <h2>{{ loadingDetail ? '正在打开行程…' : '暂时无法打开这份行程' }}</h2>
        <template v-if="detailError">
          <button class="primary" @click="applyHistory(detailError)">重新加载</button>
          <button @click="detailError = null">返回</button>
        </template>
      </div>
      <div v-else-if="isPlanning || planningFailure" class="loading-state paper">
        <div class="loading-state__topline">
          <span class="loading-state__eyebrow"><span v-if="isPlanning" class="loading-state__pulse"></span> {{ restoredTask ? '上次规划' : travelForm.destination }} · {{ isPlanning ? '行程编排中' : planningFailure === '已取消规划' ? '已取消' : '行程编排中断' }}</span>
          <span class="planning-connection" :class="`planning-connection--${planningConnectionState}`">{{ savingPlan ? '正在保存' : planningFailure === '已取消规划' ? '已取消' : planningConnectionLabel }}</span>
        </div>
        <h2>{{ isPlanning ? '你的旅程，正在成形' : '规划已暂停' }}</h2>
        <p class="loading-state__current" :role="planningFailure ? 'alert' : 'status'">{{ planningFailure || planningProgress }}</p>
        <label v-if="isPlanning"><input type="checkbox" v-model="taskReminder" /> 离开规划页后在站内提醒我</label>
        <div class="actions">
          <button v-if="isPlanning && activePlanningTaskId" class="planning-retry" type="button"
            :disabled="cancellingPlan || savingPlan" @click="cancelPlanning">
            {{ savingPlan ? '正在保存行程' : cancellingPlan ? '正在取消' : '取消规划' }}
          </button>
          <button v-if="['offline','reconnecting'].includes(planningConnectionState)" class="primary" type="button" @click="retryPlanningConnection">重新连接进度</button>
          <button v-else-if="!isPlanning && !restoredTask" class="primary" type="button" @click="generateItinerary">重新生成行程</button>
          <button v-if="!isPlanning" @click="planningFailure = ''">修改需求</button>
        </div>
        <div class="planning-route-visual" aria-hidden="true">
          <TravelMotionCanvas variant="route" :progress="completedPlanningStages / 5" :running="isPlanning" :active="isPlanning" />
        </div>
        <div class="planning-workbench">
          <ol class="planning-steps" aria-label="行程规划阶段">
            <li v-for="stage in planningStageView" :key="stage.id" :class="`planning-step--${stage.state.toLowerCase()}`">
              <span class="planning-step__index" aria-hidden="true"><el-icon><component :is="stage.icon" /></el-icon></span>
              <span class="planning-step__copy"><strong>{{ stage.label }}</strong><small>{{ stage.summary || stage.message || stage.hint }}</small></span>
              <span class="planning-step__state">{{ planningStageStateLabel(stage.state) }}</span>
            </li>
          </ol>
          <aside class="planning-evidence" aria-live="polite">
            <div class="planning-evidence__header"><span>已确认的行程线索</span><strong>{{ completedPlanningStages }} / 5</strong></div>
            <TransitionGroup v-if="planningSummaries.length" name="planning-evidence" tag="div" class="planning-evidence__items" appear>
              <div v-for="item in planningSummaries" :key="item.id" class="planning-evidence__item">
                <el-icon><component :is="item.icon" /></el-icon>
                <span><strong>{{ item.label }}</strong><small>{{ item.summary }}</small></span>
              </div>
            </TransitionGroup>
            <p v-else class="planning-evidence__empty">完成一个阶段后，信息会汇总在这里。</p>
            <div v-if="planningWeatherDays.length" class="planning-weather">
              <div class="planning-weather__heading"><strong>逐日天气参考</strong><span>{{ planningWeatherDays.length }} 天已查询</span></div>
              <div class="planning-weather__days" aria-label="已查询的逐日天气">
                <div v-for="day in planningWeatherDays" :key="day.day" class="planning-weather__day">
                  <span>DAY {{ String(day.day).padStart(2, '0') }}</span>
                  <img v-if="day.icon" :src="day.icon" :alt="day.weather" />
                  <strong>{{ day.weather }}</strong>
                  <small v-if="day.temperature">{{ day.temperature }}</small>
                </div>
              </div>
              <WeatherCredits :days="planningWeatherDays" />
            </div>
            <div class="planning-evidence__footer">路线、住宿和费用会在核算完成后汇成完整行程</div>
          </aside>
        </div>
      </div>
      <div v-else-if="!viewing" class="creation">
        <div class="intro">
          <h1 v-if="editing">修改旅行需求</h1>
          <h1 v-else>下一站，<em>想去哪里？</em></h1>
          <p>{{ editing ? '修改后将生成一份新行程，原行程仍在历史中。' : '定下出发的日子，沿途风景慢慢选。' }}</p>
          <button v-if="!editing && latest" :disabled="isGenerating" class="resume" @click="applyHistory(latest)">
            <el-icon><Notebook /></el-icon>继续上次旅行 · {{ latest.destination }}　{{ latest.dayNum }} 天
          </button>
        </div>
        <section class="paper input-card">
          <header>
            <h2>{{ editing ? '旅行需求' : '自定义行程' }}</h2>
            <button v-if="currentHistoryId" @click="openBrief()"><el-icon><EditPen /></el-icon>一句话规划</button>
          </header>
          <p v-if="briefNotice" role="status" class="notice">{{ briefNotice }}</p>
          <el-form :model="travelForm" label-position="top" size="large" @submit.prevent>
            <div class="fields">
              <el-form-item class="destination" label="目的地">
                <el-input v-model="travelForm.destination" :prefix-icon="Location" placeholder="例如：张家界"></el-input>
              </el-form-item>
              <el-form-item class="departure" label="出发日期">
                <el-date-picker v-model="travelForm.startDate" value-format="YYYY-MM-DD" type="date" :clearable="false" placeholder="选择日期" :disabled-date="disabledBeforeNow" style="width: 100%;"></el-date-picker>
              </el-form-item>
              <el-form-item class="days" label="天数">
                <el-input-number v-model="travelForm.days" :min="1" :max="14" :precision="0" style="width: 100%;"></el-input-number>
              </el-form-item>
              <el-form-item class="people" label="人数">
                <el-input-number v-model="travelForm.people" :min="1" :max="30" :precision="0" style="width: 100%;"></el-input-number>
              </el-form-item>
            </div>
            <el-form-item class="budget" label="同行总预算（元）">
              <el-input-number v-model="travelForm.budget" :min="0" :max="99999999" :step="100" :precision="2" :controls="false" />
            </el-form-item>
            <details class="stay">
              <summary><el-icon><House /></el-icon>住宿安排 <span>{{ travelForm.roomCount }} 间 · {{ nights }} 晚</span></summary>
              <div class="fields">
                <el-form-item class="wide" label="房间数">
                  <el-input-number v-model="travelForm.roomCount" :min="1" :max="travelForm.people || 1" :precision="0" style="width: 100%;" />
                </el-form-item>
                <el-form-item label="入住日期">
                  <el-date-picker v-model="travelForm.checkIn" value-format="YYYY-MM-DD" type="date" :clearable="false"
                    :disabled-date="outsideTrip" style="width: 100%;" />
                </el-form-item>
                <el-form-item label="退房日期">
                  <el-date-picker v-model="travelForm.checkOut" value-format="YYYY-MM-DD" type="date" :clearable="false"
                    :disabled-date="date => outsideTrip(date) || dayjs(date).format('YYYY-MM-DD') < travelForm.checkIn" style="width: 100%;" />
                </el-form-item>
              </div>
              <p>同日入住和退房按零晚计算。</p>
              <button type="button" @click="resetStay">按出发和返程日期入住</button>
            </details>
            <details class="interests">
              <summary><el-icon><Compass /></el-icon>旅行偏好 <span>{{ travelForm.preferences.join('、') || (preferenceRevision ? '使用长期偏好' : '不限') }}</span></summary>
              <el-form-item label="旅行偏好">
                <el-checkbox-group v-model="travelForm.preferences">
                  <el-checkbox v-for="tag in travelTags" :key="tag" :value="tag">{{ tag }}</el-checkbox>
                </el-checkbox-group>
              </el-form-item>

              <TravelPreferences :key="userInfoStore.info.id" v-model:revision="preferenceRevision"
                :has-current="travelForm.preferences.length > 0" :inert="isPlanning" />
            </details>
            <details class="constraints" :inert="isPlanning">
              <summary><el-icon><Operation /></el-icon>节奏、交通与必去景点</summary>
              <div class="actions">
                <button type="button" v-for="style in profiles" :key="style.title" @click="useProfile(style)">{{ style.title }}</button>
              </div>
              <p>选择风格只填入节奏和本次兴趣，生成后可与历史行程对比。</p>
              <p>高级选项需要时间表规划。必去、避开和步行上限为硬条件，其余按偏好安排。</p>
              <label>节奏<select v-model="rules.pace"><option>标准</option><option>轻松</option><option>紧凑</option></select></label>
              <label>同行人群<select v-model="rules.group"><option>普通</option><option>亲子</option><option>长者</option></select></label>
              <label>站间交通<select v-model="rules.transport"><option>公交</option><option>步行</option><option>驾车</option></select></label>
              <label v-if="rules.transport === '步行'">每日站间上限（公里）
                <input v-model.number="rules.maxWalkKm" type="number" min="0.1" max="100" step="0.1" placeholder="不限" />
              </label>
              <label>必去<input :disabled="isPlanning" class="must" v-model="rules.mustVisit" placeholder="景点全名，逗号分隔" /></label>
              <label>避开<input :disabled="isPlanning" class="avoid" v-model="rules.avoid" placeholder="景点全名，逗号分隔" /></label>
              <label><input type="checkbox" v-model="rules.continuousStay" /> 尽量连住同一家酒店</label>
            </details>
            <button type="button" class="generate-btn primary" :disabled="isGenerating" @click="generateItinerary">{{ editing ? '生成新行程' : '生成我的行程' }}</button>
            <button v-if="budget.todo" type="button" class="budget-start" :disabled="isGenerating"
              @click="budget.open(budget.todo.taskId, budget.todo.destination)">继续预算规划 · {{ budget.todo.destination }} · {{ labels[budget.todo.status] }}</button>
            <details v-else-if="budget.capability?.canCreate" class="interactive-entry">
              <summary><el-icon><Wallet /></el-icon>超出预算时，让我选怎么调整</summary>
              <p>按同行总额估算门票、住宿、餐饮和市内交通。超支时最多调整两次。费用齐全且未超预算会自动保存，变价后需再次确认。不含往返大交通和额外服务费。</p>
              <button type="button" class="budget-start" :disabled="isGenerating || travelForm.budget == null"
                @click="generateItinerary(true)">确认总预算 {{ travelForm.budget == null ? '' : money(travelForm.budget) }} 并分步规划</button>
            </details>
          </el-form>
        </section>
        <aside class="ideas">
          <h2>从灵感开始</h2>
          <div class="inspiration-list">
            <button v-for="idea in tripIdeas" :key="idea.destination" class="inspiration-card"
              :title="idea.caption" @click="applyTripIdea(idea)">
              <strong>{{ idea.destination }}</strong><span>{{ idea.kind }} · {{ idea.days }} 天</span>
            </button>
          </div>
        </aside>
      </div>

      <template v-else>
        <section class="result-banner">
          <div class="cover">
            <h1>{{ planDestination }}<span>{{ savedForm.days }} 日行程</span></h1>
            <div class="trip-meta">
              <span><el-icon><Calendar /></el-icon>{{ planStartDate }} 出发</span>
              <span><el-icon><User /></el-icon>{{ planPeople }} 人同行</span>
              <span class="saved"><el-icon><CircleCheckFilled /></el-icon><template v-if="planVersion">第 {{ planVersion }} 版 · </template>已保存</span>
            </div>
            <div class="summary">
              <button v-if="knownPrice(budgetSummary?.total)" type="button" class="budget-entry"
                aria-labelledby="budget-action" aria-describedby="budget-amounts" aria-haspopup="dialog"
                :aria-expanded="drawer === 'cost'" @click="drawer = 'cost'">
                <span class="budget-meter" :class="{ over: knownPrice(planBudget) && budgetSummary.total > planBudget }"
                  :style="usage && { '--usage': usage.width }" :title="usage && '占预算 ' + usage.label" aria-hidden="true">
                  <el-icon><Wallet /></el-icon>
                </span>
                <span id="budget-amounts" class="budget-amounts">
                  <span>
                    {{ budgetLabel(budgetSummary) }}<b>{{ money(budgetSummary.total) }}</b>
                    <span v-if="usage" class="sr-only">占预算 {{ usage.label }}</span>
                  </span>
                  <span v-if="knownPrice(planBudget)">总预算<b>{{ money(planBudget) }}</b></span>
                  <small v-if="missingCostNote">{{ missingCostNote }}</small>
                </span>
                <span id="budget-action" class="budget-action">查看费用明细</span>
              </button>
              <template v-else>
                <span v-if="knownPrice(planBudget)" class="budget-limit"><el-icon><Wallet /></el-icon>总预算 <b>{{ money(planBudget) }}</b></span>
                <span>暂无费用明细</span>
                <small v-if="missingCostNote">{{ missingCostNote }}</small>
              </template>
            </div>
          </div>
          <div class="actions">
            <button v-if="planVersion > 1 || historyList.some(item => String(item.id) !== currentHistoryId)" @click="drawer = 'compare'"><el-icon><Switch /></el-icon>行程对比</button>
            <button @click="editPlan(false)"><el-icon><EditPen /></el-icon>修改需求</button>
            <button :disabled="refreshingWeather" @click="refreshWeather"><el-icon :class="{ 'is-loading': refreshingWeather }"><Refresh /></el-icon>{{ refreshingWeather ? '刷新中' : '刷新天气' }}</button>
            <button @click="drawer = 'export'"><el-icon><Download /></el-icon>导出图片</button>
          </div>
        </section>
        <div v-if="itinerary.length" class="day-nav" id="trip-days" ref="dayNav">
          <nav aria-label="行程日期" ref="dayStrip">
            <button v-for="(day, i) in itinerary" :key="day.day" @click="scrollToDay(i)"
              :aria-current="i === selectedDay ? 'date' : undefined">
              第 {{ day.day }} 天 <small>{{ dayDate(day) }}</small>
            </button>
          </nav>
          <div class="actions">
            <button v-if="editable" @click="drawer = 'edit'"><el-icon><Operation /></el-icon>编辑路线</button>
            <button @click="toggleMap" :aria-pressed="mapMode"><el-icon><MapLocation /></el-icon>{{ mapMode ? '手册' : '地图' }}</button>
            <button class="primary" @click="ask(true)">旅行顾问</button>
          </div>
        </div>
        <el-empty v-else description="这份行程暂无每日安排，可修改需求重新生成。" />
        <GuideToday id="daily-progress" v-if="todayMode && today" :day="today" :date="dayDate(today,'YYYY-MM-DD')"
          :storage-key="['trip-progress',userInfoStore.info.id,currentHistoryId,planVersion,today.day].join(':')"
          :change="weatherChanges[today.day]" v-model:alerts="alerts"
          @navigate="navigateToDestination" @consult="stop => consultSelection('第' + today.day + '天' + stop.name)" />
        <div v-else class="book" :class="{ workspace:mapMode }">
          <div class="chapters">
            <section class="chapter" v-for="(day, index) in itinerary" :key="day.day" :id="'itinerary-day-' + index">
              <header>
                <h2>第 {{ day.day }} 天 <small>{{ dayDate(day, 'M 月 D 日') }}</small></h2>
                <div class="forecast">
                  <img v-if="day.weather && weatherIcon(day.weather)" :src="weatherIcon(day.weather)" alt="" />
                  {{ day.weather || '暂无预报' }} {{ day.temperature }}
                </div>
              </header>
              <p v-if="!day.activities.length">当天暂无景点安排</p>
              <article v-for="(item, i) in day.activities" :key="item.id" :id="'stop-' + index + '-' + i"
                :class="{ selected: activeActivity === item }" @click.self="mapMode && openStop(item,index)">
                <div class="activity-item" @click="mapMode && !$event.target.closest('a, button, input, label') && openStop(item,index)">
                  <div class="time">
                    <b>{{ item.visit?.start || item.time || '第 ' + (i+1) + ' 站' }}</b>
                    <small v-if="item.visit">{{ item.visit.minutes }} 分钟</small>
                  </div>
                  <div class="activity-content">
                    <img v-if="item.image" :src="item.image" loading="lazy" alt="" @error="$event.target.hidden = true" />
                    <div class="place-title">
                      <h3>{{ item.name }}</h3>
                      <span v-if="item.tags.length" class="tags">{{ item.tags.join(' · ') }}</span>
                    </div>
                    <small v-if="item.visit">至 {{ item.visit.end }} · {{ item.visit.source }}</small>
                    <p v-if="item.description">{{ item.description }}</p>
                    <p v-if="item.tip">{{ item.tip }}</p>
                    <div class="actions">
                      <router-link :to="'/attraction/detail/' + item.id">{{ item.price == null || item.price < 0 ? '票价待确认' : '¥' + item.price }} · 查看景点</router-link>
                      <button v-if="item.position" @click="navigateToDestination(item)"><el-icon><Guide /></el-icon>导航</button>
                      <button v-if="item.position" @click="openStop(item, index)"><el-icon><Location /></el-icon>地图定位</button>
                      <label v-if="item.visit && planVersion"><input type="checkbox" v-model="lockedIds" :value="item.id" />{{ lockedIds.includes(item.id) ? '已锁定' : '调整时锁定' }}</label>
                    </div>
                  </div>
                </div>
                <div v-if="i < day.activities.length - 1" class="transit">
                  <el-icon><Van /></el-icon>
                  {{ item.distance || '距离待确认' }} · {{ item.drivingTime || '用时待确认' }}
                  <span v-if="item.visit"> · 休息 {{ item.visit.restMinutes }} 分钟</span>
                </div>
              </article>
              <div class="lodging" v-for="hotel in day.recommendHotels" :key="hotel.id">
                <img v-if="hotel.image" :src="hotel.image" alt="" @error="$event.target.hidden = true" />
                <div><small>推荐住宿 <span v-if="hotel.rating">· {{ hotel.rating }} 分</span></small>
                  <h3>{{ hotel.name }}</h3>{{ hotel.roomType || hotel.downtownDistance }}
                  {{ hotel.price == null || hotel.price < 0 ? '房价待确认' : '¥' + hotel.price + '/晚' }}
                </div>
                <router-link :to="'/hotel/detail/' + hotel.id">查看酒店</router-link>
              </div>
            </section>
          </div>
          <aside class="bookmark map-workspace" v-if="today && mapMode">
            <h2>{{ contextTitle }}</h2>
            <GuideMap :stops="today.activities" :active="activeActivity" @select="locate" />
          </aside>
          <aside class="bookmark" v-else-if="today">
            <section class="route-index">
              <header><h2>当日路线</h2><small>第 {{ today.day }} 天</small></header>
              <button v-for="(stop, n) in today.activities" :key="stop.id" @click="jump('stop-' + selectedDay + '-' + n)">
                <b>{{ n + 1 }}</b>{{ stop.name }}<time v-if="stop.visit">{{ stop.visit.start }}</time>
              </button>
              <p v-if="!today.activities.length">暂无景点安排</p>
              <router-link v-for="hotel in today.recommendHotels" :key="hotel.id" :to="'/hotel/detail/' + hotel.id">
                <el-icon><House /></el-icon>{{ hotel.name }}
              </router-link>
            </section>
            <section class="advisor-entry">
              <h2>旅行顾问</h2>
              <p>{{ planDestination }} · 第 {{ today.day }} 天</p>
              <button v-if="hasSchedule" :disabled="isGenerating" @click="pendingForDay ? ask(true) : previewRain()">{{ pendingForDay ? '查看避雨提案' : '预览上午避雨方案' }}</button>
              <template v-else>
                <small>暂无完整时间表，可咨询出行建议。</small>
                <button @click="ask(true)">咨询当天行程</button>
              </template>
            </section>
            <PlanningNotes :planning="planningInfo" />
          </aside>
        </div>
        <WeatherCredits :days="todayMode && today ? [today] : itinerary" />
      </template>
    </div>

    <el-drawer class="journal-drawer route-drawer" modal-class="route-overlay" title="编辑路线" append-to-body
      :model-value="drawer === 'edit'" :with-header="false" destroy-on-close :before-close="() => routeEditor?.requestClose()"
      :direction="compact ? 'btt' : 'rtl'" :size="compact ? Math.round(viewportHeight * .96) : 600">
      <GuideEditor ref="routeEditor" :plan="currentPlan" :locked-ids="lockedIds" :selected="selectedDay" :history="historyList"
        @consult="consultSelection" @close="drawer = ''" @saved="saveEdit" @reload="applyHistory({id:currentHistoryId, ...savedForm})" />
    </el-drawer>
    <el-drawer ref="journalDrawer" class="journal-drawer" append-to-body
      :class="{ 'advisor-drawer': drawer === 'chat', 'advisor-expanded': drawer === 'chat' && expanded && !compact }"
      :model-value="!!drawer && drawer !== 'edit'" :direction="compact ? 'btt' : 'rtl'" :size="drawerSize"
      :title="({brief:'一句话规划',compare:'行程对比',cost:'费用明细',map:'路线地图',export:'导出行程',chat:'旅行顾问'})[drawer]"
      @keydown.esc="exitExpandedChat" @closed="onDrawerClosed" @opened="onDrawerOpened">
      <template v-if="drawer === 'chat'" #header>
        <h2 class="chat-title">旅行顾问</h2>
        <div class="chat-tools">
          <button @click="sessions = !sessions">
            <el-icon><ChatDotRound v-if="sessions" /><Clock v-else /></el-icon>{{ sessions ? '返回对话' : '历史对话' }}
          </button>
          <button @click="startNewChat" :disabled="isGenerating"><el-icon><Plus /></el-icon>新建对话</button>
          <button v-if="!compact" class="expand-chat" :title="expanded ? '退出全屏' : '全屏对话'"
            :aria-label="expanded ? '退出全屏' : '全屏对话'" @click="expanded = !expanded">
            <el-icon>
              <svg v-if="expanded" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round">
                <path d="M3 8h5V3m8 0v5h5M3 16h5v5m8 0v-5h5" />
              </svg>
              <FullScreen v-else />
            </el-icon>
          </button>
        </div>
      </template>
      <GuideBrief v-if="drawer === 'brief'" :initial="importText" @apply="applyBrief" @image="startImageBrief" />
      <GuideCompare v-if="drawer === 'compare'" :history="historyList" :current="currentPlan" />
      <GuideBudget v-if="drawer === 'cost'" :summary="budgetSummary" :planning="planningInfo" :limit="planBudget"
        :people="planPeople" :days="savedForm.days" />
      <section v-if="drawer === 'export'">
        <h3>{{ planDestination }} · {{ planVersion ? '当前第 ' + planVersion + ' 版' : '已保存行程' }}</h3>
        <p>图片使用导出时服务器最新保存的版本，不含本页临时刷新的天气。</p>
        <button class="primary" :disabled="exporting" @click="exportImage">{{ exporting ? '生成中' : '生成图片' }}</button>
      </section>
      <GuideMap v-if="drawer === 'map' && today" :stops="today.activities" :active="activeActivity" @select="locate" />
      <div v-if="drawer === 'chat'" class="chat-main">
        <ChatHistory v-if="sessions" :items="chatHistory" :current-id="currentSessionId" :generating="isGenerating"
          :loading="loadingChats" :error="chatHistoryError" :pending-id="pendingSessionId"
          @retry="loadChatHistory" @open="loadSession($event, true)" @remove="deleteSession" />
        <div v-show="!sessions" class="conversation">
          <div v-if="referenced" class="reference">
            <button @click="journalDrawer.handleClose()"><el-icon><Notebook /></el-icon>返回{{ contextTitle }}{{ planVersion ? ' · 第 ' + planVersion + ' 版' : '' }}</button>
            <button v-if="hasSchedule && !pendingForDay" class="rain" :disabled="isGenerating || !!uploadImages.length" @click="previewRain">
              <el-icon><Umbrella /></el-icon>预览第 {{ today.day }} 天上午避雨方案
            </button>
            <button :disabled="isGenerating" @click="unlink">取消引用</button>
          </div>
          <div class="chat-body" ref="chatBody" tabindex="0" aria-label="对话内容" role="region" @scroll.passive="trackChatPosition">
            <div ref="chatThread" class="chat-thread">
              <div v-if="!currentSessionId && !chatMessages.length" class="chat-welcome">
                <h2>{{ referenced ? contextTitle + '，想问什么？' : '想了解哪段旅程？' }}</h2>
                <p v-if="referenced">{{ today.activities.map(s => s.name).join('、') }}</p>
                <p v-if="referenced && locks">已锁定 {{ locks }}</p>
                <p v-if="referenced && !hasSchedule" class="limited">暂无完整时间表，可咨询建议，暂不支持局部调整。</p>
                <div class="quick-actions">
                  <button v-for="(q, i) in quickQuestions" :key="q" :disabled="isGenerating" @click="sendMessage(q)">
                    <el-icon><component :is="questionIcons[i]" /></el-icon>{{ q }}
                  </button>
                </div>
              </div>
              <p v-else-if="!chatMessages.length" class="empty-chat">这段对话还没有消息</p>
              <div v-for="(msg, index) in chatMessages" :key="msg.id ?? index" class="message-row" :class="msg.role">
                <img v-if="msg.role === 'ai'" class="message-avatar" src="@/assets/b.jpg" alt="旅行顾问">
                <img v-else-if="userInfoStore.info?.avatar" class="message-avatar" :src="userInfoStore.info.avatar" alt="我">
                <div class="message-content">
                  <ReplyProgress v-if="msg.role === 'ai'" :reply="msg" :active="msg.id === active"
                    :sending="!msg.id && isGenerating && index === chatMessages.length - 1" />
                  <div v-if="msg.content" class="message-bubble">
                    <ReplyBody v-if="msg.role === 'ai'" :reply="msg"
                      :class="{ 'streaming-cursor': msg.id === active && !msg.connection }" />
                    <div v-else style="white-space: pre-wrap;">{{ msg.content }}</div>
                  </div>
                  <ReplyDetails v-if="msg.role === 'ai'" :reply="msg" :active="msg.id === active ? active : undefined" />
                  <div class="message-meta">
                    <time>{{ msg.time }}</time>
                    <button v-if="!viewing && !isPlanning && msg.role === 'ai' && msg.generationStatus === 'COMPLETED' && msg.content"
                      @click="openBrief(msg.content)">提取旅行需求</button>
                  </div>
                </div>
              </div>
            </div>
          </div>

          <div class="chat-footer">
            <div v-if="uploadImages.length > 0" class="upload-preview-list">
              <div v-for="(img, index) in uploadImages" :key="img.id" class="preview-item">
                <el-image :src="img.url" fit="cover" class="preview-img" />
                <div class="loading-mask" v-if="img.loading">
                  <el-icon class="is-loading"><Loading /></el-icon>
                </div>
                <button class="delete-mask" v-else :disabled="isGenerating" @click="removeImage(index)" aria-label="移除已上传的图片">
                  <el-icon><Close /></el-icon>
                </button>
              </div>
            </div>
            <el-input ref="chatComposer" v-model="chatInput" class="chat-input" type="textarea" resize="none"
              :autosize="{ minRows: 1, maxRows: 4 }"
              :disabled="isGenerating" aria-label="旅行问题"
              :placeholder="referenced ? contextTitle + '…' : '输入旅行问题…'" @keydown.enter.exact="onChatEnter" />
            <div class="composer-actions">
              <ChatModelPicker v-model="selectedModel" :premium="canUseDeepSeek"
                :with-images="!!uploadImages.length || answeringImage" :busy="isGenerating" />
              <el-upload ref="chatUploader" class="chat-uploader" action="#" :auto-upload="false" :show-file-list="false"
                :on-change="handleFileSelect" accept="image/jpeg,image/png,image/gif"
                :disabled="uploadImages.length >= 3 || isGenerating">
                <button type="button" aria-label="上传图片" title="上传图片" class="upload-btn" :disabled="uploadImages.length >= 3 || isGenerating">
                  <svg width="22" height="22" viewBox="0 0 24 24" aria-hidden="true" fill="none" stroke="currentColor" stroke-width="1.8">
                    <rect x="2" y="3.75" width="20" height="16.5" rx="5" />
                    <circle cx="8" cy="9" r="1.65" fill="currentColor" stroke="none" />
                    <path d="M2.6 17.5 6 14.2Q7.5 12.8 9 14.1L10 15Q11.3 16.1 12.6 14.7L16 11.1Q17.6 9.4 19.2 11.1L22 14" stroke-linecap="round" />
                  </svg>
                </button>
              </el-upload>
              <button v-if="!followingChat" class="chat-latest" aria-label="回到最新消息" title="回到最新消息" @click="jumpToLatest">
                <el-icon><ArrowDown /></el-icon><span v-if="!compact">回到最新消息</span>
              </button>
              <span v-else-if="!compact" class="composer-hint">Enter 发送，Shift + Enter 换行</span>
              <button class="send-btn" aria-label="发送" @click="sendMessage()" :disabled="isGenerating || !chatInput.trim()">
                <el-icon v-if="isGenerating" class="is-loading"><Loading /></el-icon>
                <span v-else>发送</span>
              </button>
            </div>
            <p v-if="uploadImages.length" class="image-note">仅本条使用豆包识图，文字对话仍用 {{ selectedModel === 'deepseek' ? 'DeepSeek' : 'Qwen' }}</p>
          </div>
        </div>
      </div>
    </el-drawer>
  </div>
</template>

<script setup>
defineOptions({
  name: 'Guide'
})
import { defineAsyncComponent, ref, onActivated, onDeactivated, computed, onMounted, onUnmounted, nextTick, watch } from 'vue';
import TravelPreferences from '@/components/TravelPreferences.vue';
import TravelMotionCanvas from '@/components/TravelMotionCanvas.vue';
import { ElMessage, ElNotification } from 'element-plus';
import GuideBrief from '@/components/GuideBrief.vue'
import GuideToday from '@/components/GuideToday.vue'
import GuideEditor from '@/components/GuideEditor.vue'
import ChatModelPicker from '@/components/ChatModelPicker.vue'
import ChatHistory from '@/components/ChatHistory.vue'
import GuideCompare from '@/components/GuideCompare.vue'
import GuideMap from '@/components/GuideMap.vue'
import GuideBudgetChoice from '@/components/GuideBudgetChoice.vue'
import { useInteractivePlan } from '@/utils/useInteractivePlan'
import { labels } from '@/utils/interactiveProgress'
import {
  Calendar, ChatDotRound, CircleCheckFilled, Compass, Download, EditPen, Guide, Location,
  Notebook, Operation, Plus, Refresh, Switch, User, Wallet, Clock, MapLocation,
  Promotion, Ticket, Close, House, Loading, Van, ArrowDown, FullScreen, Umbrella, Sunny
} from '@element-plus/icons-vue'
import router from '@/router'
import dayjs from 'dayjs';
import { budgetLabel, knownPrice, lastTravelDate, validatePlan } from '@/utils/plan';
import { budgetUsage, money } from '@/utils/budget'
import WeatherCredits from '@/components/WeatherCredits.vue';
import { weatherIcon } from '@/utils/weather';
import { getPlanWeather, travelTags, cancelPlan, getPlanByTask, getTripPlanService,getPlanHistoryService,getHistoricalItineraryService, sendChatStream, getChatHistoryService, getChatMessagesService, deleteConversationService, uploadChatImageService } from '@/api/agent';
import { useUserInfoStore } from '@/stores/userInfo';
import { config } from '@/utils/config';
import { useTokenStore } from '@/stores/token';
import { authSse, SseHttpError } from '@/utils/authSse';
import ReplyDetails from '@/components/ReplyDetails.vue';
import ReplyProgress from '@/components/ReplyProgress.vue';
import PlanningNotes from '@/components/PlanningNotes.vue';
import { activeTrip } from '@/utils/activeTrip';
import { restoreReply, useChatReply } from '@/utils/useChatReply';
import ReplyBody from '@/components/ReplyBody.vue'

const GuideBudget = defineAsyncComponent(() => import('@/components/GuideBudget.vue'))

const userInfoStore = useUserInfoStore();
const tokenStore = useTokenStore();

let planToast
function showPlanNotice(message) {
  planToast?.close()
  planToast = ElMessage.success({
    message, placement: compact.value ? 'bottom' : 'bottom-right',
    customClass: 'journal-toast', duration: 2200
  })
}
const todayMode = ref(false)
const taskReminder = ref(false)
const alerts = ref(true)
const weatherChanges = ref({})
function toggleToday() {
  todayMode.value = !todayMode.value
  mapMode.value = false
  if (todayMode.value) {
    const index = itinerary.value.findIndex(d => dayDate(d,'YYYY-MM-DD') === dayjs().format('YYYY-MM-DD'))
    if (index >= 0) selectedDay.value = index
    nextTick(() => jump('daily-progress'))
  } else nextTick(() => scrollToDay(selectedDay.value))
}
const routeEditor = ref()
const currentPlan = computed(() => ({
  ...savedForm.value, planId:currentHistoryId.value, version:planVersion.value,
  dailySchedules:itinerary.value, planning:planningInfo.value, budgetSummary:budgetSummary.value
}))
const editable = computed(() => hasSchedule.value && itinerary.value.every(day =>
  day.activities.length && day.activities.every(stop => stop.visit)))
let focusConsultation = false
function consultSelection(scope) {
  if (isGenerating.value) return ElMessage.info('请等待当前回复完成')
  ask(true)
  chatInput.value = '请只对' + scope + '提出调整建议，保留其余安排。我的要求是'
  focusConsultation = true
}
function onDrawerOpened() {
  if (drawer.value === 'chat') {
    scrollChat()
    if (focusConsultation) chatComposer.value?.focus()
  }
  focusConsultation = false
}
function saveEdit(data, day) {
  if (data.planId !== currentHistoryId.value || data.version < planVersion.value) return
  displayPlan(data, data.planId, savedForm.value, true)
  selectedDay.value = day
  drawer.value = ''
  showPlanNotice('已保存第 ' + data.version + ' 版')
  nextTick(() => scrollToDay(selectedDay.value))
}
const profiles = [
  { title:'轻松度假', pace:'轻松', tags:['休闲度假','自然风光'] },
  { title:'经典打卡', pace:'标准', tags:['自然风光','历史文化'] },
  { title:'深度探索', pace:'轻松', tags:['历史文化','美食探索'] }
]
function useProfile(style) {
  rules.value.pace = style.pace
  travelForm.value.preferences = [...style.tags]
}
const briefNotice = ref('')
const importText = ref('')
function openBrief(text = '') {
  importText.value = text
  drawer.value = 'brief'
}
function startImageBrief() {
  if (isGenerating.value) return ElMessage.info('请等待当前回复完成')
  startNewChat()
  ask(false)
  chatInput.value = '请从图片提取旅行需求，用“去某地几天，几人，预算多少元，YYYY-MM-DD 出发”的一句话表达。仅提取图中明确的信息，缺少的字段省略，不要推测。'
}
function applyBrief(brief) {
  const fields = { destination:'目的地', startDate:'出发日期', days:'天数', people:'人数', budget:'同行总预算' }
  const pending = []
  for (const key of Object.keys(fields)) {
    if (brief[key] != null) travelForm.value[key] = brief[key]
    else pending.push(fields[key])
  }
  if (brief.preferences.length) travelForm.value.preferences = brief.preferences
  if (brief.pace) rules.value.pace = brief.pace
  briefNotice.value = (pending.length ? '请确认' + pending.join('、') + '，目前保留表单原值。' : '已填入，请核对后生成。') + brief.note
  drawer.value = ''
  nextTick(() => document.querySelector('.input-card')?.scrollIntoView({ block:'start', behavior:'instant' }))
}
// 抽屉关闭时容器宽高为零。跨断点时用视口尺寸，避免组件将百分比换算成零。
const viewportWidth = ref(window.innerWidth)
const viewportHeight = ref(window.innerHeight)
const compact = computed(() => viewportWidth.value <= 760)
const journalDrawer = ref()
const drawer = ref('')
const expanded = ref(false)
function exitExpandedChat(event) {
  if (drawer.value !== 'chat' || !expanded.value || compact.value) return
  event.stopPropagation()
  expanded.value = false
}
function onDrawerClosed() {
  // 收起动画结束后再释放内容，防止顾问面板在关闭途中缩回普通抽屉宽度。
  sessions.value = false
  if (drawer.value !== 'edit') drawer.value = ''
  expanded.value = false
}
const drawerSize = computed(() => {
  if (compact.value) return Math.round(viewportHeight.value * .86)
  if (drawer.value !== 'chat') return 470
  if (expanded.value) return viewportWidth.value
  return Math.min(920, Math.max(680, Math.round(viewportWidth.value * .58)))
})
const sessions = ref(false)
const referenced = ref(false)
const chatBody = ref()
const chatThread = ref()
const selectedDay = ref(0)
const today = computed(() => itinerary.value[selectedDay.value])
const hasSchedule = computed(() => planVersion.value && ['python-v2', 'budget-lg-v1'].includes(planningInfo.value?.workflow)
  && planningInfo.value.constraints && budgetSummary.value?.breakdown
  && today.value?.activities.length && today.value.activities.every(stop => stop.visit))
const pendingForDay = computed(() => {
  const card = chatMessages.value.at(-1)?.proposal
  return card?.status === 'PENDING' && card.planId === currentHistoryId.value
    && card.baseVersion === planVersion.value && card.diff.day === today.value?.day
})
const contextTitle = computed(() => planDestination.value + ' · 第 ' + today.value?.day + ' 天')
const questionIcons = computed(() => referenced.value ? [Clock, Umbrella, Wallet] : [Compass, Notebook, Sunny])
const quickQuestions = computed(() => {
  if (!referenced.value) return ['按我的偏好推荐景点', '查资料 杭州雷峰塔历史', '杭州未来三天天气如何？']
  const city = planDestination.value
  const day = today.value.day
  const questions = [city + '第' + day + '天几点出发？', '如果' + city + '第' + day + '天上午下雨怎么办？',
    city + '行程预算里还有哪些费用未计入？']

  return questions
})
const locks = computed(() => itinerary.value.flatMap(day => day.activities)
  .filter(stop => lockedIds.value.includes(stop.id)).map(stop => stop.name).join('、'))
function previewRain() {
  if (!hasSchedule.value || isGenerating.value) return
  ask(true)
  if (uploadImages.value.length) return ElMessage.info('请先处理待发送图片，再单独预览避雨方案')
  sendMessage('如果第' + today.value.day + '天下雨，只换上午的室外景点')
}
let chatVersion = 0
function unlink() {
  referenced.value = false
  startNewChat()
}
function ask(withTrip) {
  if (!isGenerating.value && referenced.value !== withTrip) startNewChat()
  if (!isGenerating.value) referenced.value = withTrip
  sessions.value = false
  drawer.value = 'chat'
}
const chatHistory = ref([]);
const currentSessionId = ref(null);
const pendingSessionId = ref(null)
const loadingChats = ref(false)
const chatHistoryError = ref(false)

const loadChatHistory = async () => {
  loadingChats.value = true
  chatHistoryError.value = false
  try {
    const res = await getChatHistoryService();
    if (res.data) {
      chatHistory.value = res.data.map(item => ({
        id: item.id.toString(),
        title: item.title,
        createTime: item.createTime
      }));
    }
  } catch (error) {
    chatHistoryError.value = true
    console.error('Failed to load chat history', error);
  } finally {
    loadingChats.value = false
  }
};

const startNewChat = () => {
  chatVersion++
  sessions.value = false
  uploadImages.value.forEach(img => URL.revokeObjectURL(img.url))
  uploadImages.value = []
  remember();
  currentSessionId.value = null;
  chatMessages.value = [];
  chatInput.value = '';
  followingChat.value = true
};

const loadSession = async (id, fromHistory = false) => {
  if (fromHistory && id === currentSessionId.value) {
    sessions.value = false
    return
  }
  const version = ++chatVersion
  if (fromHistory) pendingSessionId.value = id
  try {
    const res = await getChatMessagesService(id)
    if (version !== chatVersion) return
    sessions.value = false
    referenced.value = false
    if (Array.isArray(res.data)) {
      currentSessionId.value = id;
      remember(id);
      followingChat.value = true
      chatMessages.value = res.data.map(msg => ({
        id: msg.id,
        role: msg.role === 'user' ? 'user' : 'ai',
        ...restoreReply(msg, id),
        time: new Date(msg.createTime).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })
      }));
      scrollChat();
      if (fromHistory) {
        const reply = chatMessages.value.slice().reverse().find(msg => msg.role === 'ai' && msg.generationStatus === 'GENERATING')
        if (reply?.id) {
          isGenerating.value = true
          try { await consume({ conversationId: id, messageId: reply.id }, reply) }
          finally { isGenerating.value = false }
        }
      }
    }
  } catch (error) {
    if (version !== chatVersion) return
    console.error('Failed to load chat messages', error);
    ElMessage.error('加载会话失败');
  } finally {
    if (fromHistory) pendingSessionId.value = null
  }
};

// 返回对话或关闭抽屉后，忽略之前选择的会话迟到的响应。
watch(sessions, visible => {
  if (!visible && pendingSessionId.value) chatVersion++
})

const deleteSession = async (id) => {
  pendingSessionId.value = id
  try {
    await deleteConversationService(id);
    chatHistory.value = chatHistory.value.filter(item => item.id !== id);
    if (currentSessionId.value === id) {
      startNewChat();
    }
    ElMessage.success('删除成功');
  } catch (error) {
    console.error('Failed to delete session', error);
    ElMessage.error('删除会话失败');
  } finally {
    pendingSessionId.value = null
  }
};

const selectedModel = ref('qwen')
const deepSeekDenied = ref(false)
const canUseDeepSeek = computed(() => userInfoStore.info.vip === 1 && !deepSeekDenied.value)
const answeringImage = ref(false)
const chatComposer = ref()
watch([() => userInfoStore.info.id, () => userInfoStore.info.vip], () => {
  deepSeekDenied.value = false
  selectedModel.value = 'qwen'
})
function onChatEnter(event) {
  if (event.isComposing || event.keyCode === 229) return
  event.preventDefault()
  if (!event.repeat) sendMessage()
}
const chatInput = ref('');
const chatUploader = ref()
const uploadImages = ref([]);

const handleFileSelect = async (uploadFile) => {
  // 待发送列表由 uploadImages 管理，不在上传组件中保留已移除或已发送的文件。
  chatUploader.value?.clearFiles()
  const file = uploadFile.raw;
  if (!file) return;

  if (!['image/jpeg', 'image/png', 'image/gif'].includes(file.type) || file.size > 5 * 1024 * 1024) {
    ElMessage.error('请选择不超过 5 MiB 的 JPEG、PNG 或 GIF 图片');
    return;
  }

  if (uploadImages.value.length >= 3) {
    ElMessage.warning('最多只能上传 3 张图片');
    return;
  }

  const imageItem = {
    id: uploadFile.uid,
    url: URL.createObjectURL(file),
    loading: true
  };

  uploadImages.value.push(imageItem);

  const formData = new FormData();
  formData.append('files', file);

  try {
    const response = await uploadChatImageService(formData);
    if (!response.data?.[0]) throw new Error('图片上传未返回编号');

    const pending = uploadImages.value.find(item => item.id === imageItem.id);
    if (pending) {
      pending.fileId = response.data[0];
      pending.loading = false;
    }
  } catch (error) {
    URL.revokeObjectURL(imageItem.url);
    ElMessage.error('图片上传失败');
    const index = uploadImages.value.findIndex(item => item.id === imageItem.id);
    if (index !== -1) uploadImages.value.splice(index, 1);
  }
};

const removeImage = (index) => {
  URL.revokeObjectURL(uploadImages.value[index].url);
  uploadImages.value.splice(index, 1);
};
const chatMessages = ref([]);

// 只在读到末尾时跟随流式回复。用户上翻后，保留其阅读位置。
const followingChat = ref(true)
function trackChatPosition() {
  const body = chatBody.value
  if (!body?.clientHeight || !chatMessages.value.length) return
  followingChat.value = body.scrollHeight - body.scrollTop - body.clientHeight <= 32
}
function jumpToLatest() {
  followingChat.value = true
  chatBody.value.scrollTop = chatBody.value.scrollHeight
}
const scrollChat = () => nextTick(() => {
  const body = chatBody.value
  if (!followingChat.value || !body?.clientHeight || !chatMessages.value.length) return
  const proposal = body.querySelector('.message-row:last-child .proposal')
  if (proposal) body.scrollTop += proposal.getBoundingClientRect().top - body.getBoundingClientRect().top
  else body.scrollTop = body.scrollHeight
})
watch(chatBody, (body, _, onCleanup) => {
  if (!body) return
  followingChat.value = true
  // Markdown 延迟排版、输入框增高和切换全屏都会改变可视范围。
  let width = 0
  const observer = new ResizeObserver(() => {
    if (width !== body.clientWidth) {
      width = body.clientWidth
      if (width) chatComposer.value?.resizeTextarea()
    }
    if (followingChat.value) scrollChat()
    else trackChatPosition()
  })
  observer.observe(body)
  observer.observe(chatThread.value)
  onCleanup(() => observer.disconnect())
}, { flush: 'post' })
const { active, remember, savedSession, consume } = useChatReply('chufala:chat-task:' + userInfoStore.info.id, scrollChat);

const resumeChatTask = async () => {
  const { conversationId, messageId } = savedSession();
  if (!conversationId) return;
  if (messageId && !isPlanning.value) drawer.value = 'chat';
  isGenerating.value = true;
  try {
    await loadSession(conversationId);
    if (!messageId || currentSessionId.value !== conversationId) return;
    const aiMessage = chatMessages.value.find(msg => msg.id === messageId && msg.role === 'ai');
    if (aiMessage) await consume({ messageId, conversationId }, aiMessage);
  } finally {
    isGenerating.value = false;
  }
};

const sendMessage = async (text) => {
  const draft = chatInput.value
  const content = text || (referenced.value && chatInput.value.trim() && !chatInput.value.startsWith('请只对第')
    ? contextTitle.value + '：' + chatInput.value : chatInput.value);
  if (!content.trim() || isGenerating.value) return;
  if (uploadImages.value.some(img => !img.fileId)) {
    ElMessage.warning('请等待图片上传完成');
    return;
  }
  isGenerating.value = true;
  chatMessages.value.push({
    id: Date.now(), role: 'user', content,
    time: new Date().toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })
  });
  chatMessages.value.push({
    role: 'ai', content: '',
    time: new Date().toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })
  });
  // Always mutate Vue's proxy, not the raw object passed into the reactive array.
  const aiMessage = chatMessages.value[chatMessages.value.length - 1];
  followingChat.value = true
  scrollChat()
  if (!text) chatInput.value = '';
  const fileIds = uploadImages.value.map(img => img.fileId).filter(Boolean);
  // 模型参数只传文字模型，图片消息由服务端根据 fileIds 自动路由到豆包。
  const model = canUseDeepSeek.value ? selectedModel.value : 'qwen'
  answeringImage.value = fileIds.length > 0
  try {
    const response = await sendChatStream({
      message: content,
      conversationId: typeof currentSessionId.value === 'string' ? currentSessionId.value : null,
      model,
      planId: referenced.value ? currentHistoryId.value : null,
      ...(referenced.value && currentHistoryId.value && planVersion.value ? { baseVersion: planVersion.value, lockedIds: lockedIds.value } : {}),
      fileIds
    });
    if (!response.ok) throw new Error(response.status === 403 && model === 'deepseek' ? 'VIP_REQUIRED' : `HTTP ${response.status}`);
    const conversationId = response.headers.get('X-Conversation-Id');
    const messageId = response.headers.get('X-Message-Id');
    if (!conversationId || !messageId || (currentSessionId.value && currentSessionId.value !== conversationId)) {
      await response.body?.cancel()
      throw new Error('聊天会话标识不匹配')
    }
    currentSessionId.value = conversationId;
    aiMessage.id = messageId;
    if (!chatHistory.value.some(item => item.id === conversationId)) {
      chatHistory.value.unshift({
        id: conversationId,
        title: content.length > 13 ? content.substring(0, 13) + '...' : content,
        createTime: new Date().toISOString()
      });
    }
    uploadImages.value.forEach(img => URL.revokeObjectURL(img.url));
    uploadImages.value = [];
    await consume({ messageId, conversationId }, aiMessage, response);
  } catch (error) {
    console.error('Chat error:', error);
    aiMessage.generationStatus = 'FAILED';
    if (error.message === 'VIP_REQUIRED') {
      deepSeekDenied.value = true
      selectedModel.value = 'qwen'
      if (!text) chatInput.value = draft
    }
    aiMessage.content = error.message === 'VIP_REQUIRED'
      ? 'DeepSeek 需要高级会员权限。已切回 Qwen，请重新发送。'
      : /HTTP (429|503)/.test(error.message) ? '服务繁忙，请稍后重试' : '网络异常，请稍后再试';
  } finally {
    answeringImage.value = false
    isGenerating.value = false;
  }
};

const planVersion = ref(null);
const planningInfo = ref(null);
const lockedIds = ref([]);
const defaults = { pace: '标准', group: '普通', transport: '公交', maxWalkKm: '', mustVisit: '', avoid: '', continuousStay: false };
const rules = ref({ ...defaults });
const names = input => [...new Set(input.split(/[,，、]/).map(value => value.trim()).filter(Boolean))];
const restoreRules = data => {
  rules.value = data ? { ...defaults, ...data, maxWalkKm: data.maxWalkKm ?? '', mustVisit: (data.mustVisit || []).join('，'),
    avoid: (data.avoid || []).join('，') } : { ...defaults };
};
const newForm = () => ({
  destination: '张家界',
  startDate: dayjs().format('YYYY-MM-DD'),
  checkIn: dayjs().format('YYYY-MM-DD'),
  checkOut: dayjs().add(2, 'day').format('YYYY-MM-DD'),
  roomCount: 1,
  days: 3,
  people: 2,
  preferences: ['自然风光'],
  budget: 5000,
});

const travelForm = ref(newForm())
const savedForm = ref(null)
const screen = ref('create')
const editing = computed(() => screen.value === 'edit')
const viewing = computed(() => screen.value === 'view')
const planDestination = computed(() => savedForm.value?.destination)
const planStartDate = computed(() => savedForm.value?.startDate)
const planPeople = computed(() => savedForm.value?.people)
const planBudget = computed(() => savedForm.value?.budget)
const nights = computed(() => dayjs(travelForm.value.checkOut).diff(travelForm.value.checkIn, 'day'))
const preferenceRevision = ref('');
watch([() => travelForm.value.preferences, () => userInfoStore.info.id], () => {
  preferenceRevision.value = '';
}, { deep: true });
const tripEnd = computed(() => lastTravelDate(travelForm.value.startDate, travelForm.value.days));
const outsideTrip = date => {
  const value = dayjs(date).format('YYYY-MM-DD');
  return value < travelForm.value.startDate || value > tripEnd.value;
};
function resetStay() {
  travelForm.value.checkIn = travelForm.value.startDate
  travelForm.value.checkOut = tripEnd.value
}
watch([() => travelForm.value.startDate, () => travelForm.value.days], (_, [start, days]) => {
  const form = travelForm.value
  if (form.checkIn === start && form.checkOut === lastTravelDate(start, days)) resetStay()
}, { flush: 'sync' })
watch(() => travelForm.value.checkIn, date => {
  if (travelForm.value.checkOut < date) travelForm.value.checkOut = date;
}, { flush: 'sync' });
watch(() => travelForm.value.people, people => {
  if (people && travelForm.value.roomCount > people) travelForm.value.roomCount = people;
});

const tripIdeas = [
  { destination: '张家界', days: 3, budget: 5000, preferences: ['自然风光'], kind: '山野', caption: '在山间留一点慢下来的时间' },
  { destination: '杭州', days: 2, budget: 3500, preferences: ['历史文化', '美食探索'], kind: '城市', caption: '湖边散步，顺路尝尝当地味道' },
  { destination: '大理', days: 4, budget: 7000, preferences: ['自然风光', '休闲度假'], kind: '度假', caption: '把日程留给洱海和午后阳光' }
];

const applyTripIdea = (idea) => {
  Object.assign(travelForm.value, {
    destination: idea.destination, days: idea.days, budget: idea.budget, preferences: [...idea.preferences]
  })
  briefNotice.value = ''
  document.querySelector('.input-card')?.scrollIntoView({ behavior: 'instant', block: 'start' });
};
const isGenerating = ref(false);
const isPlanning = ref(false);
const planningProgress = ref('正在准备你的行程，请稍候。');
const planningStages = [
  { id: 'candidates', label: '搜集目的地线索', hint: '筛选景点和酒店候选', icon: MapLocation },
  { id: 'routes', label: '编排每日路线', hint: '为每天安排值得停留的地方', icon: Promotion },
  { id: 'logistics', label: '核对天气与交通', hint: '校验天气和景点间路程', icon: Van },
  { id: 'stays', label: '安排每日住宿', hint: '匹配行程中的酒店', icon: House },
  { id: 'budget', label: '核算旅行费用', hint: '汇总门票、住宿、交通与餐饮', icon: Ticket },
];
const planningStageByNode = {
  fetchCandidate: 0,
  PlanItineraryNode: 1,
  WeatherInquiryNode: 2,
  DistanceCalculationNode: 2,
  RecommendHotelNode: 3,
  CalculateBudgetNode: 4,
};
const planningStage = ref(0);
const planningSnapshot = ref(null);
const planningConnectionState = ref('connecting');
const planningFailure = ref('');
const planningConnectionLabel = computed(() => ({
  connecting: '正在连接', connected: '实时同步', reconnecting: '正在恢复连接', offline: '连接已中断', failed: '任务已中断',
})[planningConnectionState.value] || '正在连接');
const planningStageView = computed(() => planningStages.map((stage, index) => {
  const saved = planningSnapshot.value?.stages?.find(item => item.id === stage.id);
  return {
    ...stage,
    state: saved?.state || (index < planningStage.value ? 'COMPLETED' : index === planningStage.value ? 'RUNNING' : 'PENDING'),
    message: saved?.message || '',
    summary: saved?.summary || '',
    weatherDays: saved?.weatherDays || [],
  };
}));
const completedPlanningStages = computed(() => planningStageView.value.filter(stage => stage.state === 'COMPLETED').length);
const planningSummaries = computed(() => planningStageView.value.filter(stage => stage.state === 'COMPLETED' && stage.summary));
const refreshingWeather = ref(false);
const refreshWeather = async () => {
  const id = currentHistoryId.value;
  const days = itinerary.value;
  if (!id || refreshingWeather.value) return;
  const isCurrent = () => isPlannerMounted && id === currentHistoryId.value && itinerary.value === days;
  refreshingWeather.value = true;
  try {
    const { data } = await getPlanWeather(id);
    if (!isCurrent()) return;
    let count = 0;
    for (const day of days) {
      const update = data.find(item => item.day === day.day && item.temperature && item.weather
        && (!day.weatherDate || day.weatherDate === item.weatherDate));
      if (!update) continue;
      const { weatherDate, weather, temperature, weatherSource, weatherAttributions, weatherQueriedAt } = update;
      if (day.weather && (day.weather !== weather || day.temperature !== temperature)) {
        weatherChanges.value[day.day] = '预报已更新，原预报为 ' + day.weather + ' ' + (day.temperature || '')
      } else delete weatherChanges.value[day.day]
      Object.assign(day, { weatherDate, weather, temperature, weatherSource, weatherAttributions, weatherQueriedAt });
      count++;
    }
    if (!count) {
      ElMessage.info('暂未查到行程日期的预报，已保留原天气');
      return;
    }
    if (planningInfo.value?.notes) {
      const resolved = new Set(days.filter(day => day.temperature).map(day => '第' + day.day + '天暂无预报，出发前请核实'));
      planningInfo.value = { ...planningInfo.value, notes: planningInfo.value.notes.filter(note => !resolved.has(note)) };
    }
    showPlanNotice('已更新 ' + count + ' 天的天气，仅在当前页面显示');
  } catch {
    if (isCurrent()) ElMessage.error('天气刷新失败，已保留原天气，请稍后重试');
  } finally {
    refreshingWeather.value = false;
  }
};
const planningWeatherDays = computed(() => {
  const days = planningStageView.value.find(stage => stage.id === 'logistics')?.weatherDays;
  if (!Array.isArray(days)) return [];
  return days.filter(day => Number.isInteger(day.day) && day.day > 0
    && typeof day.weather === 'string' && day.weather.trim())
    .map(day => ({
      ...day,
      weather: day.weather.trim(),
      icon: weatherIcon(day.weather),
    }));
});
const planningStageStateLabel = state => ({ PENDING: '待开始', RUNNING: '进行中', COMPLETED: '已完成', FAILED: '未完成' })[state] || '待开始';
const PLANNING_TASK_KEY = 'chufala:planning-task:' + userInfoStore.info.id;
const restoredTask = ref(false)
const clearSavedPlanningTask = () => {
  try { sessionStorage.removeItem(PLANNING_TASK_KEY); }
  catch (error) { console.warn('清理本地规划任务失败', error); }
};
const activePlanningTaskId = ref('');
const savingPlan = ref(false);
const cancellingPlan = ref(false);
let planningLastEventId = '';
let planningConnection = null;
let planningReconnectTimer = null;
let planningReconnectAttempts = 0;
let planningConnectionVersion = 0;
let isPlannerMounted = true;

const closePlanningConnection = () => {
  planningConnectionVersion += 1;
  planningConnection?.close();
  planningConnection = null;
  if (planningReconnectTimer) clearTimeout(planningReconnectTimer);
  planningReconnectTimer = null;
};

const finishPlanningTask = () => {
  closePlanningConnection();
  activePlanningTaskId.value = '';
  cancellingPlan.value = false;
  savingPlan.value = false;
  planningLastEventId = '';
  clearSavedPlanningTask();
  isPlanning.value = false;
};

const schedulePlanningReconnect = error => {
  if (!activePlanningTaskId.value || !isPlannerMounted) return;
  if (error instanceof SseHttpError && error.status === 404) {
    void recoverPlan(activePlanningTaskId.value, true);
    return;
  }
  if (error instanceof SseHttpError && [401, 403].includes(error.status)) {
    planningConnectionState.value = 'offline';
    planningProgress.value = '登录状态已失效，请重新登录后连接进度。';
    return;
  }
  planningConnection = null;
  if (planningReconnectAttempts >= 5) {
    planningConnectionState.value = 'offline';
    planningProgress.value = '连接已中断，请重新连接原任务。';
    return;
  }
  planningConnectionState.value = 'reconnecting';
  planningProgress.value = '正在恢复进度连接，已完成的阶段会自动补回。';
  const delay = Math.min(1000 * 2 ** planningReconnectAttempts, 10000);
  planningReconnectAttempts = Math.min(planningReconnectAttempts + 1, 5);
  planningReconnectTimer = setTimeout(() => connectPlanningTask(activePlanningTaskId.value), delay);
};

const applyPlanningSnapshot = snapshot => {
  if (!snapshot || !Array.isArray(snapshot.stages)) return false;
  if (snapshot.seq < (planningSnapshot.value?.seq ?? -1)) return true;
  planningSnapshot.value = snapshot;
  const index = planningStages.findIndex(stage => stage.id === snapshot.currentStage);
  if (index >= 0) planningStage.value = index;
  const current = snapshot.stages.find(stage => stage.id === snapshot.currentStage);
  planningProgress.value = current?.message || '正在准备你的行程，请稍候。';
  return true;
};

const savePlanningStreamState = () => {
  try {
    const saved = JSON.parse(sessionStorage.getItem(PLANNING_TASK_KEY) || 'null');
    if (saved?.taskId !== activePlanningTaskId.value) return;
    sessionStorage.setItem(PLANNING_TASK_KEY, JSON.stringify({
      taskId: activePlanningTaskId.value,
      lastEventId: planningLastEventId,
    }));
  } catch (error) {
    console.warn('保存规划进度失败', error);
  }
};

const markPlanningStageFailed = () => {
  const currentStage = planningSnapshot.value?.currentStage || planningStages[Math.max(planningStage.value, 0)].id;
  const stages = planningStages.map(stage => {
    const saved = planningSnapshot.value?.stages?.find(item => item.id === stage.id);
    return { id: stage.id, state: stage.id === currentStage ? 'FAILED' : (saved?.state || 'PENDING'),
      message: saved?.message || '', summary: saved?.summary || '', weatherDays: saved?.weatherDays || [] };
  });
  planningSnapshot.value = { seq: planningSnapshot.value?.seq ?? 0, currentStage, stages };
  planningConnectionState.value = 'failed';
};


function displayPlan(data, id, source, update = false) {
  const schedules = (data.dailySchedules ?? []).map((day, i) => ({
    ...day, day: day.day ?? i + 1,
    activities: (day.activities ?? []).map(stop => ({
      ...stop, tags: Array.isArray(stop.tags) ? stop.tags : stop.tags?.split(',') || []
    }))
  }))
  const startDate = data.startDate ?? source.startDate
  const days = data.dayNum ?? source.dayNum ?? source.days ?? schedules.length
  const nextForm = {
    destination: data.destination ?? source.destination, startDate, days,
    budget: data.budget ?? source.budget, people: data.people ?? source.people,
    preferences: [...(data.planning?.preferences ?? source.preferences ?? [])],
    roomCount: data.roomCount ?? source.roomCount ?? 1, checkIn: data.checkIn ?? source.checkIn ?? startDate,
    checkOut: data.checkOut ?? source.checkOut ?? lastTravelDate(startDate, days)
  }
  weatherChanges.value = {}
  if (!update) {
    todayMode.value = false
    mapMode.value = false
    selectedDay.value = 0
    lockedIds.value = []
    drawer.value = ''
    if (referenced.value && !isGenerating.value) unlink()
    referenced.value = false
    screen.value = 'view'
    planningFailure.value = ''
    planningSnapshot.value = null
    nextTick(toTop)
  } else {
    lockedIds.value = lockedIds.value.filter(id => schedules.some(d => d.activities.some(a => a.id === id)))
  }
  activeActivity.value = null
  savedForm.value = nextForm
  currentHistoryId.value = id
  planVersion.value = data.version
  planningInfo.value = data.planning
  itinerary.value = schedules
  budgetSummary.value = data.budgetSummary
}

const showPlanningResult = data => {
  finishPlanningTask()
  displayPlan(data, data.planId, travelForm.value)
  if (visible) showPlanNotice('行程已保存')
  else if (taskReminder.value) {
    const notification = ElNotification({ title:'行程已保存', message:'点击查看' + planDestination.value + '行程', type:'success',
      onClick:() => { notification.close(); router.push('/guide') } })
  }
  taskReminder.value = false
  void loadHistory()
}

// 流过期、旧版完成事件缺少 ID 或已进入保存阶段时，只查原任务。
const recoverPlan = async (taskId, streamEnded = false) => {
  try {
    const result = await getPlanByTask(taskId);
    if (!isPlannerMounted || activePlanningTaskId.value !== taskId) return;
    if (result.data?.planId) {
      showPlanningResult(result.data);
      return;
    }
    if (!streamEnded) return;
    schedulePlanningReconnect();
  } catch (error) {
    if (!isPlannerMounted || activePlanningTaskId.value !== taskId) return;
    if (error.response?.status === 404) {
      finishPlanningTask();
      planningSnapshot.value = null;
      planningConnectionState.value = 'failed'
      planningFailure.value = '未找到这次规划，请从历史行程中查看或重新生成。';
    } else if (streamEnded) {
      schedulePlanningReconnect(error.response?.status ? new SseHttpError(error.response.status) : error);
    }
  }
};

const cancelPlanning = async () => {
  const taskId = activePlanningTaskId.value;
  if (!taskId || cancellingPlan.value || savingPlan.value) return;
  cancellingPlan.value = true;
  try {
    const result = await cancelPlan(taskId);
    if (!isPlannerMounted || activePlanningTaskId.value !== taskId) return;
    if (!result.data) {
      finishPlanningTask();
      markPlanningStageFailed();
      planningFailure.value = '已取消规划';
      return;
    }
    savingPlan.value = ['SAVING', 'COMPLETED'].includes(result.data);
    planningProgress.value = '正在核对最终结果…';
    await recoverPlan(taskId);
  } catch {
    if (!isPlannerMounted || activePlanningTaskId.value !== taskId) return;
    planningProgress.value = '尚未确认取消，继续查询原任务。';
    await recoverPlan(taskId);
  } finally {
    if (activePlanningTaskId.value === taskId) cancellingPlan.value = false;
  }
};

const connectPlanningTask = taskId => {
  if (!taskId || !isPlannerMounted) return;
  closePlanningConnection();
  const version = planningConnectionVersion;
  planningConnectionState.value = planningReconnectAttempts ? 'reconnecting' : 'connecting';
  planningConnection = authSse(`/api/agent/progress/${encodeURIComponent(taskId)}`, {
    lastEventId: planningLastEventId,
    onOpen: () => {
      if (version !== planningConnectionVersion) return;
      planningConnectionState.value = 'connected';
    },
    onMessage: (message, event, id) => {
      if (version !== planningConnectionVersion) return;
      if (event !== 'complete' && event !== 'failed' && id && /^[0-9]+$/.test(id) && planningLastEventId
        && BigInt(id) <= BigInt(planningLastEventId)) return;
      let handled = false;
      if (event === 'snapshot') {
        try {
          handled = applyPlanningSnapshot(JSON.parse(message));
          planningReconnectAttempts = 0;
        }
        catch (error) { console.error('解析规划进度失败', error); }
      } else if (event === 'progress') {
        try {
          const data = JSON.parse(message);
          if (!planningSnapshot.value) {
            planningProgress.value = data.message || planningProgress.value;
            const stage = planningStageByNode[data.node];
            if (Number.isInteger(stage)) planningStage.value = Math.max(planningStage.value, stage);
          }
          handled = true;
        } catch (error) { console.error('解析节点进度失败', error); }
      } else if (event === 'failed') {
        finishPlanningTask();
        markPlanningStageFailed();
        planningFailure.value = message || '行程规划失败，请调整需求后重试。';
        if (!visible && taskReminder.value) ElMessage.error(planningFailure.value);
      } else if (event === 'complete') {
        let data;
        try { data = JSON.parse(message); } catch { /* 由任务编号恢复 */ }
        if (data?.planId && Array.isArray(data.dailySchedules)) showPlanningResult(data);
        else {
          closePlanningConnection();
          void recoverPlan(taskId, true);
        }
      }
      if (handled && id && /^[0-9]+$/.test(id)) {
        planningLastEventId = id;
        savePlanningStreamState();
      }
    },
    onError: error => {
      if (version === planningConnectionVersion) schedulePlanningReconnect(error);
    },
    onClose: () => {
      if (version === planningConnectionVersion) schedulePlanningReconnect();
    },
  });
};

const retryPlanningConnection = () => {
  if (!activePlanningTaskId.value) return;
  planningReconnectAttempts = 0;
  connectPlanningTask(activePlanningTaskId.value);
};

const resumePlanningTask = async () => {
  if (!userInfoStore.info.id || !tokenStore.accessToken || budget.panel) return
  try {
    let saved = JSON.parse(sessionStorage.getItem(PLANNING_TASK_KEY) || 'null');
    // 升级前的单键没有账号信息，仅用任务号向原接口查归属，不读取其中的表单和进度。
    if (!saved && sessionStorage.getItem('chufala:planning-task')) {
      const legacy = JSON.parse(sessionStorage.getItem('chufala:planning-task'))
      if (!/^[a-f0-9-]{36}$/.test(legacy?.taskId)) return
      const { data } = await getPlanByTask(legacy.taskId, true)
      if (!isPlannerMounted || isPlanning.value || budget.panel || viewing.value || loadingDetail.value) return
      sessionStorage.removeItem('chufala:planning-task')
      if (data?.planId) return showPlanningResult(data)
      saved = { taskId: legacy.taskId }
      sessionStorage.setItem(PLANNING_TASK_KEY, JSON.stringify(saved))
    }
    if (!saved?.taskId) return;
    activePlanningTaskId.value = saved.taskId;
    planningLastEventId = /^[0-9]+$/.test(saved.lastEventId || '') ? saved.lastEventId : '';
    restoredTask.value = true
    isPlanning.value = true;
    planningProgress.value = '正在恢复上次的规划进度…';
    connectPlanningTask(saved.taskId);
  } catch (error) {
    if (error instanceof SyntaxError) clearSavedPlanningTask()
  }
};
const itinerary = ref([]);
const activeActivity = ref(null)
const currentHistoryId = ref(null)
const budgetSummary = ref(null)
const usage = computed(() => budgetUsage(budgetSummary.value?.total, planBudget.value))
const missingCostNote = computed(() => {
  const missing = budgetSummary.value?.missing
  if (!missing?.length) return ''
  return '未计入 ' + (missing.length > 1 ? missing.length + ' 项费用' : missing[0])
})
watch([currentHistoryId, planVersion, itinerary, lockedIds], () => {
  const id = currentHistoryId.value
  activeTrip.value = id && itinerary.value.length && planVersion.value ? {
    planId: id, baseVersion: planVersion.value, lockedIds: lockedIds.value, destination: planDestination.value,
    update: plan => {
      if (id === currentHistoryId.value && plan.version >= planVersion.value) displayPlan(plan, id, savedForm.value, true)
    }
  } : undefined
})
const dayNav = ref()
const dayStrip = ref()
const dayDate = (day, format = 'MM.DD') => planStartDate.value
  ? dayjs(planStartDate.value).add(day.day - 1, 'day').format(format) : day.weatherDate || ''
let visible = true
let readingY = 0
const setScroll = top => { if (visible) window.scrollTo({ top, behavior: 'instant' }) }
const toTop = () => setScroll(0)
function editPlan(create) {
  briefNotice.value = ''
  readingY = window.scrollY
  screen.value = create ? 'create' : 'edit'
  travelForm.value = create ? newForm() : { ...savedForm.value, preferences: [...savedForm.value.preferences] }
  restoreRules(create ? null : planningInfo.value?.constraints)
  preferenceRevision.value = ''
  nextTick(toTop)
}
function backToPlan() {
  planningFailure.value = ''
  detailError.value = null
  screen.value = 'view'
  nextTick(() => { setScroll(readingY); alignDate() })
}
function alignDate() {
  const strip = dayStrip.value
  const button = strip?.children[selectedDay.value]
  if (!button) return
  strip.scrollLeft += button.getBoundingClientRect().left - strip.getBoundingClientRect().left
    - (strip.clientWidth - button.offsetWidth) / 2
}
watch(selectedDay, () => {
  activeActivity.value = null
  nextTick(alignDate)
})
function topInset() {
  return document.querySelector('.header-nav').offsetHeight + dayNav.value.offsetHeight
}
function jump(id) {
  const el = document.getElementById(id)
  if (el && dayNav.value) setScroll(window.scrollY + el.getBoundingClientRect().top - topInset())
}
function scrollToDay(index) {
  selectedDay.value = index
  nextTick(() => jump(todayMode.value ? 'daily-progress' : 'itinerary-day-' + index))
}
function syncDay() {
  if (!visible || !dayNav.value || drawer.value || todayMode.value) return
  const top = topInset() + 4
  let day = 0
  for (let i = 1; i < itinerary.value.length; i++) {
    if (document.getElementById('itinerary-day-' + i)?.getBoundingClientRect().top > top) break
    day = i
  }
  selectedDay.value = day
}
const mapMode = ref(false)
function toggleMap() {
  if (window.innerWidth <= 960 || todayMode.value) drawer.value = 'map'
  else {
    mapMode.value = !mapMode.value
    nextTick(() => scrollToDay(selectedDay.value))
  }
}
function resize() {
  if (window.innerWidth <= 960) mapMode.value = false
  viewportWidth.value = window.innerWidth
  viewportHeight.value = window.innerHeight
  nextTick(syncDay)
}
async function openStop(item, index) {
  selectedDay.value = index
  await nextTick()
  activeActivity.value = item
  if (window.innerWidth <= 960) drawer.value = 'map'
  else {
    mapMode.value = true
    locate(item)
  }
}
function locate(item) {
  todayMode.value = false
  activeActivity.value = item
  drawer.value = ''
  nextTick(() => jump('stop-' + selectedDay.value + '-' + today.value.activities.indexOf(item)))
}

const showHistory = ref(false)
const historyList = ref([])
const latest = computed(() => historyList.value[0])
const loadingHistory = ref(false)
const historyError = ref(false)
const loadingDetail = ref(false)
const detailError = ref(null)
const budgetChoice = ref()
const budget = useInteractivePlan(
  () => isPlanning.value || isGenerating.value || loadingDetail.value,
  id => {
    void loadHistory()
    void applyHistory({ id, interactive: true })
  }
)
let historyVersion = 0
async function loadHistory() {
  const version = ++historyVersion
  loadingHistory.value = true
  historyError.value = false
  try {
    const result = await getPlanHistoryService()
    if (version === historyVersion) historyList.value = result.data || []
  } catch {
    if (version === historyVersion) historyError.value = true
  } finally {
    if (version === historyVersion) loadingHistory.value = false
  }
}
async function applyHistory(item) {
  if (isPlanning.value || loadingDetail.value || isGenerating.value) return
  showHistory.value = false
  drawer.value = ''
  detailError.value = null
  loadingDetail.value = true
  toTop()
  const id = String(item.id)
  try {
    const { data } = await getHistoricalItineraryService(id)
    if (!isPlannerMounted) return
    if (item.interactive && (String(data?.planId) !== id || data?.planning?.workflow !== 'budget-lg-v1')) throw new Error()
    if (!data || (data.planId != null && String(data.planId) !== id)) throw new Error()
    displayPlan(data, id, item)
  } catch {
    detailError.value = item
  } finally {
    loadingDetail.value = false
  }
}
// 禁用当前时间之前的日期+时间
const disabledBeforeNow = (date) => {
  const today = new Date();
  today.setHours(0, 0, 0, 0);
  return date < today;
}

// 先展开字段所在分组，再定位错误。
function invalid(problem, selector) {
  planningFailure.value = ''
  planToast?.close()
  planToast = ElMessage.warning({ message: problem, placement: 'bottom', customClass: 'journal-toast' })
  nextTick(() => {
    const input = document.querySelector('.input-card ' + selector)
    const section = input?.closest('details')
    if (section) section.open = true
    input?.focus({ preventScroll:true })
    input?.scrollIntoView({ block:'center', behavior:'instant' })
  })
}
const generateItinerary = async (interactive = false) => {
  if (isPlanning.value || isGenerating.value) return;
  planToast?.close()
  const { days, ...form } = travelForm.value;
  const userPlan = { ...form, destination: form.destination.trim(), dayNum: days };
  const values = rules.value;
  const mustVisit = names(values.mustVisit);
  const avoid = names(values.avoid);
  const maxWalkKm = values.transport === '步行' && values.maxWalkKm !== '' ? values.maxWalkKm : null;
  if (mustVisit.some(name => avoid.includes(name))) return invalid('请确认同一景点是必去还是避开', '.must');
  if (maxWalkKm != null && !(maxWalkKm > 0 && maxWalkKm <= 100)) return invalid('请填写大于 0 且不超过 100 公里的上限', '.constraints input[type=number]');
  if ([mustVisit, avoid].some(list => list.length > 12 || list.some(name => name.length > 50)))
    return invalid('必去、避开各最多填写 12 个景点，每项不超过 50 字', avoid.length > 12 || avoid.some(n => n.length > 50) ? '.avoid' : '.must');
  if (Object.keys(defaults).some(key => values[key] !== defaults[key]))
    userPlan.constraints = { ...values, mustVisit, avoid, maxWalkKm };
  const problem = validatePlan(userPlan);
  if (problem) return invalid(problem, /房间/.test(problem) ? '.stay input' : /入住/.test(problem) ? '.stay .el-date-editor input' :
    !form.destination.trim() ? '.destination input' : !days ? '.days input' : '.people input')
  if (userPlan.destination.length > 50) return invalid('目的地不超过 50 字', '.destination input')
  if (form.budget == null) return invalid('请填写同行总预算', '.budget input')
  if (interactive === true) {
    if (!budget.create(userPlan, preferenceRevision.value)) invalid('请核对预算、偏好和可用的规划方式', '.budget input')
    return
  }
  toTop()
  closePlanningConnection();
  restoredTask.value = false
  taskReminder.value = false
  isPlanning.value = true;
  planningFailure.value = '';
  planningSnapshot.value = null;
  planningConnectionState.value = 'connecting';
  planningReconnectAttempts = 0;
  planningProgress.value = '正在准备你的行程，请稍候。';
  planningStage.value = -1;
  planningLastEventId = '';
  try {
    const revision = preferenceRevision.value;

    const result = await getTripPlanService(userPlan, revision);
    if (!isPlannerMounted) return
    const taskId = result.data;
    if (!taskId) throw new Error('未收到规划任务 ID');
    activePlanningTaskId.value = taskId;
    try {
      sessionStorage.setItem(PLANNING_TASK_KEY, JSON.stringify({ taskId }));
    } catch (error) {
      console.warn('保存规划任务失败，刷新后将无法恢复进度', error);
    }
    connectPlanningTask(taskId);
  } catch (error) {
    if (!isPlannerMounted) return
    finishPlanningTask();
    planningConnectionState.value = 'failed'
    planningFailure.value = error.response?.data?.message || (typeof error.code === 'number' && error.message) || '行程规划启动失败，请稍后重试。';
    if (!visible && taskReminder.value) ElMessage.error(planningFailure.value);
  }
}

const exporting = ref(false)
const exportImage = async () => {
  const id = currentHistoryId.value
  if (!id || exporting.value) return
  exporting.value = true
  try {
    ElMessage.primary('正在生成图片，请稍候...');
    const params = new URLSearchParams({ id, token: tokenStore.accessToken })
    const response = await fetch(`${config.screenshotBaseUrl}/screenshot?${params}`);
    if (!response.ok || !response.headers.get('content-type')?.startsWith('image/png')) throw new Error('Export failed');
    const blob = await response.blob();
    const url = window.URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `trip-${id}.png`;
    a.click();
    window.URL.revokeObjectURL(url);
    ElMessage.success('导出成功');
  } catch {
    ElMessage.error('暂时无法生成图片，请稍后重试')
  } finally {
    exporting.value = false
  }
};

const navigateToDestination = (activity) => {
  const destinationName = activity.name;
  const destinationPosition = activity.position;

  if (!destinationPosition) {
    ElMessage.warning('该地点暂无导航信息');
    return;
  }

  const url = `https://uri.amap.com/navigation?to=${destinationPosition.join(',')},${encodeURIComponent(destinationName)}&mode=car&policy=1&src=mypage&coordinate=gaode&callnative=1`;

  if (/Android/i.test(navigator.userAgent) || /iPhone|iPad|iPod/i.test(navigator.userAgent)) {
    window.location.href = url;
  } else {
    window.open(url, '_blank');
  }
};

onMounted(() => {
  window.addEventListener('resize', resize)
  window.addEventListener('scroll', syncDay, { passive: true })
  resumePlanningTask()
  void loadHistory()
  void loadChatHistory()
  void resumeChatTask()
})
onActivated(() => { visible = true })
onDeactivated(() => { planToast?.close(); visible = false; drawer.value = ''; showHistory.value = false })
onUnmounted(() => {
  planToast?.close()
  activeTrip.value = undefined
  isPlannerMounted = false
  closePlanningConnection()
  window.removeEventListener('resize', resize)
  window.removeEventListener('scroll', syncDay)
})
</script>

<style scoped src="../styles/guide.css"></style>
<style scoped>
.guide-toolbar .task-btn, .budget-start { color: #194dbd; background: #ecf3ff; }
.input-card .interactive-entry { margin-top: 16px; }
.input-card .budget-start { width: 100%; margin-top: 12px; font-weight: 600; }
.chat-title { flex: 1; font-size: 19px; white-space: nowrap; }
.chat-tools { display: flex; align-items: center; gap: 4px; }
.chat-tools button { min-height: 38px; padding-inline: 10px; }
.chat-tools button:nth-child(2) { color: var(--journal-blue); }
.chat-tools .expand-chat { width: 38px; margin-left: 4px; }
.chat-main {
  --chat-gutter: clamp(24px, 2.5vw, 40px);
  height: 100%; max-width: 960px; margin: auto;
  padding-bottom: max(20px, env(safe-area-inset-bottom));
}
.conversation { display: flex; flex-direction: column; height: 100%; }
.empty-chat { margin: auto; padding: 24px 0; text-align: center; }
.reference {
  flex: none; margin: 12px var(--chat-gutter) 0; padding-inline: 4px;
  background: #eff5ff; border-radius: 12px; gap: 0;
}
.reference button { padding-inline: 10px; font-size: 13px; }
.reference button:first-child { margin-right: auto; color: #174fb8; font-weight: 600; text-align: left; }
.reference button.rain { color: #1c50bd; }
.chat-body {
  flex: 1; min-height: 0; overflow-y: auto; overscroll-behavior: contain; padding-inline: var(--chat-gutter);
}
.chat-body:focus-visible { outline: 2px solid #9abfff; outline-offset: -2px; }
.chat-thread { display: flex; flex-direction: column; min-height: 100%; gap: 24px; padding-block: 26px 14px; }
.chat-welcome { margin: auto; width: min(100%, 460px); text-align: center; }
.chat-welcome::before {
  content: ''; display: block; margin: 0 auto 20px; width: 142px; height: 84px;
  border-radius: 54px; background: url('../assets/guide-lake.svg') center / cover;
}
.chat-welcome h2 { font-size: 26px; }
.chat-welcome p { margin: 8px 0; font-size: 14px; }
.chat-welcome .limited { font-size: 13px; }
.quick-actions { display: grid; gap: 10px; margin-top: 24px; }
.quick-actions button {
  justify-content: flex-start; gap: 14px; padding: 14px 18px; text-align: left; font-size: 15px;
  background: #f6f9fd; border: 1px solid #e6edf6; transition: background .16s, border-color .16s;
}
.quick-actions .el-icon { color: #245dd0; font-size: 19px; }
.quick-actions button:nth-child(2) .el-icon { color: #0a847b; }
.quick-actions button:nth-child(3) .el-icon { color: #b76b16; }
.quick-actions button:hover { border-color: #a6c6fd; color: var(--journal-blue); }
.message-row { display: flex; gap: 14px; max-width: 100%; }
.message-row.user { align-self: flex-end; flex-direction: row-reverse; max-width: 85%; }
.message-avatar { flex: none; width: 36px; height: 36px; object-fit: cover; border-radius: 50%; }
.message-row.ai:has(.proposal) .message-avatar { display: none; }
.message-content { min-width: 0; display: flex; flex-direction: column; gap: 4px; }
.message-row.ai .message-content { flex: 1; flex-flow: row wrap; align-items: center; gap: 4px 12px; }
.message-content :deep(.reply-details) { margin-top: 0; }
.message-content :deep(.reply-details:has(.proposal, .booking-draft)) { width: 100%; }
.message-bubble { width: 100%; min-width: 0; font-size: 16px; line-height: 1.7; overflow-wrap: anywhere; }
.message-row.ai .message-bubble { padding-top: 4px; }
.message-row.user .message-bubble {
  background: #eaf2ff; color: #17385f; padding: 11px 17px; border-radius: 18px 5px 18px 18px;
}
.message-meta { display: flex; align-items: center; gap: 12px; font-size: 12px; color: #667c95; }
.message-meta button { color: #225bc2; font-size: 13px; min-height: 32px; padding-inline: 8px; }
.message-row.user .message-meta { align-self: flex-end; }
.chat-footer {
  flex: none; position: relative; margin: 10px var(--chat-gutter) 0; padding: 12px 10px 10px;
  background: white; border: 1px solid #d5e0f0; border-radius: 22px;
  box-shadow: 0 5px 24px #1c41660d, 0 1px 4px #173f6b08;
  transition: border-color .22s, box-shadow .22s;
}
.chat-latest {
  margin-left: auto; min-height: 40px; padding-inline: 12px; font-size: 13px;
  background: #eff5ff; color: #1c50bd;
}
.chat-footer:has(textarea:focus) { border-color: #80aaff; box-shadow: 0 0 0 3px #e8f1ff, 0 6px 18px #16478a0d; }
.chat-input :deep(.el-textarea__inner) {
  padding: 2px 6px; box-shadow: none; background: transparent; font: 16px/1.55 var(--font-sans); color: var(--journal-ink);
}
.chat-input :deep(textarea::placeholder) { color: #73859c; }
.composer-hint { margin-left: auto; margin-right: 6px; color: #657b92; font-size: 12px; }
.composer-actions { display: flex; align-items: center; gap: 8px; margin-top: 10px; }
.composer-actions .send-btn {
  min-height: 40px; padding: 0 20px; color: white; border-radius: 13px; white-space: nowrap;
  background: var(--journal-blue); font-weight: 600; box-shadow: 0 3px 9px #215ae323;
}
.composer-actions .send-btn:enabled:hover { color: white; background: #164fcf; }
.composer-actions .send-btn:disabled { opacity: 1; color: #597496; background: #e4edfb; box-shadow: none; }
.image-note { margin: 8px 5px 0; font-size: 12px; color: #526986; }

/* Markdown Styles */
.markdown-body {
  line-height: 1.8;
  color: #20364e;
}

.markdown-body :deep(p) { margin: 0 0 10px; }

:deep(.markdown-body h1),
:deep(.markdown-body h2),
:deep(.markdown-body h3),
:deep(.markdown-body h4) {
  margin: 20px 0 10px;
  font-weight: 700;
  color: var(--c-ink);
  border-bottom: none;
}

:deep(.markdown-body h3) {
    font-size: 1.1em;
}

:deep(.markdown-body h4) {
    font-size: 1em;
}

:deep(.markdown-body ul),
:deep(.markdown-body ol) {
  padding-left: 24px;
  margin-bottom: 16px;
}

:deep(.markdown-body li) {
  margin-bottom: 6px;
}

:deep(.markdown-body strong) {
  font-weight: 600;
  color: #000;
}

:deep(.markdown-body code) {
  color: var(--c-accent);
  background-color: rgba(230, 162, 60, 0.1);
  padding: 2px 6px;
  border-radius: 4px;
  font-family: SFMono-Regular,Consolas,Liberation Mono,Menlo,monospace;
}

:deep(.markdown-body pre) {
  background-color: var(--c-ink);
  color: var(--c-ink-4);
  padding: 16px;
  border-radius: 8px;
  margin: 16px 0;
  overflow: auto;
  font-size: 85%;
  line-height: 1.45;
}

:deep(.markdown-body pre code) {
  color: inherit;
  background-color: transparent;
  padding: 0;
  margin: 0;
  font-size: 100%;
  word-break: normal;
  white-space: pre;
  border: 0;
}

:deep(.markdown-body blockquote) {
  padding: 12px 16px;
  color: var(--c-ink-3);
  background-color: var(--c-bg-sub);
  border-left: 4px solid var(--c-primary-600);
  border-radius: 4px;
  margin: 16px 0;
}

:deep(.markdown-body a) {
  color: var(--c-primary-600);
  text-decoration: none;
  font-weight: 500;
}

:deep(.markdown-body a:hover) {
  text-decoration: underline;
}

:deep(.markdown-body table) {
  display: block;
  width: 100%;
  overflow: auto;
  margin-bottom: 16px;
  border-radius: 8px;
  box-shadow: 0 0 0 1px var(--c-line);
  border-spacing: 0;
  border-collapse: collapse;
}

:deep(.markdown-body th) {
  background-color: var(--c-bg-sub);
  font-weight: 600;
  color: var(--c-ink-2);
  border: 1px solid var(--c-line);
  padding: 12px;
}

:deep(.markdown-body td) {
  border: 1px solid var(--c-line);
  padding: 12px;
  color: var(--c-ink-2);
}

:deep(.markdown-body tr:nth-child(2n)) {
  background-color: var(--c-bg-sub);
}

/* Disabled States */
.disabled-card,
.disabled-item {
  opacity: 0.6;
  cursor: not-allowed !important;
  pointer-events: none;
}

/* Streaming Cursor */
.streaming-cursor::after {
  content: '';
  display: inline-block;
  width: 8px;
  height: 16px;
  background-color: var(--c-primary-600);
  margin-left: 4px;
  vertical-align: middle;
  animation: blink 1s step-end infinite;
  border-radius: 1px;
}

@keyframes blink {
  0%, 100% { opacity: 1; }
  50% { opacity: 0; }
}

.loading-state { max-width: 920px; margin: auto; text-align: left; }
.loading-state > label { display: flex; align-items: center; gap: 6px; font-size: 14px; color: #506985; min-height: 44px; cursor: pointer; }
.loading-state input[type=checkbox] { width: 16px; height: 16px; margin: 0; accent-color: var(--journal-blue); }
.loading-state > .actions { margin-top: 12px; }
.loading-state__topline { display: flex; justify-content: space-between; align-items: center; gap: 12px; width: 100%; }
.loading-state__eyebrow { display: inline-flex; align-items: center; gap: 9px; color: #287d8b; font-size: 12px; font-weight: 700; letter-spacing: .04em; }
.loading-state__pulse { width: 8px; height: 8px; flex: 0 0 8px; border-radius: 50%; background: #4a9ca5; box-shadow: 0 0 0 5px rgba(74, 156, 165, .13); animation: planning-pulse 2.4s ease-in-out infinite; }
.loading-state h2 { margin: 17px 0 7px; font-size: 25px; }
.loading-state__current { max-width: none !important; color: #627c88; font-size: 13px; }
.planning-route-visual { display: none; }
@media (min-width: 1024px) and (prefers-reduced-motion: no-preference) {
  .planning-route-visual {
    display: block;
    position: relative;
    height: 88px;
    margin: 12px 0 2px;
    overflow: hidden;
    border: 1px solid #dcebe8;
    border-radius: 12px;
    background: radial-gradient(circle at 84% 24%, rgba(247, 200, 117, .13), transparent 28%), #f7fbf9;
  }
}
.planning-connection { padding: 5px 10px; border: 1px solid #cfe5de; border-radius: var(--r-full); color: #367c6d; background: #f2faf5; font-size: 11px; white-space: nowrap; }
.planning-connection--reconnecting, .planning-connection--offline { border-color: #eadab7; color: #9a6c2d; background: #fff9ed; }
.planning-connection--failed { border-color: #eed2ca; color: #a05a4e; background: #fff8f4; }
.planning-workbench { display: grid; grid-template-columns: minmax(0, 1.25fr) minmax(220px, .75fr); gap: 17px; width: 100%; margin-top: 24px; }
.planning-steps { display: grid; gap: 8px; width: 100%; margin: 0; padding: 0; list-style: none; }
.planning-steps li { display: grid; grid-template-columns: 34px minmax(0, 1fr) auto; align-items: center; gap: 11px; min-height: 64px; padding: 10px 13px; border: 1px solid #e4eceb; border-radius: 11px; background: #f8fafd; color: #586d82; transition: border-color .25s, background-color .25s, box-shadow .25s; }
.planning-step__index { display: grid; place-items: center; width: 33px; height: 33px; border: 1px solid #dce6e4; border-radius: 50%; color: #586d82; background: #fff; font: 700 11px var(--font-num); }
.loading-state .planning-step__index i { margin: 0; font-size: 16px; }
.planning-step__copy { display: grid; gap: 3px; min-width: 0; }
.planning-step__copy strong { font-size: 14px; color: inherit; }
.planning-step__copy small { overflow: hidden; color: #586d82; font-size: 13px; line-height: 1.45; text-overflow: ellipsis; white-space: nowrap; }
.planning-step__state { font-size: 12px; white-space: nowrap; }
.planning-steps li.planning-step--running { border-color: #a9caf8; background: #edf5ff; color: #2055a1; box-shadow: inset 3px 0 #3979e1, 0 9px 24px -18px rgba(27, 95, 103, .5); }
.planning-step--running .planning-step__index { border-color: #9cc8c8; color: #287c83; background: #e1f1ec; animation: planning-pulse 2.4s ease-in-out infinite; }
.planning-steps li.planning-step--completed { border-color: #c9e3d8; background: #f5faf6; color: #38806b; }
.planning-step--completed .planning-step__index { border-color: #add7bd; color: #2f8061; background: #e7f5e9; }
.planning-steps li.planning-step--failed { border-color: #eac8c2; color: #a65f55; background: #fff7f4; }
.planning-evidence { display: flex; flex-direction: column; min-width: 0; padding: 18px; border: 1px solid #dce8e2; border-radius: 13px; background: #f4f8fb; }
.planning-evidence__header { display: flex; justify-content: space-between; gap: 10px; padding-bottom: 13px; border-bottom: 1px dashed #d4e2da; color: #426b73; font-size: 13px; font-weight: 700; }
.planning-evidence__header strong { font: 700 12px var(--font-num); }
.planning-evidence__items { display: grid; align-content: start; gap: 8px; padding-top: 14px; }
.planning-evidence-enter-active { transition: opacity var(--dur-slow) var(--ease-out), transform var(--dur-slow) var(--ease-out); }
.planning-evidence-enter-from { opacity: 0; transform: translateY(8px); }
.planning-evidence__item { display: flex; align-items: flex-start; gap: 9px; padding: 8px 9px; border: 1px solid #e3eee8; border-radius: 9px; background: rgba(255, 255, 255, .7); }
.planning-evidence__item > .el-icon { flex: 0 0 24px; width: 24px; height: 24px; border-radius: 7px; color: #498c79; background: #e8f5eb; }
.loading-state .planning-evidence__item i { margin: 0; font-size: 13px; }
.planning-evidence__item span { display: grid; gap: 2px; min-width: 0; }
.planning-evidence__item strong { color: #44706e; font-size: 12px; }
.planning-evidence__item small { color: #586d82; font-size: 13px; line-height: 1.45; }
.planning-evidence__empty { max-width: none !important; margin: 18px 0; color: #586d82; font-size: 13px; line-height: 1.7; }
.planning-weather { min-width: 0; margin-top: 16px; padding-top: 14px; border-top: 1px dashed #d4e2da; }
.planning-weather__heading { display: flex; justify-content: space-between; gap: 8px; align-items: baseline; margin-bottom: 10px; }
.planning-weather__heading strong { color: #416a73; font-size: 13px; }
.planning-weather__heading span { color: #8da49f; font-size: 12px; }
.planning-weather__days { display: flex; gap: 8px; overflow-x: auto; padding: 1px 1px 8px; scrollbar-width: thin; }
.planning-weather__day { display: flex; flex: 0 0 88px; flex-direction: column; align-items: center; gap: 3px; min-height: 106px; padding: 9px 5px; border: 1px solid #dde9e6; border-radius: 10px; background: #fff; text-align: center; }
.planning-weather__day > span { align-self: flex-start; color: #87a1a2; font: 700 9px var(--font-num); letter-spacing: .04em; }
.planning-weather__day img { width: 31px; height: 31px; object-fit: contain; }
.loading-state .planning-weather__day i { display: grid; place-items: center; width: 31px; height: 31px; margin: 0; color: #8aa7aa; font-size: 23px; }
.planning-weather__day strong { color: #3a6870; font-size: 13px; }
.planning-weather__day small { color: #91a1a0; font-size: 12px; }
.planning-evidence__footer { margin-top: auto; padding-top: 16px; color: #586d82; font-size: 12px; line-height: 1.55; }
.planning-retry { border: 1px solid #d5deeb; }
.planning-retry:hover { background: #f0f9f7; }
.planning-failure { margin-top: 12px !important; padding: 9px 13px; border: 1px solid #eed2ca; border-radius: 7px; color: #a05a4e !important; background: #fff8f4; }
@keyframes planning-pulse { 50% { box-shadow: 0 0 0 7px rgba(74, 156, 165, .06); } }
/* Upload Styles */
.upload-preview-list {
  display: flex;
  gap: 10px;
  padding: 0 5px 8px;
  background: #fff;
}
.preview-item {
  position: relative;
  width: 60px;
  height: 60px;
  border-radius: 10px;
  overflow: hidden;
  border: 1px solid var(--c-line-2);
}
.preview-img {
  width: 100%;
  height: 100%;
}
.loading-mask {
  position: absolute;
  top: 0;
  left: 0;
  width: 100%;
  height: 100%;
  background: rgba(0,0,0,0.5);
  display: flex;
  align-items: center;
  justify-content: center;
  color: #fff;
}
.preview-item .delete-mask {
  position: absolute; right: 2px; top: 2px; padding: 0; height: 26px; width: 26px;
  min-height: 0; border-radius: 50%; color: white; background: #132847ac;
}
.preview-item .delete-mask:hover { background: #132847; }
.chat-uploader {
  display: flex;
  align-items: center;
}
.chat-uploader .upload-btn { color: #486480; min-height: 40px; width: 40px; padding: 0; border-radius: 12px; }
.upload-btn:enabled:hover { color: var(--journal-blue); background: #edf4ff; }
@media (max-width:760px) {
  .planning-workbench { grid-template-columns:minmax(0,1fr); }
  .planning-steps { min-width:0; }
  .planning-step__copy small { white-space:normal; }
  .planning-evidence { min-width:0; }
  .loading-state h2 { font-size:20px; }
  .chat-title { font-size: 17px; }
  .chat-tools { gap: 0; }
  .chat-tools button { padding-inline: 7px; font-size: 13px; }
  .chat-main { --chat-gutter: 16px; padding-bottom: max(14px, env(safe-area-inset-bottom)); }
  .chat-thread { padding-block: 18px 10px; gap: 18px; }
  .chat-welcome h2 { font-size: 21px; }
  .chat-welcome::before { display: none; }
  .quick-actions button { padding: 12px; font-size: 14px; gap: 10px; }
  .message-avatar { display: none; }
  .message-bubble { font-size: 15px; }
  .message-row.user { max-width: 92%; }
  .chat-latest { width: 36px; padding: 0; margin-left: 0; }
  .composer-actions .send-btn { margin-left: auto; }
  .reference button:first-child { flex: 1; justify-content: flex-start; padding-right: 0; }
  .reference button { font-size: 12px; padding-inline: 7px; }
  .reference button.rain { order: 1; width: 100%; border-top: 1px solid #dce7fb; border-radius: 0; }
  .planning-steps li { padding: 10px; gap: 8px; }
  .planning-step__copy small { font-size: 12px; }
}
@media (max-width: 400px) {
  .chat-tools button .el-icon { display: none; }
}
@media (max-width: 375px) {
  .composer-actions { gap: 4px; }
  .composer-actions .send-btn { padding-inline: 14px; }
}
@media (prefers-reduced-motion:reduce) {
  .loading-state__pulse, .planning-step--running .planning-step__index { animation:none; }
}
</style>
