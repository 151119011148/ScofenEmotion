<template>
  <div class="temp-chart">
    <div ref="chartRef" class="temperature-chart"></div>
    <AxisZoomBar
      v-if="zoomable"
      :can-zoom-in="zoom.canZoomIn()"
      :can-zoom-out="zoom.canZoomOut()"
      :can-pan-left="zoom.canPanLeft()"
      :can-pan-right="zoom.canPanRight()"
      @zoom-in="run(zoom.zoomIn)"
      @zoom-out="run(zoom.zoomOut)"
      @pan-left="run(() => zoom.pan(-1))"
      @pan-right="run(() => zoom.pan(1))"
    />
  </div>
</template>

<script setup>
import { ref, computed, watch, onMounted, onUnmounted } from 'vue'
import * as echarts from '../utils/charts'
import AxisZoomBar from './AxisZoomBar.vue'
import { useCurveZoom, MIN_SPAN } from '../utils/curveZoom'
import { STAGE_COLORS, NO_STAGE_COLOR, bandRanges, bandOfPoint } from '../utils/stages'
import { useTemperatureBands } from '../utils/temperatureBands'
import { canSeeRules } from '../utils/ruleVisibility'

const { cuts } = useTemperatureBands()

const props = defineProps({
  data: { type: Object, default: () => ({ dates: [], temperatures: [], stages: [] }) },
  /** 当前生效日期（ISO）：仪表盘切到哪天，曲线就把那个点高亮 + 画金色竖线。 */
  activeDate: { type: String, default: '' }
})

const emit = defineEmits(['select-date'])

const chartRef = ref(null)
let chart = null

const zoom = useCurveZoom(() => (props.data?.dates || []).length)
const zoomable = computed(() => (props.data?.dates || []).length > MIN_SPAN)

/** 改窗口 → 重画 */
function run(fn) {
  fn()
  renderChart()
}

// 曲线一份数据是七条等长并行数组，缩放窗口必须一起切，否则下标就不再指同一天
const SERIES_KEYS = ['dates', 'temperatures', 'stages', 'isoDates', 'summaries', 'dims', 'labels']

/** @returns 只含可见窗口的数据视图（与 props.data 同结构，缺的键给空数组） */
function visibleView() {
  const out = {}
  for (const k of SERIES_KEYS) out[k] = zoom.visible(props.data?.[k])
  return out
}

/**
 * 动态 y 量程：把坐标压到数据附近，日间波动才看得见（0-100 全量程会把 ±8° 的波动压成 8% 画布高度）。
 * 约束：
 *  - 中间两条分位线（混沌带的上下边：退潮上界 / 混沌上界）必须留在视野内，
 *    放大波动不能把位置参照丢掉；
 *  - 数据里有负温度（旧引擎每维 -1 分可到 -33.3）时下界必须 ≤0，否则负数段会被裁掉；
 *  - 上下两条带线（冰点上界 / 沸点线）数据够得到才进视野，够不到就不画（markLine 超界自动不渲染）。
 */
function yRange(temperatures) {
  const values = (temperatures || []).filter((t) => t != null)
  if (!values.length) return { yMin: 0, yMax: 100 }
  const [, ebb, ferment] = cuts.value
  const vMin = Math.min(...values)
  const vMax = Math.max(...values)
  const hasNegative = values.some((v) => v < 0)
  return {
    yMin: hasNegative
      ? Math.min(0, Math.floor(Math.min(vMin, ebb - 2) - 4))
      : Math.max(0, Math.floor(Math.min(vMin, ebb - 2) - 4)),
    yMax: Math.min(100, Math.ceil(Math.max(vMax, ferment + 2) + 4))
  }
}

/** 值 → 面积渐变 offset（面积顶端=offset 0，底端=offset 1）。 */
function valueToOffset(v, yMin, yMax) {
  return Math.min(1, Math.max(0, 1 - (v - yMin) / (yMax - yMin)))
}

function buildOption() {
  const src = props.data || {}
  if (!src.dates?.length) return {}
  // ±/≪≫ 的可见窗口：轴类目和其余并行数组一起切，下标才还在同一天
  const { dates, temperatures, stages, summaries, dims, labels, isoDates } = visibleView()

  const { yMin, yMax } = yRange(temperatures)
  // 四条分位线：冰点上界 / 退潮上界 / 混沌上界 / 沸点下界
  const [ice, ebb, ferment, climax] = cuts.value
  // 规则可见性只在 buildOption 里取一次：它驱动的图层有四处，逐处调 store 反而看不出这是一件事。
  // 角色中途翻转由下面 watch 的 canSeeRules 依赖触发重画（setOption 是 notMerge，图层会真的消失）。
  const canRule = canSeeRules()

  // 日变化：今日-昨日温度差；前后任一为空=该日无柱。正=升温(暖橙) 负=降温(冷蓝)
  // 先按全量算再切片，否则缩放后最左那天的柱子会因为邻居被切掉而凭空消失
  const deltas = zoom.visible((src.temperatures || []).map((t, i) => {
    const prev = i === 0 ? null : src.temperatures[i - 1]
    if (t == null || prev == null) return null
    return +(t - prev).toFixed(1)
  }))
  const dMax = Math.max(...deltas.filter((v) => v != null).map(Math.abs), 5)

  // 阈值背景带：边界是当前分位线（bandRanges），随动态量程裁剪，超界的带自然消失
  const BAND_FILL = {
    冰点: 'rgba(30,64,175,0.11)',
    退潮: 'rgba(24,144,255,0.05)',
    混沌: 'rgba(148,163,184,0.06)',
    发酵: 'rgba(250,173,20,0.07)',
    沸点: 'rgba(245,34,45,0.09)'
  }
  const ranges = bandRanges()
  // 阈值背景带：边界是当前分位线，随动态量程裁剪，超界的带自然消失。
  // 普通用户不铺——色带的 1px 硬边就是阈值，在屏幕上直接量得出来。
  const bands = canRule
    ? ranges.map((b) => ({
        label: b.name,
        start: Math.max(b.min, yMin),
        end: Math.min(b.max, yMax),
        color: BAND_FILL[b.name]
      })).filter((b) => b.end - b.start > 0.5)
    : []

  // 面积渐变：低处冷蓝 → 高处暖红（温度语义，不是股价的红涨绿跌）。
  // 超管那版把渐变档位锚在分位线的实际像素位置，动态量程下不会错位；
  // 普通用户退回两段直线渐变——多色档位停在切点上，色相突变本身就是一条能量出来的边界线，
  // 和 markArea 的硬边等价，藏了带子却留着渐变等于白藏。
  const areaStops = canRule
    ? [
        { offset: 0, color: 'rgba(245,34,45,0.32)' },
        ...[
          [climax, 'rgba(250,173,20,0.24)'],
          [ferment, 'rgba(250,173,20,0.13)'],
          [ebb, 'rgba(148,163,184,0.06)'],
          [ice, 'rgba(30,64,175,0.10)']
        ]
          .filter(([v]) => v > yMin && v < yMax)
          .map(([v, c]) => ({ offset: valueToOffset(v, yMin, yMax), color: c })),
        { offset: 1, color: 'rgba(24,144,255,0.04)' }
      ].sort((a, b) => a.offset - b.offset)
    : [
        { offset: 0, color: 'rgba(245,34,45,0.32)' },
        { offset: 1, color: 'rgba(24,144,255,0.04)' }
      ]

  // 四条分位线：跨过哪条就进入哪个带。边界由 utils/temperatureBands 现算，
  // 不是写死的 40/60/85——所以标签带上实际数值。普通用户不画：线的位置和标签就是阈值本身。
  const cutLines = canRule
    ? [
        [ebb, '混沌', '#0891b2'],
        [ferment, '发酵', '#d97706'],
        [climax, '沸点', '#dc2626'],
        [ice, '冰点', '#1e40af']
      ].filter(([v]) => v > yMin && v < yMax)
        .map(([v, name, color]) => ({
          yAxis: v,
          label: { formatter: `${name} ${v}`, color, position: 'insideEndTop', fontSize: 10 }
        }))
    : []

  // 当前值 = 最后一个有读数的点，画一条金色横线。取全量而不是窗口：缩放看历史时"当前"仍指当下
  let current = null
  for (let i = (src.temperatures || []).length - 1; i >= 0; i--) {
    if (src.temperatures[i] != null) {
      current = src.temperatures[i]
      break
    }
  }

  // 选中日期高亮：在 x 轴上定位，画金色竖线 + 该点放大描边。
  // dates 是 MM/dd 展示串，匹配/回传一律走 isoDates（ISO），否则 /records/date/09/10 会 404。
  // isoDates 已跟着窗口切过：选中的那天不在视野里时这里就是 -1，不画竖线而不是画错位置。
  const activeIdx = props.activeDate && isoDates.length ? isoDates.indexOf(props.activeDate) : -1

  // 逐点着色而不是 visualMap：阶段是"哪个点属于哪个阶段"，
  // 用 y 值分档去反推阶段，温度相同而阶段不同的两个点就会被画成同一个颜色。
  const pointBands = temperatures.map((t, i) => bandOfPoint(t, dims[i], stages[i]))
  const points = temperatures.map((t, i) => ({
    value: t,
    symbolSize: i === activeIdx ? 14 : 9,
    itemStyle: i === activeIdx
      ? { color: '#fbbf24', borderColor: '#fff', borderWidth: 1.5 }
      : { color: pointBands[i] ? (STAGE_COLORS[pointBands[i]] || NO_STAGE_COLOR) : NO_STAGE_COLOR }
  }))

  return {
    tooltip: {
      trigger: 'axis',
      backgroundColor: '#1a2332',
      borderColor: '#2d3748',
      textStyle: { color: '#e1e8ed' },
      formatter: (params) => {
        const temp = params.find((x) => x.seriesName === '温度')
        const bar = params.find((x) => x.seriesName === '日变化')
        const i = (temp || bar || params[0])?.dataIndex ?? 0
        // 子段标签是整串「退潮 · 一阶段」，主阶段已经在里面了，再拼一次就读成「分歧 · 分歧 · 三阶段」
        const stageText = (labels && labels[i]) || pointBands[i] || '数据不足'
        const lines = [
          `${params[0]?.name ?? ''}`,
          `温度: <b>${temp && temp.value != null ? temp.value : '—'}</b>`,
          `阶段: ${stageText}`
        ]
        if (bar && bar.value != null) lines.push(`日变化: <b>${bar.value > 0 ? '+' : ''}${bar.value}</b>`)
        // 「几维参与打分、缺维已剔除」是打分口径不是当天读数，普通用户不给
        if (canRule) {
          if (!stages[i] && dims && dims[i] != null) lines.push(`仅 ${dims[i]} 维参与打分，不出阶段`)
          else if (stages[i] && dims && dims[i] != null && dims[i] < 5)
            lines.push(`仅 ${dims[i]}/5 维参与打分（缺维已剔除，读数偏窄）`)
        }
        if (summaries && summaries[i]) lines.push(`<span style="color:#8899a6">${summaries[i]}</span>`)
        return lines.join('<br/>')
      }
    },
    grid: { left: 50, right: 46, top: 38, bottom: 40 },
    xAxis: {
      type: 'category',
      data: dates,
      boundaryGap: true,
      axisLine: { lineStyle: { color: '#2d3748' } },
      axisTick: { show: false },
      axisLabel: { color: '#8899a6' }
    },
    yAxis: [
      {
        type: 'value',
        name: '温度°',
        nameTextStyle: { color: '#6e7681', fontSize: 11 },
        min: yMin,
        max: yMax,
        splitLine: { lineStyle: { color: '#2d3748' } },
        axisLabel: { color: '#8899a6' }
      },
      {
        type: 'value',
        name: '日变化',
        nameTextStyle: { color: '#6e7681', fontSize: 10 },
        min: -dMax,
        max: dMax,
        splitNumber: 4,
        splitLine: { show: false },
        axisLabel: { color: '#6e7681', fontSize: 10 }
      }
    ],
    series: [
      {
        // 柱在折线下面（z:2 < z:4），透明度压低避免遮挡温度线
        name: '日变化',
        type: 'bar',
        yAxisIndex: 1,
        data: deltas,
        barWidth: '34%',
        z: 2,
        itemStyle: {
          color: (p) => (p.value >= 0 ? 'rgba(250,173,20,0.42)' : 'rgba(24,144,255,0.38)')
        }
      },
      {
        name: '温度',
        type: 'line',
        data: points,
        // smooth 0.5
        smooth: 0.5,
        symbol: 'circle',
        showSymbol: true,
        // showAllSymbol 默认是 'auto'：x 轴标签一拥挤就跟着把点藏掉，
        // 实测 14 个点只剩 3 个 —— "曲线上看不到实际的点"就是这么来的。
        showAllSymbol: true,
        // 没有读数的日子就断开，不能连过去：连上去的线会被读成"那天也是这个温度附近"
        connectNulls: false,
        z: 4,
        emphasis: {
          // hover 给金色描边，提示这些点可以点
          itemStyle: { borderColor: '#fbbf24', borderWidth: 1.5 }
        },
        label: {
          show: true,
          position: 'top',
          fontSize: 10,
          color: '#8899a6',
          formatter: (p) => (p.value == null ? '' : p.value)
        },
        lineStyle: { width: 2.4, color: '#a16207' },
        areaStyle: {
          color: new echarts.graphic.LinearGradient(0, 0, 0, 1, areaStops)
        },
        markArea: {
          silent: true,
          // 不带 label：逐带 label 会被 ECharts 渲染成堆叠乱文（与五维曲线同问题），
          // 区间语义由阈值线标签 + 渐变颜色承担
          data: bands.map((b) => [
            { yAxis: b.start, itemStyle: { color: b.color } },
            { yAxis: b.end }
          ])
        },
        markPoint: {
          symbol: 'pin',
          symbolSize: 42,
          data: [
            { type: 'max', itemStyle: { color: '#dc2626' }, label: { formatter: '{c}°', color: '#fff', fontSize: 10 } },
            { type: 'min', itemStyle: { color: '#0891b2' }, label: { formatter: '{c}°', color: '#fff', fontSize: 10 } }
          ]
        },
        markLine: {
          silent: true,
          symbol: 'none',
          lineStyle: { type: 'dashed', color: '#2d3748' },
          data: [
            ...cutLines,
            ...(activeIdx >= 0
              ? [{
                  // 点击曲线点后：金色竖线标出仪表盘当前看的是哪一天
                  xAxis: dates[activeIdx],
                  lineStyle: { color: '#fbbf24', width: 1.5, type: 'dashed' },
                  label: { formatter: dates[activeIdx], position: 'insideEndTop', color: '#fbbf24', fontSize: 10 }
                }]
              : []),
            ...(current != null
              ? [{
                  yAxis: current,
                  lineStyle: { color: '#fbbf24', width: 1.5 },
                  label: { formatter: `当前 ${current}°`, position: 'insideEndTop', color: '#fbbf24', fontSize: 10 }
                }]
              : [])
          ]
        }
      }
    ]
  }
}

function renderChart() {
  if (!chartRef.value) return
  if (!chart) {
    chart = echarts.init(chartRef.value)
  }
  // off 再 on，避免重复绑定；click 只认数据图形（markLine/markArea 的 componentType 不是 series）
  chart.off('click')
  chart.on('click', (params) => {
    if (params?.componentType !== 'series') return
    const idx = params.dataIndex
    const view = visibleView()
    if (idx == null || idx < 0 || idx >= view.dates.length) return
    // 回传 ISO 日期（isoDates 与 dates 同序、同窗口），dashboard 才能直接按日期取记录
    emit('select-date', view.isoDates[idx] || view.dates[idx])
  })
  chart.setOption(buildOption(), true)
}

const onResize = () => chart?.resize()

// cuts 是异步算的：首帧先按兜底分位画，取数回来那一下必须重画一次。
// canSeeRules 也要进依赖：role 由 stores/user.loadMe() 异步覆写，晚于首次绘制，
// 不 watch 它，管理员降级某账号后受害者这一屏会一直挂着阈值线。
watch([() => props.data, () => props.activeDate, cuts, canSeeRules], renderChart, { deep: true })
onMounted(() => {
  renderChart()
  window.addEventListener('resize', onResize)
})
onUnmounted(() => {
  window.removeEventListener('resize', onResize)
  chart?.dispose()
  chart = null
})
</script>

<style scoped>
.temp-chart {
  width: 100%;
}
.temperature-chart {
  width: 100%;
  height: 320px;
}
</style>
