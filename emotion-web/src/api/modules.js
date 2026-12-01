import api, { onApiWrite } from './index'

/**
 * 「最新一条复盘记录」是六个页面默认的取数日期来源，六个挂载点问的是同一个问题，
 * 而且各自把它排在整批请求前面（探针不回来，页面不知道要拉哪天）。一次会话收敛成一趟。
 *
 * <p>只服务 {@code days=1} 这一种问法；60s 后自然过期（夜间任务在别的进程里写了库也要认），
 * 任何写请求落地立刻作废（本页刚建/改掉当天那条，下一跳必须看见）。失败不缓存。
 */
const LATEST_TTL_MS = 60000
let latestEntry = null
onApiWrite(() => { latestEntry = null })

function getLatest(days = 20) {
  if (days !== 1) return api.get('/records/latest', { params: { days } })
  if (latestEntry && Date.now() - latestEntry.at < LATEST_TTL_MS) return latestEntry.p
  const entry = { at: Date.now(), p: null }
  entry.p = api.get('/records/latest', { params: { days } })
    .then((res) => {
      // 复用窗口从「读到的那一刻」起算，不是从「发出去」起算：慢响应不该一回来就过期
      if (latestEntry === entry) entry.at = Date.now()
      return res
    })
    .catch((e) => {
      if (latestEntry === entry) latestEntry = null
      throw e
    })
  latestEntry = entry
  return entry.p
}

export const authApi = {
  login: (data) => api.post('/auth/login', data),
  // 注册接口后端保留（已要求超管身份，前端无任何入口），这里只留契约，页面不再调用
  register: (data) => api.post('/auth/register', data),
  // 进外壳时拉一次：角色被改过、被强制下线，不用等下次登录才生效。
  // 取不到时页面保持登录态（token 还在），由其它请求的 401 来决定要不要踢出去
  me: () => api.get('/auth/me', { skipErrorToast: true }),
  /**
   * 心跳：外壳每 60 秒打一次，只问「这个会话还是不是当前那一次登录」。
   *
   * 正文没有内容，判活（令牌版本号 + 空闲窗口）全在后端 filter 里做完，会话死了就回 401。
   * skipErrorToast 是为了网络抖一下不每 60 秒弹一条红条；**刻意不带 skipAuthRedirect**——
   * 收到 401 就是要清 token 跳回登录页，这正是这条心跳存在的意义：
   * 被别的设备顶下线之后不用等下一次点击才知道。
   */
  ping: () => api.get('/auth/ping', { skipErrorToast: true }),
  // 退出：让后端把令牌版本号 +1，这个 token 当场作废。
  // skipAuthRedirect：这一步返回 401 属于正常（token 本就要作废），不该被说成掉线
  logout: () => api.post('/auth/logout', null, { skipErrorToast: true, skipAuthRedirect: true })
}

/**
 * 账号管理：/api/admin/users，只有 SUPER_ADMIN 能调。
 *
 * 前端的 v-if 只是少显示一个入口，真正的判据在后端（token 里的角色声明）——
 * 手敲地址一样会被挡回来，返回 400「仅超级管理员可操作账号」。
 */
export const adminApi = {
  users: () => api.get('/admin/users'),
  createUser: (data) => api.post('/admin/users', data),
  updateUser: (id, data) => api.put(`/admin/users/${id}`, data),
  deleteUser: (id) => api.delete(`/admin/users/${id}`),
  // 强制下线：只作废已签发的 token，账号与密码都不动
  kickUser: (id) => api.post(`/admin/users/${id}/kick`)
}

export const recordApi = {
  create: (data) => api.post('/records', data),
  update: (id, data) => api.put(`/records/${id}`, data),
  getToday: () => api.get('/records/today'),
  // 仪表盘点曲线回看历史日：某天确实没录时页面自己降级，不弹红条
  getByDate: (date) => api.get(`/records/date/${date}`, { skipErrorToast: true }),
  // config 可选：后台静默取数（算分位带那条）要能压掉红条
  getRange: (start, end, config) => api.get('/records/range', { params: { start, end }, ...config }),
  getLatest: (days = 20) => getLatest(days),
  // band=页面上那条带名：建议跟着点到的那一天走，不传后端就退回「按今天算」的老口径
  getAdvice: (band, date) => api.get('/records/advice', { params: { band, date } }),
  getCurve: (days = 20) => api.get('/records/curve', { params: { days } }),
  // 只重算那一天。行情字段有改动后想立刻看分数落点时用得上
  recalc: (date) => api.post('/records/recalc', null, { params: { date }, timeout: 25000 }),
  // 只读复盘文档：把那天系统取数按手写版式排成 md（【一】…【九】），供下载补判断
  reviewDoc: (date) => api.get('/records/review-doc', { params: { date }, timeout: 30000 }),
  /**
   * 五维 score-detail：服务端现场装配 metrics + 生效树、走 BoardScoreCalculator 返回整棵 eval 树。
   * 只读、不落库；改了权重/阈值立刻在卡片反映，不用 recalc-all。超时对齐 score-context 那档 60s。
   * skipErrorToast：取不到时页面自己印「读数未取到」并退回落库维分，红条只会把一个降级说成事故。
   */
  scoreDetail: (date) => api.get('/records/score-detail', { params: { date }, timeout: 60000, skipErrorToast: true }),
  /**
   * 持仓台账：body 是这天的<b>全部</b>行，服务端整日替换，所以调用方必须把行发全——少发一行就是删掉一行。
   * 预判与对答案没有编辑口了：{@code t_prediction} 只由那天导入的 md 整日替换（PLAN 与 ANSWER 一起换）。
   */
  savePositions: (date, rows) => api.put('/records/positions', rows, { params: { date } }),
  positionEditor: (date) => api.get('/records/positions/editor', { params: { date } }),
  replacePositionEditor: (date, rows, revision) => api.put('/records/positions/editor', rows, { params: { date, revision } }),
  recordExits: (payload) => api.post('/records/positions/exits', payload),
  getPositions: (date) => api.get('/records/positions', { params: { date }, skipErrorToast: true }),
  // 外溢①：仪表盘「待裁决」卡，取最近一条未执行决策
  latestPendingPosition: (before) => api.get('/records/positions/pending/latest', { params: { before }, skipErrorToast: true }),
  // 外溢②：次日复盘页顶部「昨日遗留决策」，取最近 limit 条未执行决策
  pendingPositions: (before, limit = 5) => api.get('/records/positions/pending', { params: { before, limit }, skipErrorToast: true }),
  // 外溢①的痕迹行：待裁决空了以后，仪表盘显示「最近已裁决」，取最近 limit 条已回填实际动作的
  executedPositions: (limit = 3) => api.get('/records/positions/executed', { params: { limit }, skipErrorToast: true }),
  // 标记某持仓已执行，闭环回填真实动作
  markPositionExecuted: (id, action) => api.post(`/records/positions/${id}/execute`, null, { params: { action } }),
  // 持仓与台账页：跨日全量台账（生命周期/纪律统计都在页面按标的聚合），days=自然日窗口，0=不限
  allPositions: (days = 365) => api.get('/records/positions/all', { params: { days }, timeout: 25000, skipErrorToast: true })
}

export const nodeApi = {
  list: () => api.get('/nodes'),
  getCurrent: () => api.get('/nodes/current'),
  create: (data) => api.post('/nodes', data),
  update: (id, data) => api.put(`/nodes/${id}`, data),
  deleteNode: (id) => api.delete(`/nodes/${id}`),
  // 复算建议：只读，不写库。判据不齐时它自己会说"缺哪一样"
  suggest: (id) => api.get(`/nodes/${id}/suggest`),
  // 采纳只回传指纹，那八个值由服务端重算并逐字段比对后落库
  adopt: (id, fingerprint) => api.post(`/nodes/${id}/adopt`, { fingerprint }),
  // 「从今日天梯新增节点」的轻量预填：D0日期/涨停跌停家数/最高板/今日龙头候选。只读本地表
  ladderIntel: (date) => api.get('/nodes/ladder-intel', { params: { date }, skipErrorToast: true }),
  /**
   * 把曲线上那颗 ☆/★ 立成节点：试探日一行，成功日连前一天那次试探一起两行。
   * 哪天是试探、哪天算成功，服务端只认 TiantiService 那一份判定，页面不许自己拼字段。
   * 幂等在服务里挡：同一天同一类型已立过就返回既有行，回执的 alreadyExists 会说清。
   */
  createBreak: (date) => api.post('/nodes/break', null, { params: { date } })
}

/**
 * PRD 2.0 三条只读页面：连板天梯 / 首板池 / 主线详情。
 * 明细是本地表，但主线判定与龙头分工可能顺带补拉日 K，超时放宽到 25s 与 snapshot 同档；
 * 取不到时页面自己印空态，不弹红条把"没数据"说成事故。
 */
export const prdApi = {
  tianti: (date) => api.get('/tianti', { params: { date }, timeout: 25000, skipErrorToast: true }),
  // 连板高度曲线：日期区间内每天最高连板高度及对应个股；ladder=true 才带当天 2 板以上的完整名单（节点页算轨迹用，天梯页不传）
  heightRange: (start, end, ladder) =>
    api.get('/tianti/height-range', {
      params: ladder ? { start, end, ladder: true } : { start, end },
      skipErrorToast: true
    }),
  /**
   * 破壁详情：曲线上 ☆（试探）/★（破壁成功）那天的助攻、盘口、情绪闸门与次日结算。
   * 判定读的仍是服务端那一份，这里只是把那一天摆全；null 是"不知道"不是 0 只，页面照原样留空。
   */
  breakDetail: (date) => api.get('/tianti/break-detail', { params: { date }, timeout: 25000, skipErrorToast: true }),
  shouban: (date) => api.get('/shouban', { params: { date }, timeout: 25000, skipErrorToast: true }),
  mainline: (date) => api.get('/mainline', { params: { date }, timeout: 25000, skipErrorToast: true }),
  // 双轨 v0.2：雷达区「升级到主线区」写接口（落 t_mainline_mark）
  promote: (tradeDate, industry) => api.post('/mainline/promote', { tradeDate, industry }, { timeout: 25000 }),
  cancelPromote: (tradeDate, industry) => api.delete('/mainline/promote', { data: { tradeDate, industry }, timeout: 25000 }),
  // 题材表（概念维度，一票可归多题材）：读取时后端自动回填热门行业题材
  intradayThemes: (date) => api.get('/intraday/themes', { params: { date }, timeout: 25000, skipErrorToast: true })
}

/**
 * D5 高位生态（阵眼·抱团·监管）融合页：/api/d5/high。
 * 阵眼是全平台共享、人工登记的 t_anchor（带起止区间，只有超级管理员能改）；抱团与监管名单是公开事实。
 * 服务端现场装配、可能顺带现推监管期，放宽到与 snapshot 同档 25s；取不到时页面印空态不弹红条。
 */
export const d5Api = {
  high: (date) => api.get('/d5/high', { params: { date }, timeout: 25000, skipErrorToast: true })
}

/**
 * 连板天梯人工总龙头：/api/leader。写侧只落库（不联网），GET 返回当前设定或 null。
 * 天梯自动最高板标"空间板"，"总龙头"是全平台共享手动指定的那一只（一个交易日一行）。
 */
export const leaderApi = {
  get: (date) => api.get('/leader', { params: { date }, skipErrorToast: true }),
  save: (date, code) => api.put('/leader', { tradeDate: date, code }, { skipErrorToast: true }),
  clear: (date) => api.delete('/leader', { params: { date }, skipErrorToast: true })
}

export const marketApi = {
  // 后端拉行情最长 12s，实例默认 10s 会先超时弹红条，这里必须单独放宽
  snapshot: (date) => api.get('/market/snapshot', { params: { date } }),
  refreshSnapshot: (date) => api.post('/market/snapshot', null, { params: { date, refresh: true }, timeout: 25000 }),
  // 明细是本地表，不打上游，用默认超时即可。取砸了只空掉复盘页那排大面 chips，不弹红条
  stocks: (date) => api.get('/market/stocks', { params: { date }, skipErrorToast: true }),
  // 大盘生态页·五大指数（公开表 t_index_close）；不传日期后端回落最近交易日
  indexes: (date) => api.get('/market/indexes', { params: { date }, skipErrorToast: true }),
  // 大盘生态页·实时涨跌家数（东财 f104/105/106，无历史日期）
  breadth: () => api.get('/market/breadth', { skipErrorToast: true }),
  premiumTiers: (date) => api.get('/market/premium-tiers', { params: { date } }),
  /**
   * 单只日 K（腾讯 newfqkline，只读不落库）。台账用它补「现价」：只认 date 精确匹配那一根。
   * 注意个股当天常滞后（实测 16:00 拉仍只到 T-3），缺就留空，绝不用相邻交易日的收盘顶替。
   */
  dailyBars: (symbol, start, end) =>
    api.get('/market/daily-bars', { params: { symbol, start, end }, skipErrorToast: true }),
  /**
   * 子项读数（第 4 维两条家数口径 + 第 8/9 维）。刻意不和 snapshot 并成一次：
   * 阵眼与监管名单逐只打日 K，最坏几十次上游，混进去就是"只要七个数却被上游拖成一整屏红"。
   * 所以它自己加载、自己降级，超时放宽到 60s（和导入预览同一档）。
   */
  scoreContext: (date) => api.get('/market/score-context', { params: { date }, timeout: 60000 })
}

/**
 * 个股分时：分钟序列 + 集合竞价快照。
 *
 * <p>只读库、不回源（上游的分钟线只给当天那一天，历史补不回来），所以这条一定在
 * 10s 默认超时内回来，缺数由响应里的 {@code available=false + emptyReason} 说话，
 * 不用弹红条——「这一天没抓」是数据状态，不是请求失败。
 */
export const stockTapeApi = {
  tape: (code, date) =>
    api.get('/stock-tape', { params: { code, date }, skipErrorToast: true })
}

export const importApi = {
  // 复盘页底部那块只读明细。md 导入本身还有四个端点（POST /records/import、
  // /import/template、/import/export），页面撤了但契约没撤，要用走 curl。
  detail: (date) => api.get('/records/import/detail', { params: { date } })
}

/**
 * 每日复盘 v2.0 的一键拉取编排 + D1-D5 分块数据 + 人工补录/导出。
 *
 * <p>{@code fetch} 是唯一不走 axios 的：{@code /api/review/fetch} 返回 SSE 事件流，
 * {@code EventSource} 只认 GET 且带不了 Authorization，所以用 {@code fetch}+流式 reader
 * 自己解析 {@code data:} 行，把每个任务的进度片推给回调。token 从 localStorage 取，
 * 与 axios 拦截器读写的是同一个 key。
 */
export const reviewApi = {
  // SSE 一键拉取：date 为该日，onEvent({task,status,rows,msg})，完成时 resolve(true)
  fetch: (date, onEvent) =>
    fetch(`/api/review/fetch?date=${encodeURIComponent(date)}`, {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${localStorage.getItem('token') || ''}`,
        Accept: 'text/event-stream'
      },
      body: null
    }).then(async (resp) => {
      if (!resp.ok || !resp.body) throw new Error(`拉取失败 HTTP ${resp.status}`)
      const reader = resp.body.getReader()
      const decoder = new TextDecoder()
      let buf = ''
      for (;;) {
        const { done, value } = await reader.read()
        if (done) break
        buf += decoder.decode(value, { stream: true })
        let i
        while ((i = buf.indexOf('\n\n')) !== -1) {
          const block = buf.slice(0, i)
          buf = buf.slice(i + 2)
          for (const line of block.split('\n')) {
            if (line.startsWith('data:')) {
              const raw = line.slice(5).trim()
              if (raw) {
                try { onEvent(JSON.parse(raw)) } catch (e) { /* 忽略非 JSON 行 */ }
              }
            }
          }
        }
      }
      return true
    }),
  status: (date) => api.get('/review/fetch/status', { params: { date }, skipErrorToast: true }),
  detail: (date) => api.get('/review/detail', { params: { date }, timeout: 25000, skipErrorToast: true }),
  exportDoc: (date) => api.get('/review/export', { params: { date }, timeout: 30000 }),
  // 【AI 草稿】：一次模型外呼，数字全由系统回填，产出只是草稿——不写库、不动 ✍️ 那行。
  // 超时给到 90s：服务端等上游最长 60s，别让浏览器先掐断反而以为失败了。
  aiDraft: (date) => api.post('/review/ai-draft', null, { params: { date }, timeout: 90000 }),
  save: (data) => api.post('/review/save', data, { timeout: 25000 }),
  // T7 无自动源时人工补录监管：{code, name, kind, title, date}
  manualSurveillance: (data) => api.post('/surveillance/manual', data),
  // 监管全生命周期轨迹（D5 高位生态热力表）：D+1→出监管每日轨迹 + ≤5只累计涨幅曲线
  // active=false 时把已出池的历史事件也一起给（前端"含已出池"勾选用）
  surveillanceTrack: (date, kinds, active) => api.get('/surveillance/track',
    { params: { date, kinds, active }, timeout: 30000, skipErrorToast: true }),
  // D2 题材索引：低频全量重建（约 500 板块，耗时长）/ 查当前索引规模
  buildConcepts: () => api.post('/review/concepts/build', null, { timeout: 600000 }),
  conceptsStatus: () => api.get('/review/concepts/status', { skipErrorToast: true }),
  // 近 N 个月可复盘交易日（有涨停明细的日，降序，第一个=最近交易日）
  tradingDays: () => api.get('/review/trading-days', { skipErrorToast: true }),
  // 整张官方休市表（含今天之后的），供日期面板分清「休市」与「未到」两种标识
  holidays: () => api.get('/review/holidays', { skipErrorToast: true }),
  // 股票远程搜索（A股字典 t_stock）：按代码前缀/名称模糊，供持仓台账选股下拉
  searchStocks: (kw) => api.get('/review/stocks/search', { params: { kw }, skipErrorToast: true })
}

/**
 * 阵眼配置（t_anchor，绑用户）。config 是「某日在位阵眼」的轻量列表：id/名称/角色/跨度，
 * 供节点页的新建弹框选「锚定龙头」；只查库不打行情，静默降级。
 */
export const anchorsApi = {
  config: (date) => api.get('/anchors/config', { params: { date }, skipErrorToast: true }),
  add: (data) => api.post('/anchors', data),
  update: (id, data) => api.put(`/anchors/${id}`, data),
  remove: (id) => api.delete(`/anchors/${id}`)
}

/**
 * 打分配置（模型 / 维度 / 计算规则）。后端三张表平台全局共享、不绑用户。
 *
 * <p>{@code effective} 是当前生效模型的维度视图：维序与维度名对每个登录用户都给，
 * 权重与规则阶梯由服务端 {@code RuleMask} 按角色抹掉（非超管拿到 null / 空数组），
 * 所以卡片上的权重只有超管读得到——utils/scores 里的常量是兜底，不是第二真源。
 * 加了 skipErrorToast——后端读不到配置时前端要静默退回 utils/scores 的本地兜底，而不是每次加载弹红条。
 */
export const scoringApi = {
  effective: () => api.get('/scoring/effective', { skipErrorToast: true }),
  listModels: () => api.get('/scoring/models'),
  model: (id) => api.get(`/scoring/models/${id}`),
  createModel: (data) => api.post('/scoring/models', data),
  updateModel: (id, data) => api.put(`/scoring/models/${id}`, data),
  deleteModel: (id) => api.delete(`/scoring/models/${id}`),
  activate: (id) => api.post(`/scoring/models/${id}/activate`),
  createDim: (data) => api.post('/scoring/dims', data),
  updateDim: (id, data) => api.put(`/scoring/dims/${id}`, data),
  deleteDim: (id) => api.delete(`/scoring/dims/${id}`),
  createSub: (data) => api.post('/scoring/subs', data),
  updateSub: (id, data) => api.put(`/scoring/subs/${id}`, data),
  deleteSub: (id) => api.delete(`/scoring/subs/${id}`),
  createRule: (data) => api.post('/scoring/rules', data),
  updateRule: (id, data) => api.put(`/scoring/rules/${id}`, data),
  deleteRule: (id) => api.delete(`/scoring/rules/${id}`)
}

/**
 * WaveRider 策略选股：策略配置 / 版本 / 模板 / 运行 / 候选 / 节点 / 复盘 / 导出。
 *
 * 候选池是「T 日已涨停」的票，天然带「T 日收盘买不到」的属性；
 * 所以收益口径有两个：以 close(T) 起算的只作信号强度参考，
 * 页面默认展示可执行的那个（T+1 开盘买、当日收盘卖）。
 * 复盘样本不足时后端回空统计而不是报错——「还没有样本」和「策略没跑」是两件事。
 */
export const waveriderApi = {
  strategies: () => api.get('/waverider/strategies'),
  createStrategy: (data) => api.post('/waverider/strategies', data),
  strategyDetail: (id) => api.get(`/waverider/strategies/${id}`),
  setEnabled: (id, enabled) => api.put(`/waverider/strategies/${id}/enabled`, null, { params: { enabled } }),
  saveVersion: (id, data) => api.post(`/waverider/strategies/${id}/versions`, data),
  versions: (id) => api.get(`/waverider/strategies/${id}/versions`),
  rollback: (id, versionId) => api.post(`/waverider/strategies/${id}/rollback/${versionId}`),
  // 只校验不落库，返回 fatal（存不进去）与 warnings（能用但不建议）两类
  validate: (id, data) => api.post(`/waverider/strategies/${id}/validate`, data),
  templates: () => api.get('/waverider/templates'),
  applyTemplate: (code, strategyId) => api.post(`/waverider/templates/${code}/apply`, null, { params: { strategyId } }),
  diff: (v1, v2) => api.get(`/waverider/versions/${v1}/diff/${v2}`),
  // 手工运行会真的读行情表并落候选，给足超时；dryRun=true 只算不落库
  run: (data) => api.post('/waverider/run', data, { timeout: 60000 }),
  runs: (strategyId, date) => api.get('/waverider/runs', { params: { strategyId, date } }),
  // date 不传时返回「最近一个已产出的交易日」；一只都没有时带 emptyReason 说明卡在哪一步
  candidates: (strategyId, date) => api.get('/waverider/candidates', { params: { strategyId, date }, skipErrorToast: true }),
  nodes: (params) => api.get('/waverider/nodes', { params }),
  markNode: (data) => api.post('/waverider/nodes', data),
  cancelNode: (id) => api.delete(`/waverider/nodes/${id}`),
  review: (strategyId, from, to) => api.get('/waverider/review', { params: { strategyId, from, to }, timeout: 30000, skipErrorToast: true }),
  exportCandidates: (strategyId, date, format) => api.get('/waverider/export', { params: { strategyId, date, format } })
}
