<template>
  <div class="dashboard">
    <div class="header-bar">
      <div class="header-left">
        <h1>情绪温度</h1>
        <div class="header-meta">
          <span class="date">{{ headerDate }}</span>
          <span v-if="isStale" class="stale-tag">非当日</span>
        </div>
      </div>
      <div class="header-right">
        <div class="temperature-display" :class="tempClass">
          <span class="temp-value">{{ currentTemp }}</span>
          <span class="temp-unit">°</span>
        </div>
        <div v-if="tempDrift" class="temp-drift"
          title="这条记录还是旧引擎落的分，没按五维重算；跑一次 recalc-all 就与页头一致（± 也在对齐后才显示）">
          落库 {{ recordTempText }}（未重算）
        </div>
        <div class="stage-badge" :style="{ background: stageColor }">
          {{ currentStage || '暂无数据' }}
          <small v-if="currentLabel">{{ currentLabel }}</small>
        </div>
        <div class="delta" v-if="delta !== null">
          <span :class="delta > 0 ? 'up' : delta < 0 ? 'down' : ''">
            {{ delta > 0 ? '↑' : delta < 0 ? '↓' : '→' }}
            {{ Math.abs(delta).toFixed(1) }}
          </span>
        </div>
      </div>
    </div>

    <div v-if="loadErrorShort" class="load-error">
      记录没读回来，下面的"暂无数据 / 未评"是读不到、不是真的没录：{{ loadErrorShort }}
      <span class="load-error-hint">若这句提到 Unknown column，说明库还没跟上 schema.sql（含五维那一步迁移）。</span>
    </div>

    <!-- 外溢①：🔔 待裁决持仓——昨晚写的次日决策，今天一早先看它 -->
    <div v-if="pendingList.length" class="pending-card">
      <div class="pending-head">🔔 待裁决持仓 <span class="pending-count">{{ pendingList.length }} 条</span></div>
      <div v-for="p in pendingList" :key="p.id" class="pending-body">
        <div class="pending-title">
          <b class="tape-link" @click="openStockTape(p.stockCode, p.stockName, p.tradeDate)">{{ p.stockName }}</b> <span class="muted tape-link" @click="openStockTape(p.stockCode, p.stockName, p.tradeDate)">{{ p.stockCode }}</span>
          <span v-if="p.boardNum" class="pending-board">{{ p.boardNum }}板</span>
          <span v-if="p.industry" class="pending-ind">{{ p.industry }}</span>
          <span class="pending-date">决策日 {{ (p.tradeDate || '').slice(5) }}</span>
        </div>
        <div class="pending-plan">
          <span v-if="p.planOpen" class="pend-tier">高开→{{ p.planOpen }}</span>
          <span v-if="p.planBreak" class="pend-tier">炸板→{{ p.planBreak }}</span>
          <span v-if="p.planLow" class="pend-tier">平开/低开→{{ p.planLow }}</span>
          <span v-if="p.planFall" class="pend-tier">跌停→{{ p.planFall }}</span>
          <span v-if="!p.planOpen && !p.planBreak && !p.planLow && !p.planFall && p.nextDayPlan"
                class="pend-tier">{{ p.nextDayPlan }}</span>
        </div>
        <el-button type="primary" plain size="small" @click="goReview(p)">去处理 →</el-button>
      </div>
    </div>

    <!-- 待裁决空了以后的痕迹行：裁决关闭不等于没发生过，也保住跳台账的入口 -->
    <div v-else-if="executedList.length" class="pending-card done-card">
      <div class="pending-head done-head">✅ 最近已裁决 <span class="pending-count">{{ executedList.length }} 条</span></div>
      <div v-for="p in executedList" :key="p.id" class="pending-body done-body">
        <div class="pending-title">
          <b class="tape-link" @click="openStockTape(p.stockCode, p.stockName, p.tradeDate)">{{ p.stockName }}</b> <span class="muted tape-link" @click="openStockTape(p.stockCode, p.stockName, p.tradeDate)">{{ p.stockCode }}</span>
          <span class="done-act">{{ p.actualAction }}</span>
          <span class="pending-date">决策日 {{ (p.tradeDate || '').slice(5) }}</span>
        </div>
        <el-button type="primary" plain size="small" @click="goLedger">去台账 →</el-button>
      </div>
    </div>

    <!-- 曲线：紧贴页头温度下方；点可以点——点了切到那天的仪表盘 -->
    <div class="chart-section">
      <div class="chart-controls">
        <el-button v-if="selectedDate" size="small" link type="primary" @click="backToToday">
          回到当日
        </el-button>
      </div>
      <TemperatureChart :data="curveData" :active-date="headRecord?.tradeDate" @select-date="onSelectDate" />
    </div>

    <!-- 五维生态卡：曲线下方整排排布（维度序 1..5：大盘/日内核心/连板/首板/高位） -->
    <p v-if="scoring.detail?.preview && headRecord?.temperature != null" class="muted">该日缺少评分分解留档，子项为当前规则预览。</p>
    <IndicatorCards :record="headRecord" />

    <div class="bottom-row" :class="{ solo: !$canRule }">
      <StageLocator :stage="currentStage" :direction="headRecord?.stageDirection" :record="headRecord" />
      <!-- 操作建议整块是「阶段 → 基调/仓位/动作/警示」的映射，就是策略本身，只对超管显示。
           闸在这里而不是组件根元素：StageAdvice 内部还有一条 v-else 的「暂无数据，请先录入当日指标」，
           只闸 v-if 那一支会让普通用户读到一句假的空状态（2651291 就是这颗配对之外的分支漏了）。 -->
      <StageAdvice v-if="$canRule" :advice="advice" :record="headRecord" />
    </div>
  </div>
</template>

<script setup>
import { ref, computed, onMounted, watch } from 'vue'
import { useRouter } from 'vue-router'
import { recordApi } from '../api/modules'
import { useScoringStore } from '../stores/scoring'
import { stageColorOf, seqOnly, bandOfRecord } from '../utils/stages'
import { useTemperatureBands } from '../utils/temperatureBands'
import { canSeeRules } from '../utils/ruleVisibility'
import { openStockTape } from '../utils/stockTape'
import TemperatureChart from '../components/TemperatureChart.vue'
import IndicatorCards from '../components/IndicatorCards.vue'
import StageLocator from '../components/StageLocator.vue'
import StageAdvice from '../components/StageAdvice.vue'

// 本地日期，不能用 toISOString()：那是 UTC，00:00–07:59 会算成前一天
const todayStr = new Date().toLocaleDateString('en-CA')
// 拉全量：范围开关已去掉，「拉多少」就是 ≪/− 能翻多远。默认仍只显示最近 20 个交易日
// （curveZoom 的 DEFAULT_SPAN），要看更早的按 ≪ 或连按 − 放大范围。
const CURVE_DAYS = 500
const headRecord = ref(null)
/** 点击曲线点选中的日期；null=默认跟随当日（回落最近记录）。 */
const selectedDate = ref(null)
const curveData = ref({ dates: [], temperatures: [], stages: [] })
const advice = ref(null)
const loadError = ref('')
const scoring = useScoringStore()
const { loadBands } = useTemperatureBands()

/** MyBatis 的报错整串是带换行的堆栈，页面上只要中间那句 Cause；取不到就截断兜底。 */
const loadErrorShort = computed(() => {
  const raw = loadError.value
  if (!raw) return ''
  const m = raw.match(/(?:Cause:|SQLException:|SQLSyntaxErrorException:)\s*(.+)/)
  const line = (m ? m[1] : raw).split(/\r?\n/)[0].trim()
  return line.length > 160 ? line.slice(0, 160) + '…' : line
})

function formatDate(date) {
  if (!date) return ''
  // 补 T00:00:00 强制按本地时区解析，否则 new Date('2026-09-04') 走 UTC 会少一天
  return new Date(date + 'T00:00:00').toLocaleDateString('zh-CN')
}

// 页头日期跟着记录走：挂墙上时间会让人误以为看的是今天
const headerDate = computed(() => formatDate(headRecord.value?.tradeDate || todayStr))
const isStale = computed(() => !!headRecord.value && headRecord.value.tradeDate !== todayStr)

/** 页头温度：优先现算总分（与五维卡、复盘页同源），现算没到位才回落库 temperature。 */
const shownTemp = computed(() => {
  const det = scoring.detail
  if (det && det.total != null) return Number(det.total)
  const raw = headRecord.value?.temperature
  return raw == null ? null : Number(raw)
})

/** 落库值与现算值不一致 = 这条记录还没用新引擎重算过（要跑 recalc-all）。 */
const tempDrift = computed(() => {
  const r = headRecord.value?.temperature
  if (r == null || !scoring.detail || scoring.detail.total == null) return false
  return Math.abs(Number(r) - Number(scoring.detail.total)) > 0.05
})
const recordTempText = computed(() => {
  const r = headRecord.value?.temperature
  return r == null ? '—' : Number(r).toFixed(1)
})

const currentTemp = computed(() => {
  const t = shownTemp.value
  // 0 是一个真实的读数（冰点），不能和"没读数"共用一个 falsy 分支
  if (t == null || Number.isNaN(t)) return '--'
  return t.toFixed(1)
})

const currentStage = computed(() => bandOfRecord(headRecord.value))
const delta = computed(() => {
  // 页头显示现算值时，落库的 prev_temperature 与它不同源，相减出来的 ± 是假信号
  if (tempDrift.value) return null
  const r = headRecord.value
  if (!r || r.temperature == null || r.prevTemperature == null) return null
  return Number(r.temperature) - Number(r.prevTemperature)
})

const tempClass = computed(() => {
  const t = shownTemp.value
  if (t === null || t === undefined || Number.isNaN(t)) return ''
  if (t < 0) return 'sub-zero'
  if (t <= 15) return 'cold'
  if (t <= 35) return 'cool'
  if (t <= 55) return 'warm'
  if (t <= 80) return 'hot'
  return 'burning'
})

const stageColor = computed(() => stageColorOf(currentStage.value))

// 子段标签只在后端算得出来（它问的是"这是第几个退潮段"，答案在更早的记录里），
// 所以这里只从曲线里取，不在前端抄一份中文数字表。取不到就只显示主阶段名。
const currentLabel = computed(() => {
  const iso = headRecord.value?.tradeDate
  const i = iso ? (curveData.value.isoDates || []).indexOf(iso) : -1
  const label = (i >= 0 && curveData.value.labels) ? curveData.value.labels[i] : ''
  return seqOnly(currentStage.value, label)
})

let headRequest = 0

async function loadHead() {
  const request = ++headRequest
  loadError.value = ''
  try {
    const res = await recordApi.getToday()
    if (request !== headRequest) return
    if (res.data) {
      headRecord.value = res.data
      return
    }
  } catch (e) { /* 当日无数据或这次没读回来，往下回落 */ }
  // 周末 / 节假日 / 当天还没复盘：回落到最近一条。
  // 不回落的话这一整块全是 "--"，而下面的建议卡片（后端自带回落）却有内容，页面自相矛盾。
  try {
    const res = await recordApi.getLatest(1)
    if (request !== headRequest) return
    headRecord.value = (res.data && res.data[0]) || null
  } catch (e) {
    // 红条会自己闪没，所以把原因留在页面上：库里少列（schema 没跟上）和"确实还没录"
    // 长得一模一样——都是一屏"暂无数据"，但只有前者需要你去跑迁移。
    if (request !== headRequest) return
    headRecord.value = null
    loadError.value = e?.message || '记录读取失败'
  }
}

async function loadCurve() {
  try {
    const res = await recordApi.getCurve(CURVE_DAYS)
    curveData.value = res.data
  } catch (e) { /* ignore */ }
}

// 卡片子分跟着头部那条记录的日期现算：改一 sub 权重刷新即见效，不用 recalc-all
async function loadDay() {
  const date = headRecord.value?.tradeDate
  if (!date) {
    scoring.invalidateDetail()
    return
  }
  await scoring.loadDetail(date)
}

async function loadAdvice() {
  // 操作建议整块只对超管渲染（见模板），普通用户连请求都不发：省一次往返，
  // 也免得后端那道 requireSuperAdmin 换回一条业务异常——try/catch 吞得掉异常，
  // 吞不掉 api/index.js 拦截器弹的那条红。
  if (!canSeeRules()) return
  const key = adviceKey.value
  if (!key) return
  try {
    // 把页面上那条带名交给后端做对位：点某天冰点就要吃冰点那份文案。
    // 在这里不发「按今天算」的请求——那正是点历史日还印着今天满仓的原因。
    const res = await recordApi.getAdvice(currentStage.value, headRecord.value?.tradeDate)
    // 连着点两天时，先发后到的旧回答不许盖上来：认一次主语，对不上就丢
    if (adviceKey.value !== key) return
    advice.value = res.data
  } catch (e) { /* ignore */ }
}

/* 建议跟着头部那条记录走：换日期（点曲线／回今天）就重新取一次。
   key 里带上带名，同一天改判或重算后也会刷新；headRecord 还是 null（没读回来）时不发请求，
   那时页面顶部本来就是 "--"，让 StageAdvice 印它自己的空态。 */
const adviceKey = computed(() => {
  const d = headRecord.value?.tradeDate
  return d ? `${d}|${currentStage.value}` : null
})
watch(adviceKey, (k) => { if (k) loadAdvice() }, { immediate: true })

/* 角色可能在挂载之后才翻转：子组件的 onMounted 早于 Layout 的 loadMe()，
   刚被提升的超管那一刻读到的还是 localStorage 里的 USER，上面那次 loadAdvice 直接跳过了。
   不补这一趟，StageAdvice 渲染出来就是那句假的「暂无数据，请先录入当日指标」。
   但记录也读回来了才补：headRecord 还空着时发出去的就是「按今天算」的请求，
   那正是这次要修掉的口径，等上面那条 key 的 watch 变化再发。 */
watch(canSeeRules, (on) => { if (on && !advice.value && adviceKey.value) loadAdvice() })

/* 外溢①：🔔 待裁决持仓——最近未执行决策列表（最多 5 条），早上第一眼看到 */
const pendingList = ref([])
const router = useRouter()
async function loadPending() {
  try {
    const res = await recordApi.pendingPositions(null, 5)
    pendingList.value = res?.data || []
  } catch (e) { pendingList.value = [] }
}
function goReview(p) {
  // 决策在 T 日晚上写、T+1 竞价时执行——跳到决策次日的复盘页，页面底部持仓台账供执行；
  // to=ledger 让复盘页数据加载完自动滚到持仓台账，不再停在页面顶部。
  const d = p?.tradeDate
  let target = d
  if (d) {
    const dt = new Date(d + 'T12:00:00')
    const nd = new Date(dt.getTime() + 24 * 60 * 60 * 1000)
    target = `${nd.getFullYear()}-${String(nd.getMonth() + 1).padStart(2, '0')}-${String(nd.getDate()).padStart(2, '0')}`
  }
  router.push({ name: 'Review', query: { date: target, to: 'ledger' } })
}

/** 已裁决那几行去 D10：改的是这只票现在的持仓状态，跨日台账才看得见全貌；
    待裁决的「去处理」仍然去复盘页当天那一段，因为要对着当天的行情做动作。 */
function goLedger() {
  router.push({ name: 'Positions' })
}

/* 外溢①的痕迹行：待裁决空了以后显示最近已裁决。
   库里只有 executed 标记、没有执行时间列，所以只能说「最近」，说不成「今日」。 */
const executedList = ref([])
async function loadExecuted() {
  try {
    // 痕迹行说的是「上一次裁决」，不是「最近三条」：只认最新那个决策日的那批。
    // 判据不碰实际动作的文本——「水下已割」「竞价走了半仓，炸板走了半仓」这类手记说法
    // 筛不掉，09-11 / 09-14 那种早就出干净的行就会一直挂着；那属于历史流水，归 D10 管。
    // 多取几条：一个裁决日往往不止一行。
    const res = await recordApi.executedPositions(10)
    const all = res?.data || []
    const lastDay = all.length ? all[0].tradeDate : null
    executedList.value = all.filter((p) => p.tradeDate === lastDay && p.status !== '今日清仓')
  } catch (e) { executedList.value = [] }
}

/** 点击曲线点：整页切到那天（页头温度、五维卡、阶段定位都跟着换）。 */
async function loadByDate(date) {
  const request = ++headRequest
  loadError.value = ''
  try {
    const res = await recordApi.getByDate(date)
    if (request !== headRequest) return
    headRecord.value = res.data || null
  } catch (e) {
    if (request !== headRequest) return
    headRecord.value = null
    loadError.value = e?.message || '该日记录读取失败'
  }
}

function onSelectDate(date) {
  if (!date || date === headRecord.value?.tradeDate) return
  selectedDate.value = date
  loadByDate(date).then(loadDay)
}

function backToToday() {
  selectedDate.value = null
  loadHead().then(loadDay)
}

onMounted(() => {
  loadBands()
  scoring.load()
  loadHead().then(loadDay)
  loadCurve()
  loadPending()
  loadExecuted()
})
</script>

<style scoped>
.dashboard {
  max-width: 1200px;
  margin: 0 auto;
}
.header-bar {
  display: flex;
  justify-content: space-between;
  align-items: center;
  /* 侧边栏占宽时页头右侧会被裁掉，允许整体换行比溢出好 */
  flex-wrap: wrap;
  gap: 12px 24px;
  margin-bottom: 24px;
  padding: 20px 24px;
  background: #1a2332;
  border-radius: 12px;
}
.header-left {
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}
.header-left h1 {
  margin: 0;
  font-size: 20px;
  color: #e1e8ed;
  white-space: nowrap;
}
.header-meta {
  display: flex;
  align-items: center;
  gap: 8px;
}
.date {
  color: #8899a6;
  font-size: 14px;
  white-space: nowrap;
}
.stale-tag {
  padding: 2px 8px;
  border: 1px solid #8899a6;
  border-radius: 10px;
  color: #8899a6;
  font-size: 12px;
  white-space: nowrap;
  flex-shrink: 0;
}
.header-right {
  display: flex;
  align-items: center;
  gap: 16px;
}
.temperature-display {
  display: flex;
  align-items: baseline;
}
.temp-value {
  font-size: 48px;
  font-weight: 700;
}
.temp-unit {
  font-size: 24px;
  color: #8899a6;
}
.temp-drift {
  font-size: 11px;
  color: #b45309;
  cursor: help;
}
.cold .temp-value { color: #3b82f6; }
/* 每维 -1 下限之后温度可以是负数：跌破 0 和"低但还在 0 以上"不是一回事 */
.sub-zero .temp-value { color: #1e40af; }
.cool .temp-value { color: #60a5fa; }
.warm .temp-value { color: #f59e0b; }
.hot .temp-value { color: #f97316; }
.burning .temp-value { color: #ef4444; }

.stage-badge {
  padding: 8px 16px;
  border-radius: 20px;
  color: white;
  font-weight: 600;
  font-size: 14px;
  text-align: center;
}
/* 主阶段还是主角，段号只当注脚：同一行放会让徽章宽到把页头挤换行 */
.stage-badge small {
  display: block;
  font-size: 11px;
  font-weight: 400;
  opacity: 0.85;
  margin-top: 2px;
}
.delta {
  font-size: 18px;
  font-weight: 600;
}
.delta .up { color: #ef4444; }
.delta .down { color: #3b82f6; }

.load-error {
  margin-bottom: 20px;
  padding: 12px 16px;
  border-radius: 10px;
  background: rgba(127, 29, 29, 0.25);
  border: 1px solid #b91c1c;
  color: #fecaca;
  font-size: 13px;
  line-height: 1.6;
  overflow-wrap: anywhere;
}
.load-error-hint {
  display: block;
  margin-top: 4px;
  color: #fbbf24;
}

/* 曲线卡：紧贴页头温度下方，整宽 */
.chart-section {
  background: #1a2332;
  border-radius: 12px;
  padding: 20px;
  margin-bottom: 20px;
}
.chart-controls {
  display: flex;
  align-items: center;
  gap: 12px;
  /* 占位：不撑高的话，选中某天冒出「回到当日」会把整张图往下顶 18px，
     而这次点击的落点就在图上——图一动，下一天的点就点不准了 */
  min-height: 18px;
  margin-bottom: 12px;
}
.bottom-row {
  display: grid;
  /* 中文的 min-content 是一个字宽，必须用 minmax(0,..) 否则列会被压成竖排单字 */
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: 20px;
  margin-top: 20px;
}

/* 操作建议对普通用户整块不渲染，网格跟着收成单列，否则右半边是一条空槽 */
.bottom-row.solo {
  grid-template-columns: minmax(0, 1fr);
}

.up { color: #ef4444; }
.down { color: #3b82f6; }

.pending-card { background: linear-gradient(135deg, rgba(245,158,11,.14), rgba(245,158,11,.05)); border: 1px solid #d97706; border-radius: 12px; padding: 14px 16px; margin-bottom: 18px; }
.pending-head { color: #fbbf24; font-size: 14px; font-weight: 700; margin-bottom: 8px; }
.pending-count { color: #f59e0b; font-size: 12px; font-weight: 400; margin-left: 4px; }
.pending-body { display: flex; align-items: center; gap: 14px; flex-wrap: wrap; }
.pending-card .pending-body + .pending-body { border-top: 1px dashed rgba(217,119,6,.28); padding-top: 10px; margin-top: 10px; }
.pending-title { color: #fff; font-size: 14px; font-weight: 600; display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.pending-board { color: #f59e0b; font-size: 12px; }
.pending-ind { color: #94a3b8; font-size: 12px; }
.pending-date { color: #94a3b8; font-size: 12px; font-weight: 400; }
.pending-plan { display: flex; gap: 8px; flex-wrap: wrap; flex: 1; }
.pend-tier { background: #1c2a3a; color: #e2e8f0; font-size: 12px; padding: 3px 9px; border-radius: 6px; border: 1px solid #2a3b4f; }

/* 最近已裁决：沿用待裁决卡的形状，配色降到青绿——已闭环，不再催人 */
.done-card { background: linear-gradient(135deg, rgba(16,185,129,.10), rgba(16,185,129,.03)); border-color: #0f766e; }
.done-head { color: #34d399; }
.done-card .pending-count { color: #34d399; }
.done-card .pending-body + .pending-body { border-top-color: rgba(15,118,110,.35); }
.done-body .pending-title { flex: 1; }
.done-act { background: #12332a; color: #6ee7b7; font-size: 12px; padding: 3px 9px; border-radius: 6px; border: 1px solid #1f5c4a; }

@media (max-width: 960px) {
  .bottom-row {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
