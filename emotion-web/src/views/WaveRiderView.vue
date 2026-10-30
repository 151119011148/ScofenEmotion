<template>
  <div class="waverider">
    <div class="page-head">
      <div>
        <h2>策略选股</h2>
        <!-- 整段是口径说明（买点在哪、收益以哪个价起算、备选口径），属策略定义不是结果 -->
        <p class="sub" v-if="$canRule">
          WaveRider · 连板周期选股引擎。候选为 <b>T 日已涨停</b>的个股。
          本策略是 <b>打板</b>策略：买点在 T 日涨停板上，收益基准取 <b>T 日收盘价</b>（即 T 日涨停价）；
          同时并排给出「D+1 开盘再接」的备选口径供对比。
        </p>
      </div>
      <div class="head-actions">
        <el-button v-if="userStore.isSuperAdmin" size="small" :loading="running" @click="runNow">立即运行</el-button>
        <el-button size="small" @click="loadAll">刷新</el-button>
      </div>
    </div>

    <div class="toolbar">
      <span class="lab">策略</span>
      <el-select v-model="strategyId" placeholder="选择策略" size="small" style="width: 200px"
        @change="loadAll">
        <el-option v-for="s in strategies" :key="s.id" :label="s.name" :value="s.id" />
      </el-select>

      <span class="lab">交易日</span>
      <el-date-picker v-model="date" type="date" size="small" value-format="YYYY-MM-DD"
        placeholder="取最近一个已产出的交易日" :disabled-date="disabledDate" :cell-class-name="cellClass"
        style="width: 170px" @change="loadCandidates" />

      <span class="lab">导出</span>
      <el-button size="small" text @click="doExport('md')">md</el-button>
      <el-button size="small" text @click="doExport('csv')">csv</el-button>

      <span v-if="runMeta" class="run-meta">
        {{ runMeta.date }} · {{ runMeta.status }}
        <template v-if="runMeta.cost != null"> · {{ runMeta.cost }} ms</template>
      </span>
    </div>

    <el-alert v-if="emptyReason" :title="emptyReason" type="warning" :closable="false" show-icon class="mb12" />
    <!-- 告警印的是引擎内部的裸代码（NO_NODE 之类），是判据不是结果 -->
    <el-alert v-if="$canRule && warnText" :title="warnText" type="info" :closable="false" show-icon class="mb12" />

    <!-- ---------- 候选池 ---------- -->
    <el-card class="blk" shadow="never">
      <template #header>
        <div class="blk-head">
          <span>候选池</span>
          <span class="blk-sub" v-if="candidates.length">
            共 {{ candidates.length }} 只<template v-if="nodeTagCount">（其中来自节点追踪 {{ nodeTagCount }} 只）</template><template v-if="firstBoardCount">（其中年线首板 {{ firstBoardCount }} 只）</template>
            · 组合总仓位 {{ totalPosition }}%<template v-if="$canRule">
            · 按「封单强度」<b>降序</b>排列，封单越强越靠前（打板口径下唯一跨档单调的正向因子）
            · 题材取 <b>通达信概念板块</b>，按当日该题材的涨停家数降序</template>
          </span>
        </div>
      </template>

      <!-- 列宽全部改成固定值，不用 min-width：el-table 的算法会把容器的富余宽度**全塞给弹性列**
           （见其 table-layout 的 updateColumnsWidth：单颗弹性列＝minWidth + 全部富余），
           1440 屏下名称会被撑到 300~622px，里面只放三四个字的票名——这就是「宽度不美观」的根因。
           固定列没有弹性列时走另一条分支，表宽恒等于各列之和，窗口再宽也只留右侧空白，不再拉伸。

           可用宽 = 视口 − 290（el-aside 200 + .main-content padding 48 + el-card 42）。
           本表八列 40+216+60+236+96+112+78+116 = 954，四档都不出横向滚动条：
             1512 → 1222（余 268）  1440 → 1150（余 196）
             1366 → 1076（余 122）  1280 →  990（余  36）
           与下面的复盘池共用前导网格（# 40 / 名称 216 / 连板 60），两张表叠着看时前三列对齐。
           单元格左右内边距压到 6px（见下面 .tbl :deep(.el-table .cell)），比逐列抠宽度有效。
           各列的零裁切地板（size=small 字号 12px、排序箭头 24px、el-tag--small 每字约 12px + 16px 内边距）：
             连板 60（表头 2 字 + 箭头，正好取到地板）  封单强度 84 → 96  得分 99 → 112
             警示 82（最长单标「一字断魂刀」76 + 6）→ 116，两标同时命中时 .alerts 折行
             名称/题材允许折行（.nm/.thm 都 flex-wrap），压不住就多折一行，不撑破表格。 -->
      <!-- 手机档：同一批 candidates 换成卡片流。八列列宽之和 954，而 390 屏上去掉外壳与
           卡片内边距只剩约 340——这不是「抠像素能塞进去」的量级，所以不缩表，改读法：
           一张卡一只票，把结论按「先名字、再板数与得分、再封单强度与仓位、最后警示」排下来。

           刻意不放任何 hover 浮层，也刻意不放规则：触屏没有 hover，而桌面上那些浮层里装的是
           得分构成条、逐项权重、仓位公式、判据阈值——那些本来就归 $canRule 管。
           卡片只印结果。代码在桌面上藏在名称的 tooltip 里，手机上必须直接印出来：
           盘中拿手机看完要照着敲进券商 App，看不到代码的候选等于没有候选。 -->
      <div v-if="isNarrow" class="m-cards">
        <div v-for="row in candidates" :key="row.code" class="m-card">
          <div class="mc-head">
            <span class="mc-rank">{{ row.rankNo }}</span>
            <span class="mc-name">
              <span class="nm-text tape-link" @click="openStockTape(row.code, row.name, date)">{{ row.name }}</span>
              <em class="mc-code">{{ row.code }}</em>
            </span>
            <span class="mc-board">{{ row.board }} 板</span>
            <span class="mc-score">{{ pt(row.score) }}</span>
          </div>
          <div class="mc-tags">
            <el-tag v-if="firstBoardTag(row)" size="small" effect="dark" :type="firstBoardTag(row).type">
              {{ firstBoardTag(row).text }}
            </el-tag>
            <el-tag v-for="t in nodeTagsOf(row)" :key="t.kind" size="small" effect="dark"
              :type="t.type">{{ t.text }}</el-tag>
            <el-tag v-for="t in topThemes(row)" :key="t.name" size="small" effect="plain"
              class="tag-theme">{{ t.name }}</el-tag>
            <span v-if="restThemes(row).length" class="more">+{{ restThemes(row).length }}</span>
            <span v-if="!nodeTagsOf(row).length && !topThemes(row).length" class="mut">
              {{ row.topic || '—' }}
            </span>
          </div>
          <div class="mc-grid">
            <div class="mc-cell">
              <i>封单强度</i>
              <b>
                <template v-if="sealRatio(row) != null">{{ sealRatio(row).toFixed(2) }}%</template>
                <template v-else>—</template>
                <em v-if="needQueue(row)" class="mc-queue">排队</em>
              </b>
            </div>
            <div class="mc-cell">
              <i>建议仓位</i>
              <b class="pos">{{ posText(row.suggestPosition) }}</b>
            </div>
          </div>
          <div v-if="row.alertFlag || row.riskFlag" class="mc-alerts">
            <el-tag v-if="row.alertFlag" size="small" type="danger" effect="dark">
              {{ alertText(row.alertFlag) }}
            </el-tag>
            <el-tag v-if="row.riskFlag" size="small" :type="riskType(row.riskFlag)" effect="dark">
              {{ riskText(row.riskFlag) }}
            </el-tag>
          </div>
        </div>
      </div>

      <div v-else class="tbl">
        <el-table :data="candidates" row-key="code" size="small" stripe :row-class-name="rowClass" style="width: 100%">
          <el-table-column prop="rankNo" label="#" width="40" align="center" />
          <el-table-column label="名称" width="216">
            <template #default="{ row }">
              <div class="nm">
                <el-tooltip placement="top" :show-after="150">
                  <template #content>
                    <div>代码 {{ row.code }}</div>
                  </template>
                  <span class="nm-text tape-link" @click="openStockTape(row.code, row.name, date)">{{ row.name }}</span>
                </el-tooltip>
                <span class="nm-tags">
                  <el-tag v-if="firstBoardTag(row)" size="small" effect="dark" :type="firstBoardTag(row).type"
                    :title="firstBoardTag(row).title">{{ firstBoardTag(row).text }}</el-tag>
                  <el-tag v-for="t in nodeTagsOf(row)" :key="t.kind" size="small" effect="dark"
                    :type="t.type" :title="t.title">{{ t.text }}</el-tag>
                </span>
              </div>
            </template>
          </el-table-column>
          <el-table-column label="连板" prop="board" width="60" align="center" sortable>
            <template #default="{ row }">
              <span class="board">{{ row.board }}</span>
            </template>
          </el-table-column>
          <el-table-column label="题材" width="236">
            <template #default="{ row }">
              <span v-if="row.tdxThemes && row.tdxThemes.length" class="thm">
                <el-tag v-for="t in topThemes(row)" :key="t.name" size="small" effect="plain"
                  class="tag-theme" :title="themeTip(t)">{{ t.name }}</el-tag>
                <span v-if="restThemes(row).length" class="more"
                  :title="restTip(row)">+{{ restThemes(row).length }}</span>
              </span>
              <span v-else class="mut"
                title="这只票在通达信题材索引里没有记录，退回引擎分组用的行业">{{ row.topic || '—' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="封单强度" width="96" align="right" header-align="right" sortable
            :sort-method="compareSeal">
            <template #default="{ row }">
              <span v-if="sealRatio(row) != null" class="num">{{ sealRatio(row).toFixed(2) }}%</span>
              <span v-else class="mut">—</span>
              <el-tag v-if="needQueue(row)" size="small" type="warning" effect="plain" class="qtag">排队</el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="score" label="得分" width="112" align="right" header-align="right" sortable>
            <template #header>
              <span class="th-score">
                得分
                <!-- 整颗 tooltip 是本页最密的一处规则倾倒：逐项权重、风险权重、成交额门槛、
                     满分（正权重之和）、单票仓位上限、仓位公式、整条温度档位阶梯。
                     v-if 挂在 el-tooltip 上，连它默认槽里那个「?」标记一起消失，不留坏掉的装饰。 -->
                <el-tooltip v-if="$canRule" placement="bottom" effect="dark" :disabled="!cfg">
                  <template #content>
                    <div class="sr">
                      <b class="sr-title">得分 = 四项相加 − 风险扣分（满分 {{ scoreRule.ceiling }} 分）</b>
                      <div v-for="t in scoreRule.terms" :key="t.key" class="sr-term">
                        <span class="sr-w">{{ t.weight }} ×</span>
                        <span class="sr-body">
                          <span class="sr-n">{{ t.name }}</span>
                          <span class="sr-d">{{ t.desc }}</span>
                        </span>
                      </div>
                      <div class="sr-term">
                        <span class="sr-w">−{{ scoreRule.risk }} ×</span>
                        <span class="sr-body">
                          <span class="sr-n">风险</span>
                          <span class="sr-d">缩量一字（换手&lt;2% 且成交额低于 {{ scoreRule.minAmount }} 亿）或换手&gt;30%，命中即扣满这一档；高控庄票另算，按<b>两倍</b>扣</span>
                        </span>
                      </div>
                      <div class="sr-note">
                        得分不是默认排序依据（# 列走服务端封单强度降序），点本列表头可按得分升/降序。
                        它决定建议仓位＝{{ scoreRule.maxPos }} × 得分 ÷ 当日最高分 × 温度系数，带风险标记的再折半。
                        温度系数按当日情绪温度分档（{{ tempRule }}），当日没复盘出温度时仓位<b>置空</b>、不按 0 处理。
                      </div>
                    </div>
                  </template>
                  <span class="rule-mark">?</span>
                </el-tooltip>
              </span>
            </template>
            <template #default="{ row }">
              <el-tooltip placement="left" effect="dark" :show-after="120">
                <template #content>
                  <div class="sr">
                    <b class="sr-title">{{ row.name }} · 得分构成</b>
                    <template v-if="bdOf(row)">
                      <div v-if="$canRule" class="sr-note sr-note-top">
                        满分 {{ pt(bdOf(row).ceiling) }} 分（四项正权重之和，不含扣分）
                      </div>
                      <div v-for="t in bdOf(row).terms" :key="t.key" class="sr-row">
                        <span v-if="$canRule" class="sr-w">{{ pt(t.weight) }} ×</span>
                        <span class="sr-body">
                          <span class="sr-n">{{ termName(t.key) }}</span>
                          <span v-if="$canRule" class="sr-d">{{ rawText(t) }}</span>
                        </span>
                        <span class="sr-v" :class="termCls(t.value)">{{ signed(t.value) }}</span>
                      </div>
                      <div class="sr-foot">
                        合计 <b>{{ pt(bdOf(row).score) }}</b><template v-if="$canRule"> / 满分 {{ pt(bdOf(row).ceiling) }} 分</template>
                        · 当日最高板 {{ bdOf(row).max_board }} 板
                      </div>
                    </template>
                    <div v-else class="sr-note">
                      这一行产出于明细功能之前，只存了总分；重跑当日即可补上构成，这里不猜。
                    </div>
                  </div>
                </template>
                <span class="sc">
                  <span :class="['sc-val', { 'sc-empty': row.score == null }]">
                    {{ pt(row.score) }}
                  </span>
                  <!-- 条的总长恒等于满分、每段长度正比于该项权重 —— 它就是 score_weights 的图形版，
                       藏了数字留着条等于白藏。分数本身照旧给所有人。 -->
                  <span v-if="$canRule" :class="['sc-bar', { 'sc-bar-none': !bdOf(row) }]">
                    <i v-for="(s, i) in segsOf(row)" :key="i" :class="{ pen: s.pen }"
                      :style="{ width: s.width, background: s.pen ? '' : s.color }" />
                  </span>
                </span>
              </el-tooltip>
            </template>
          </el-table-column>
          <el-table-column label="建议仓位" width="78" align="right" header-align="right">
            <template #default="{ row }">
              <span class="num pos" :title="posTip(row)">{{ posText(row.suggestPosition) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="警示" width="116">
            <template #default="{ row }">
              <span v-if="row.alertFlag || row.riskFlag" class="alerts">
                <el-tag v-if="row.alertFlag" size="small" type="danger" effect="dark"
                  :title="alertTip(row.alertFlag)">{{ alertText(row.alertFlag) }}</el-tag>
                <el-tag v-if="row.riskFlag" size="small" :type="riskType(row.riskFlag)" effect="dark"
                  :title="riskTip(row.riskFlag)">{{ riskText(row.riskFlag) }}</el-tag>
              </span>
              <span v-else class="mut">—</span>
            </template>
          </el-table-column>
        </el-table>
      </div>

      <!-- 本页最大的一处可见泄漏：标签图例、D0候选挂标规则、题材标签规则、两档警示判据、
           「扣分跟着档位走——高控庄票按两倍扣」、仓位再乘温度档位系数、封单 ≥150% 排队阈值。
           标签本身（节点票/锚定龙头/D0候选、警示文字）都还在表里，它们是结果；这里藏的是「怎么判出来的」。 -->
      <p class="fn" v-if="$canRule">
        标签怎么看：名称后面 <b>节点票 / 锚定龙头 / D0候选</b>＝它出现在「节点追踪」的某条节点里，
        悬浮看是哪一段周期、什么状态（鼠标停在名称上显示代码）；
        其中 <b>D0候选</b> 只在该节点 D0 的<b>次一交易日</b>挂标，且按当日明细复算＝<b>D0 当天的全部二板</b>
        （只按日子挂标，不再读节点上那份手打名单；节点复算的接位候选池按老龙放量日重定，两者口径已不同），
        节点票与锚定龙头是身份标，不看日子；
        蓝底的 <b>题材</b>＝通达信概念板块，按当日该题材的涨停家数降序，只铺前 3 个，
        多的折成 <b>+N</b>（悬浮看全部与家数）。
        <b>警示</b>列分两档。<b>红底＝最高</b>：<b>一字断魂刀</b>（今日与昨日连续锁死、小盘、封成比高、换手低，
        大概率<b>排不到队</b>；与「连板生态」页同一判据，只影响买不买得到，不剔除也不降权）
        与 <b>高控庄票</b>（连板≥2、当日一字锁死、<b>换手&lt;2% 且成交额≤1亿</b>的地量、
        本段连板里<b>≥2 天</b>一字锁死、首板日流通≤35亿）。
        <b>琥珀＝低一档</b>：一字缩量 / 过度换手。
        除一字断魂刀外都是风险项，建议仓位一律折半；扣分<b>跟着档位走</b>——
        高控庄票按<b>两倍</b>扣，一字缩量 / 过度换手 按一倍。
        <b>建议仓位</b>还要再乘<b>当日情绪温度</b>的档位系数（档位见「得分」表头，只降不做 0）；
        显示 <b>—</b> 是当日<b>没有温度记录</b>（仓位置空，不是算出 0）。
      </p>

      <div v-if="!candidates.length" class="empty">
        当日无命中候选<template v-if="emptyReason">（原因见上方提示）</template>
      </div>
    </el-card>

    <!-- ---------- 复盘池 ---------- -->
    <!-- 朝后看：上一批候选的验证结果。与上面的候选池互补——那张表在最新一天永远没有 T+1 可显示
         （验证日还没到），真有内容的日子要往回翻日期才看得到，而那不是晚上复盘的姿势。

         列宽：九列全固定 40+216+60+78+116+92+92+92+88 = 874，没有弹性列，容器再宽也只留右侧空白，
         不会把某一列撑开（原因见上面候选池那段注释里的 el-table 算法）。
         前导三列 #/名称/连板 与候选池逐字同宽，两张表上下叠着看是对齐的。
         三列百分比（跳空 / 打板 / 接盘）各给 92，比「+10.01%」的实际占位富余一截——
         这是有意的：它们是最需要横向扫读的三列，挤在一起看不清。

         实测（1280 屏、量法同上面候选池）：本表 874 全部落在容器 975 内，零裁切、无横向滚动。

         这里刻意不放题材 / 得分 / 封单强度：复盘要回答的是「昨天那批今天怎么样了」，
         选题理由属于候选日那天，重列一遍只会把九列挤回十二列，又把宽度预算吃光。
         同理不放节点标——它不是复盘池的列，后端也没给这批行挂 nodeTags。 -->
    <el-card class="blk" shadow="never">
      <template #header>
        <div class="blk-head">
          <span>复盘池</span>
          <span class="blk-sub" v-if="reviewPool">
            候选日 <b>{{ reviewPool.tradeDate }}</b>
            <template v-if="reviewPool.t1Date"> · 验证日 {{ reviewPool.t1Date }}</template>
            · {{ reviewPool.candidateCount }} 只，已验证 {{ reviewPool.verifiedCount }}
          </span>
        </div>
      </template>

      <div v-if="!reviewPool" class="empty">
        这是该策略第一批候选，还没有可复盘的前一交易日
      </div>

      <template v-else>
        <!-- 手机档：复盘池读的是「昨天那批今天怎么样了」，所以卡片第一行就把结果说完
             （晋级 / 未连板 / 待验证），第二行才是两个收益口径与跳空。
             接盘收益在桌面上是加粗的那一列（排不到队时真正拿到的数），这里同样加粗。 -->
        <div v-if="isNarrow" class="m-cards">
          <div v-for="row in reviewPool.candidates" :key="row.code" class="m-card">
            <div class="mc-head">
              <span class="mc-rank">{{ row.rankNo }}</span>
              <span class="mc-name">
                <span class="nm-text tape-link" @click="openStockTape(row.code, row.name, reviewPool.tradeDate)">{{ row.name }}</span>
                <em class="mc-code">{{ row.code }}</em>
              </span>
              <span class="mc-board">{{ row.board }} 板</span>
              <span v-if="!t1Of(row)" class="mc-wait">待验证</span>
              <el-tag v-else-if="t1Of(row).promoted === 1" size="small" type="danger" effect="dark">晋级</el-tag>
              <el-tag v-else size="small" type="success" effect="dark">未连板</el-tag>
            </div>
            <div class="mc-grid">
              <div class="mc-cell">
                <i>T+1 跳空</i>
                <b :class="t1Of(row) && t1Of(row).gapPct != null ? cls(t1Of(row).gapPct) : 'mut'">
                  {{ t1Of(row) ? pctOr(t1Of(row).gapPct) : '—' }}
                </b>
              </div>
              <div class="mc-cell">
                <i>打板收益</i>
                <b :class="t1Of(row) && t1Of(row).t1ChangePct != null ? cls(t1Of(row).t1ChangePct) : 'mut'">
                  {{ t1Of(row) ? pctOr(t1Of(row).t1ChangePct) : '—' }}
                </b>
              </div>
              <div class="mc-cell">
                <i>接盘收益</i>
                <b class="mc-strong" :class="bPct(row) != null ? cls(bPct(row)) : 'mut'">
                  {{ pctOr(bPct(row)) }}
                </b>
              </div>
              <div class="mc-cell">
                <i>建议仓位</i>
                <b class="pos">{{ posText(row.suggestPosition) }}</b>
              </div>
            </div>
            <div v-if="row.alertFlag || row.riskFlag" class="mc-alerts">
              <el-tag v-if="row.alertFlag" size="small" type="danger" effect="dark">
                {{ alertText(row.alertFlag) }}
              </el-tag>
              <el-tag v-if="row.riskFlag" size="small" :type="riskType(row.riskFlag)" effect="dark">
                {{ riskText(row.riskFlag) }}
              </el-tag>
            </div>
          </div>
        </div>

        <div v-else class="tbl">
          <el-table :data="reviewPool.candidates" row-key="code" size="small" stripe style="width: 100%">
            <el-table-column prop="rankNo" label="#" width="40" align="center" />
            <el-table-column label="名称" width="216">
              <template #default="{ row }">
                <el-tooltip placement="top" :show-after="150">
                  <template #content>
                    <div>代码 {{ row.code }}</div>
                  </template>
                  <span class="nm-text tape-link" @click="openStockTape(row.code, row.name, reviewPool.tradeDate)">{{ row.name }}</span>
                </el-tooltip>
              </template>
            </el-table-column>
            <el-table-column label="连板" prop="board" width="60" align="center" sortable>
              <template #default="{ row }">
                <span class="board">{{ row.board }}</span>
              </template>
            </el-table-column>
            <el-table-column label="建议仓位" width="78" align="right" header-align="right">
              <template #default="{ row }">
                <span class="num pos" :title="posTip(row)">{{ posText(row.suggestPosition) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="警示" width="116">
              <template #default="{ row }">
                <span v-if="row.alertFlag || row.riskFlag" class="alerts">
                  <el-tag v-if="row.alertFlag" size="small" type="danger" effect="dark"
                    :title="alertTip(row.alertFlag)">{{ alertText(row.alertFlag) }}</el-tag>
                  <el-tag v-if="row.riskFlag" size="small" :type="riskType(row.riskFlag)" effect="dark"
                    :title="riskTip(row.riskFlag)">{{ riskText(row.riskFlag) }}</el-tag>
                </span>
                <span v-else class="mut">—</span>
              </template>
            </el-table-column>
            <el-table-column label="T+1 跳空" width="92" align="right" header-align="right">
              <template #default="{ row }">
                <span v-if="t1Of(row) && t1Of(row).gapPct != null" :class="['num', cls(t1Of(row).gapPct)]">
                  {{ pct(t1Of(row).gapPct) }}
                </span>
                <span v-else class="mut">—</span>
              </template>
            </el-table-column>
            <el-table-column label="打板收益" width="92" align="right" header-align="right">
              <template #default="{ row }">
                <span v-if="t1Of(row) && t1Of(row).t1ChangePct != null" :class="['num', cls(t1Of(row).t1ChangePct)]">
                  {{ pct(t1Of(row).t1ChangePct) }}
                </span>
                <span v-else class="mut">—</span>
              </template>
            </el-table-column>
            <el-table-column label="接盘收益" width="92" align="right" header-align="right">
              <template #default="{ row }">
                <span v-if="bPct(row) != null" :class="['num', cls(bPct(row))]">
                  <b>{{ pct(bPct(row)) }}</b>
                </span>
                <span v-else class="mut">—</span>
              </template>
            </el-table-column>
            <el-table-column label="结果" width="88" align="center">
              <template #default="{ row }">
                <span v-if="!t1Of(row)" class="mut">待验证</span>
                <el-tag v-else-if="t1Of(row).promoted === 1" size="small" type="danger" effect="dark">晋级</el-tag>
                <el-tag v-else size="small" type="success" effect="dark">未连板</el-tag>
              </template>
            </el-table-column>
          </el-table>
        </div>

        <!-- 两个收益公式、晋级判据（D+1 仍封涨停且连板数正好多一板）、建议仓位读落库值的说明。
             列名与数字本身照旧给所有人——「打板收益 +3.2%」是结果，怎么算出来的才是规则。 -->
        <p class="fn" v-if="$canRule">
          两个收益口径并排给，是因为本策略的真实买点在 <b>D 日涨停板上</b>：
          <b>打板收益</b>＝<code>close(D+1) / close(D) − 1</code>，排得到队时你实际拿到的；
          <b>接盘收益</b>＝<code>close(D+1) / open(D+1) − 1</code>，排不到队、次日开盘再接的备选口径，
          由打板收益与 <b>T+1 跳空</b>推出来，不回上游取价。
          <b>结果</b>看的是<b>晋级</b>——D+1 仍封涨停<b>且</b>连板数正好比 D 日多一板——而不是赚亏，
          所以会出现「打板收益为正、结果却是未连板」：高开回落那种，钱可能赚了，板没接上。
          <b>建议仓位</b>读的是这一行<b>当前落库</b>的值；历史重跑之后它会跟着变，
          不再是你当晚看到的那个数，表头的候选日就是用来对齐这件事的。
        </p>

        <div v-if="!reviewPool.verifiedCount" class="empty">
          <template v-if="!reviewPool.t1Date">
            {{ reviewPool.tradeDate }} 的次日交易日还没到，等它收盘才有得验
          </template>
          <template v-else>
            验证日 {{ reviewPool.t1Date }} 的行情已入库，是 T+1 回补还没跑——每交易日 20:30 补一次，跑完这里自动出数
          </template>
        </div>
      </template>
    </el-card>

    <!-- ---------- 漏斗 ---------- -->
    <!-- 键名里嵌着活的 min_board_count（引擎写的是 "连板≥" + cfg.getMinBoardCount()），
         原样印出来就是把可调阈值印出来。后端对非超管也已经不给 funnel 这个键，
         这里再闸一道：前端自己站得住，不依赖接口裁剪。 -->
    <el-card v-if="$canRule && funnel.length" class="blk" shadow="never">
      <template #header><span>筛选漏斗</span></template>
      <div class="funnel">
        <div v-for="(f, i) in funnel" :key="f.key" class="funnel-step">
          <span class="f-lab">{{ f.key }}</span>
          <span class="f-val">{{ f.value }}</span>
          <span v-if="i < funnel.length - 1" class="f-arrow">→</span>
        </div>
      </div>
      <p class="fn">
        每一步都记数，是为了让「为什么只剩这几只」有答案；也是防止某个阈值悄悄变成死分支——
        调高 <code>min_board_count</code> 后如果这里长期是 0，说明那条规则已经不会命中了。
      </p>
    </el-card>

    <!-- ---------- 复盘 ---------- -->
    <el-card class="blk" shadow="never">
      <template #header>
        <div class="blk-head">
          <span>复盘（近 30 个自然日）</span>
          <span class="blk-sub" v-if="review">已验证样本 {{ (review.overall && review.overall.n) || 0 }} 条</span>
        </div>
      </template>

      <template v-if="review && review.overall && review.overall.n">
        <div class="kpis">
          <div class="kpi">
            <div class="k-lab">晋级率</div>
            <div class="k-val up">{{ pctOr(review.overall.promoteRate) }}</div>
          </div>
          <div class="kpi">
            <div class="k-lab">打板收益（T 日封板买入）</div>
            <div class="k-val" :class="cls(review.overall.avgChangeA)">{{ pctOr(review.overall.avgChangeA) }}</div>
            <div class="k-fn" v-if="$canRule">本策略真实口径，前提是当天排到了队</div>
          </div>
          <div class="kpi">
            <div class="k-lab">接盘收益（D+1 开盘买）</div>
            <div class="k-val" :class="cls(review.overall.avgChangeB)">{{ pctOr(review.overall.avgChangeB) }}</div>
            <div class="k-fn" v-if="$canRule">备选打法：放弃打板、次日开盘再接</div>
          </div>
          <div class="kpi">
            <div class="k-lab">胜率（打板 / 接盘）</div>
            <div class="k-val">
              {{ pctOr(review.overall.winRateA) }}<span class="mut"> / </span>{{ pctOr(review.overall.winRateB) }}
            </div>
          </div>
          <div class="kpi">
            <div class="k-lab">盈亏比</div>
            <div class="k-val">{{ review.overall.profitLossRatio == null ? '—' : review.overall.profitLossRatio }}</div>
          </div>
          <div class="kpi">
            <div class="k-lab">平均跳空</div>
            <div class="k-val" :class="cls(review.overall.avgGap)">{{ pctOr(review.overall.avgGap) }}</div>
          </div>
        </div>

        <table class="bk">
          <thead>
            <tr>
              <th>跳空区间</th><th>样本</th><th>占比</th><th>晋级率</th>
              <th>打板收益</th><th>接盘收益</th><th>接盘胜率</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="b in review.gapBuckets || []" :key="b.label">
              <td>{{ b.label }}</td>
              <td class="num">{{ b.n || 0 }}</td>
              <td class="num">{{ b.n ? ((b.n / review.overall.n) * 100).toFixed(1) + '%' : '—' }}</td>
              <td class="num">{{ pctOr(b.promoteRate) }}</td>
              <td class="num"><span :class="cls(b.avgChangeA)">{{ pctOr(b.avgChangeA) }}</span></td>
              <td class="num"><span :class="cls(b.avgChangeB)">{{ pctOr(b.avgChangeB) }}</span></td>
              <td class="num">{{ pctOr(b.winRateB) }}</td>
            </tr>
          </tbody>
        </table>
        <p class="fn" v-if="$canRule">
          跳空越低越「买得到」，而接盘口径的收益对跳空高度极其敏感。注意「一字/高开」那一档：
          它在打板口径下最好看，在接盘口径下却是负的——溢价在隔夜一次吃完了。
          这正是打板与追高的分野。
        </p>

        <table class="bk bk2">
          <thead>
            <tr>
              <th>封单强度{{ $canRule ? '（封单额 ÷ 成交额）' : '' }}</th><th>样本</th><th>晋级率</th>
              <th>打板收益</th><th>打板胜率</th><th>接盘收益</th><th>接盘胜率</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="k in review.bySealBucket || []" :key="k.label">
              <td>{{ k.label }}</td>
              <td class="num">{{ k.n || 0 }}</td>
              <td class="num">{{ pctOr(k.promoteRate) }}</td>
              <td class="num"><span :class="cls(k.avgChangeA)">{{ pctOr(k.avgChangeA) }}</span></td>
              <td class="num">{{ pctOr(k.winRateA) }}</td>
              <td class="num"><span :class="cls(k.avgChangeB)">{{ pctOr(k.avgChangeB) }}</span></td>
              <td class="num">{{ pctOr(k.winRateB) }}</td>
            </tr>
          </tbody>
        </table>
        <p class="fn" v-if="$canRule">
          这张表就是「封单锁死不再剔除、反而置顶」的依据本身：以 <b>T 日涨停价</b>（本策略买点）买入时，
          平均收益与胜率沿封单强度<b>严格单调递增</b>；换成 <b>D+1 开盘价</b>买则单调递减。
          所以封单强度只在「打板」口径下是正向因子——「买不进」这件事，只对「等 D+1 再接」成立。
          清单里带 <b>排队</b> 标签的，就是封单 ≥150%、需要集合竞价挂涨停价排队的样本。
        </p>
      </template>
      <div v-else class="empty">还没有可复盘的样本（需要候选产生后再过一个交易日）</div>
    </el-card>

    <p class="disclaimer">
      本页为交易辅助工具输出，<b>不构成任何投资建议</b>。所有个股与数值取自历史行情，
      仅用于说明算法口径。短线交易风险极高，请结合自身风险承受能力谨慎决策。
    </p>
  </div>
</template>

<script setup>
import { computed, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { waveriderApi } from '../api/modules'
import { openStockTape } from '../utils/stockTape'
import { useTradingCalendar } from '../utils/tradingCalendar'
import { useUserStore } from '../stores/user'
import { canSeeRules } from '../utils/ruleVisibility'
import { useNarrow } from '../utils/narrowScreen'

const { cellClass, disabledDate, loadTradingDays } = useTradingCalendar()
const userStore = useUserStore()
/** 手机档：两张表换成卡片流。断点与下面那条 @media 必须同数（见 narrowScreen.js）。 */
const { isNarrow } = useNarrow()

const strategies = ref([])
const strategyId = ref(null)
const date = ref(null)
const candidates = ref([])
/** 上一候选日 + 它的 T+1 验证结果；null = 这就是该策略第一批候选，没有可复盘的前一日。 */
const reviewPool = ref(null)
const emptyReason = ref('')
const warnText = ref('')
const funnel = ref([])
const review = ref(null)
const running = ref(false)
const runMeta = ref(null)
/** 当前策略的生效配置。得分规则的说明要引用真实权重，不能写死。 */
const cfg = ref(null)

/**
 * 「来自节点追踪」的标记：后端读侧把命中的 t_node_event 挂在 row.nodeTags 上（瞬态，不落库）。
 * 三种角色：节点票（它是这条节点的 node_stock）、锚定龙头、D0 候选。
 * 这里是纯展示层——只做分组与文案，判据一律在服务端。
 */
const NODE_KIND_TEXT = { NODE_STOCK: '节点票', ANCHOR: '锚定龙头', D0_CAND: 'D0候选' }
const NODE_KIND_TYPE = { NODE_STOCK: 'danger', ANCHOR: 'warning', D0_CAND: 'info' }

const nodeTagCount = computed(
  () => candidates.value.filter((c) => c.nodeTags && c.nodeTags.length).length
)

const firstBoardCount = computed(
  () => candidates.value.filter((c) => c.hitPrinciplesJson
    && c.hitPrinciplesJson.indexOf('FIRST_BOARD') >= 0).length
)

/**
 * 同一角色可能命中多条节点事件（一只票既当过甲节点的节点票、又是乙节点的 D0 候选），
 * 合成一个标签显示数量，来源明细放在悬浮里——列宽有限，塞不下每条事件的 D0 与状态。
 */
function nodeTagsOf(row) {
  const list = (row && row.nodeTags) || []
  const byKind = {}
  for (const t of list) {
    if (!byKind[t.kind]) byKind[t.kind] = []
    byKind[t.kind].push(t)
  }
  return Object.keys(byKind).map((kind) => {
    const items = byKind[kind]
    const text = NODE_KIND_TEXT[kind] || kind
    const title = items.map((x) => {
      const parts = ['#' + (x.eventId || '—'), 'D0 ' + (x.d0Date || '—')]
      if (x.status) parts.push(x.status)
      if (x.nodeStock && kind !== 'NODE_STOCK') parts.push('节点票 ' + x.nodeStock)
      if (x.anchorStock) parts.push('锚龙 ' + x.anchorStock)
      if (x.theme) parts.push(x.theme)
      return text + '：' + parts.join(' · ')
    }).join('\n')
    return {
      kind,
      text: items.length > 1 ? text + '×' + items.length : text,
      type: NODE_KIND_TYPE[kind] || 'info',
      title
    }
  })
}

/**
 * 「年线首板」来源标记：与身位清单并行的另一条来源（1 板、收盘站上 250 日均线）。
 * 判据原文（250 日、含当日）只给超管；题材不再是门槛，所以这里也不再提它。
 */
function firstBoardTag(row) {
  const j = row && row.hitPrinciplesJson
  if (!j || j.indexOf('FIRST_BOARD') < 0) return null
  return {
    text: '年线首板',
    type: 'success',
    title: canSeeRules()
      ? `首板（1 板）：收盘价站上 250 日均线（含当日）。\n来自 D6 首板生态「高低切年线种子」，15:30 选股任务落库；\n名额按题材档位排：梯队里没有该题材 → 与当日最高板同题材 → 其余比封单强度`
      : '来自首板生态的年线首板'
  }
}

/**
 * 执行预警的文案。后端只回代码，文案在这一层。
 *
 * <p>它和 {@code riskFlag} 不是一回事：预警说的是「大概率买不进」，风险项说的是
 * 「质地有风险、要折算仓位」。两者会同时出现在「警示」格里，所以是两个标签并排。
 */
function alertText(flag) {
  if (flag === 'DUANDAO') return '一字断魂刀'
  return flag
}

/**
 * 一字断魂刀的悬浮解释。必须讲清「买不进」不等于「不该选」——
 * 判据与「连板生态」页完全同一份（后端共用一个 isDuanDao），这里只做说明，不重算。
 */
function alertTip(flag) {
  // 整条都是阈值字面量（首封时刻／炸板数／流通市值／封单额／封成比／换手），
  // 标签本身照旧渲染，只把 :title 置空
  if (!canSeeRules()) return ''
  if (flag === 'DUANDAO') {
    return '今日与昨日连续锁死（首封≤09:30:30 且 0 炸板）＋流通≤35亿＋(封单≥10亿 或 封成比≥3)＋换手<5%；'
      + '判据与「连板生态」页一致。它大概率排不到队，只能集合竞价挂涨停价。'
      + '封单锁死恰是本策略最强的正向因子，所以不剔除、不降权、不改排序。'
  }
  return ''
}

/**
 * 题材标签最多铺几个。
 *
 * <p>一只涨停票实测带 1~11 个通达信题材，全铺出来这一格就成了一堵墙。
 * 后端已经按「当日该题材的涨停家数」降序排好，所以前 3 个就是最热的那几个。
 */
const THEME_SHOW = 3

function topThemes(row) {
  return ((row && row.tdxThemes) || []).slice(0, THEME_SHOW)
}

function restThemes(row) {
  return ((row && row.tdxThemes) || []).slice(THEME_SHOW)
}

/** 一条题材的悬浮文案：简称(全称) · 今日涨停 N 家 · 板块指数 880xxx。 */
function themeTip(t) {
  if (!t) return ''
  const head = t.fullName && t.fullName !== t.name ? t.name + '（' + t.fullName + '）' : t.name
  const parts = [head, '今日涨停 ' + (t.ztCount || 0) + ' 家']
  if (t.indexCode) parts.push('板块指数 ' + t.indexCode)
  return parts.join(' · ')
}

function restTip(row) {
  return restThemes(row).map(themeTip).join('\n')
}

/** 命中节点追踪的行加左侧红条——「标记不够明显」最直接的解法是给它一条能扫到的色。 */
function rowClass({ row }) {
  return row && row.nodeTags && row.nodeTags.length ? 'row-node' : ''
}

const totalPosition = computed(() => {
  const sum = candidates.value.reduce((a, c) => a + (Number(c.suggestPosition) || 0), 0)
  return (sum * 100).toFixed(1)
})

/**
 * 复盘池那四列的取数口：验证行按 code 对齐候选行。
 *
 * <p>注意这里的 {@code row} 是<b>上一候选日</b>的行，不是页面当前选的那一天——
 * 候选池只朝前看（明天买什么），验证结果只可能来自更早的那一批。
 */
const rvT1 = computed(() => (reviewPool.value && reviewPool.value.t1) || [])

function t1Of(row) {
  return rvT1.value.find((t) => t.code === row.code)
}

/** 可执行收益 = close(T+1)/open(T+1) − 1，由次日涨幅与跳空推出来，不回上游取价。 */
function bPct(row) {
  const t = t1Of(row)
  if (!t || t.t1ChangePct == null || t.gapPct == null) return null
  const base = 1 + Number(t.gapPct) / 100
  if (!base) return null
  return ((1 + Number(t.t1ChangePct) / 100) / base - 1) * 100
}

function pct(v) {
  if (v == null) return '—'
  const n = Number(v)
  return (n > 0 ? '+' : '') + n.toFixed(2) + '%'
}

function pctOr(v) {
  return v == null ? '—' : pct(v)
}

function posText(v) {
  if (v == null) return '—'
  return (Number(v) * 100).toFixed(2) + '%'
}

/**
 * 封单强度 = 封单额 ÷ 成交额，单位 %。这是候选池的排序依据（<b>降序</b>）：
 * 在本策略真实的买点（T 日涨停板）上，它是唯一跨档单调的正向因子——
 * 实测五档打板收益 +1.71 / +3.55 / +4.37 / +5.40 / +7.56 %、胜率 53% → 87%。
 * 它同时是「排不排得到队」的指示：≥150% 的样本 97.5% 在 T 日开盘即封。
 */
function sealRatio(row) {
  if (!row || !row.filterDetailJson) return null
  try {
    const r = JSON.parse(row.filterDetailJson).seal_ratio
    return r == null ? null : Number(r) * 100
  } catch (e) {
    return null
  }
}

/**
 * 「封单强度」是从 filterDetailJson 里 parse 出来的，没有能直接交给表格的 prop，
 * 所以排序给它一个比较函数。缺值按 -1 垫底（比值恒 ≥0），降序时落在最后，与服务端一致。
 */
function compareSeal(a, b) {
  const x = sealRatio(a)
  const y = sealRatio(b)
  return (x == null ? -1 : x) - (y == null ? -1 : y)
}

/**
 * 「需排队」标记：封单 ≥150% 的样本实测 97.5% 在 T 日开盘即封，
 * 盘中挂单基本排不到，只能集合竞价挂涨停价。这只影响「买不买得到」，不影响排序。
 */
function needQueue(row) {
  const r = sealRatio(row)
  return r != null && r >= 150
}

/** 追溯明细 filter_detail_json，解析一次给多处用；坏 JSON 一律当没有。 */
function fdOf(row) {
  if (!row || !row.filterDetailJson) return null
  try {
    return JSON.parse(row.filterDetailJson)
  } catch (e) {
    return null
  }
}

/**
 * 得分明细。后端把四项的分量写进 filterDetailJson.score_breakdown（只展示、不参与排序），
 * 前端一律<b>不重算</b>——重算一旦与引擎的公式漂移，页面上的数就成了第二份真相，且查不出来。
 * 老数据没有这一段（明细功能是后加的）：取不到就只显示总分，重跑当日补齐，不猜。
 */
function bdOf(row) {
  const d = fdOf(row)
  return d ? d.score_breakdown || null : null
}

/**
 * 「建议仓位」格的悬浮：只报这一行乘了哪个温度系数，不复述公式（公式在得分表头那份里）。
 *
 * <p>仓位为空时必须说清是「当日没有温度记录」，否则看起来像算出了 0——PRD §13 要的
 * 正是这两者分开：置空表示「不知道」，0 表示「别买」。
 *
 * <p>本次改动之前落库的行没有 temperature 这两个键，那就什么都不显示，不拿旧数据编解释。
 */
function posTip(row) {
  const d = fdOf(row)
  const t = d ? d.temperature : null
  const s = d ? d.temperature_scale : null
  if (row.suggestPosition == null) {
    return t == null && s == null ? '' : '当日无情绪温度记录，仓位置空（不按 0 处理）'
  }
  if (t == null || s == null) return ''
  // 温度是结果，它映射到的仓位系数是规则 → 后半段只给看规则的人
  const head = '当日温度 ' + Number(t).toFixed(1) + '°'
  return canSeeRules() ? head + ' → 仓位系数 ' + Number(s).toFixed(2) : head
}

/** 四项的名称与色。与「得分构成」悬浮里从左到右的顺序一致：高度 → 身位 → 节点 → 早封。 */
const TERM_NAME = { board: '全场高度', position: '身位板', node: '节点', timing: '早封板', risk: '风险' }
const TERM_COLOR = { board: '#fbbf24', position: '#38bdf8', node: '#f87171', timing: '#a78bfa', risk: '#34d399' }

function termName(key) {
  return TERM_NAME[key] || key
}

/**
 * 「得分」格里那条迷你堆叠条的切分：条的总长恒等于<b>满分</b>，
 * 实心段＝实际拿到的加分（按项分色），右端的<b>斜纹段</b>＝被风险扣掉的那截。
 * 所以「实心＋斜纹」的长度就是扣前得分占满分的比例，扣了多少一眼看得到。
 */
function segsOf(row) {
  const b = bdOf(row)
  if (!b) return []
  const ceiling = Number(b.ceiling) || 1
  const segs = []
  for (const t of b.terms || []) {
    if (t.key === 'risk') continue
    const v = Number(t.value) || 0
    if (v <= 0) continue
    segs.push({ color: TERM_COLOR[t.key] || '#8899a6', width: (v / ceiling * 100).toFixed(2) + '%' })
  }
  const risk = (b.terms || []).find((t) => t.key === 'risk')
  const pen = risk ? Math.abs(Number(risk.value) || 0) : 0
  if (pen > 0) {
    segs.push({ pen: true, width: (pen / ceiling * 100).toFixed(2) + '%' })
  }
  return segs
}

/**
 * 每项「原始值」那一句——回答「这项为什么没拿到分」。
 * 文案在这一层拼，后端只给数与原始值（节点类型、首封时间、连板数）。
 */
function rawText(t) {
  if (!t) return ''
  const raw = Number(t.raw) || 0
  if (t.key === 'board') {
    return (t.board || 0) + '板 ÷ 当日最高 ' + (t.max_board || 0) + '板 = ' + fmt2(raw)
  }
  if (t.key === 'position') {
    return raw ? '题材内最高板（是）' : '同题材有更高板（否）'
  }
  if (t.key === 'node') {
    const TYPE_TEXT = { START: '启动 1.0', SWITCH: '切换 0.8', DIVERGE: '分歧 0.6' }
    if (raw <= 0) return '这段窗口里没有它（不是节点票）'
    if (t.node_type == null) return '节点票 · 未录类型，按启动 1.0 计'
    return '节点类型 ' + (TYPE_TEXT[t.node_type] || t.node_type) + ' → ' + fmt2(raw)
  }
  if (t.key === 'timing') {
    return (raw ? '10:00 前首封（' : '10:00 后首封（') + sealClock(t.first_seal_time) + '）'
  }
  if (t.key === 'risk') {
    return t.risk_flag
      ? '命中 ' + riskText(t.risk_flag) + '，扣分系数 ' + fmt2(t.raw)
      : '无'
  }
  return String(t.raw)
}

/** first_seal_time 是 5 位/6 位混存（94536 / 104156），一律先补零再切。 */
function sealClock(v) {
  if (v == null || v === '') return '—'
  const s = String(v).padStart(6, '0')
  return s.slice(0, 2) + ':' + s.slice(2, 4)
}

function fmt2(v) {
  return v == null ? '—' : Number(v).toFixed(2)
}

/**
 * 百分制。库里的得分是 0~1 的原始分（满分＝四项正权重之和），显示一律 ×100。
 * 保留 1 位小数、整数不带尾零，所以权重 0.50 显示成 50、0.125 显示成 12.5。
 *
 * <p>换算只发生在这一层：排序（prop="score"）、建议仓位（得分 ÷ 当日最高分 × 温度系数）、
 * 堆叠条（分量 ÷ 满分）走的都还是原始分——它们要么是比值、要么单调，换不换标度结果一样。
 */
function pt(v) {
  if (v == null) return '—'
  return String(Math.round(Number(v) * 100 * 10) / 10)
}

function signed(v) {
  const n = Number(v) || 0
  return (n > 0 ? '+' : '') + pt(n)
}

/** 扣分项才上色（绿＝负向）；加分用常色，避免和「涨红」的行情色撞语义。 */
function termCls(v) {
  return v == null ? '' : (Number(v) < 0 ? 'down' : '')
}

/** 中国市场惯例：涨红跌绿。 */
function cls(v) {
  if (v == null) return ''
  const n = Number(v)
  if (n > 0) return 'up'
  if (n < 0) return 'down'
  return ''
}

function riskText(flag) {
  if (flag === 'HIGH_CONTROL') return '高控庄票'
  if (flag === 'YIZI_THIN') return '一字缩量'
  if (flag === 'HIGH_TURNOVER') return '过度换手'
  if (flag === 'DRAGON_DEAD') return '龙头断板'
  return flag
}

/**
 * 风险分档：高控庄票与一字断魂刀同属最高档（红底），一字缩量 / 过度换手 低一档（琥珀）。
 *
 * <p>这一档不只是颜色——引擎里 WaveRiderEngine.HIGH_CONTROL_PENALTY = 2，
 * 高控庄票的扣分系数是普通风险项的两倍；建议仓位则不分档，一律折半。
 * 改这里的分档必须同步改引擎，否则颜色和扣分就各说一套。
 */
const RISK_TOP = ['HIGH_CONTROL']

function riskTop(flag) {
  return RISK_TOP.includes(flag)
}

function riskType(flag) {
  return riskTop(flag) ? 'danger' : 'warning'
}

function riskTip(flag) {
  // 「按两倍扣分，建议仓位折半」是规则；标签的红/琥珀分档由 riskType 决定，照旧给所有人
  if (!canSeeRules()) return ''
  return riskTop(flag)
    ? '最高风险档（与一字断魂刀同级）：按两倍扣分，建议仓位折半'
    : '风险项：建议仓位折半'
}

/**
 * 「得分怎么算」的文案。权重一律取当前策略的生效配置：
 * 他在配置页改了 score_weights，这里的数字必须跟着动，不能写成死文字。
 */
const SCORE_TERMS = [
  { key: 'board', name: '全场高度', desc: '连板数 ÷ 当日入选候选的最高板（所以是相对高度，跨日不可比）' },
  { key: 'position', name: '身位板', desc: '是否所属题材内的最高板，并列最高都算；题材取东财行业板块，不是「题材」列那些概念标签' },
  { key: 'node', name: '节点', desc: '' },
  { key: 'timing', name: '时间', desc: '是否 10:00 前首封' }
]

/** 节点那一项的判据。窗口是配置项，跟着他改走，不写死。 */
function nodeTermDesc(c) {
  const n = c.node_scan_window
  return '是节点票本人：D0 落在最近 ' + (n == null ? '—' : n)
    + ' 个有明细交易日内、且该节点未失效。一条命中即给满这一项；'
    + '没录节点类型的节点按 1.0 计（PRD 的启动1.0／切换0.8／分歧0.6 现在还没数据可分）。'
    + '注意「节点票」标是身份、不限日期，所以可能只显示标不加分'
}

const scoreRule = computed(() => {
  const c = cfg.value || {}
  const w = c.score_weights || {}
  return {
    terms: SCORE_TERMS.map((t) => ({
      ...t,
      weight: pt(w[t.key]),
      desc: t.key === 'node' ? nodeTermDesc(c) : t.desc
    })),
    risk: pt(w.risk),
    minAmount: c.filter_min_amount == null ? '—' : Number(c.filter_min_amount).toFixed(1),
    // 满分只加正项。节点项现在是活的：命中节点票本人就给满 W_node。
    ceiling: pt((Number(w.board) || 0) + (Number(w.position) || 0)
      + (Number(w.node) || 0) + (Number(w.timing) || 0)),
    maxPos: c.max_position_per_stock == null ? '—'
      : (Number(c.max_position_per_stock) * 100).toFixed(0) + '%'
  }
})

/**
 * 温度档位的文案，形如「≥70→1、≥60→0.8、≥55→0.6、其余→0.5」。
 *
 * <p>档位一律取当前策略的生效配置，不写死——PRD 给的那四档只是<b>默认值</b>，是可改的。
 * 键按<b>数值</b>降序排，不依赖 JSON 里的书写顺序（与服务端 {@code temperatureScale} 同一口径）。
 *
 * <p>最低那档写成「其余」而不是「≥0」：引擎在温度低于最小下界时退回的就是这一档，
 * 所以「其余」才是它的真实含义，也顺带说明温度再低也不做 0。
 */
const tempRule = computed(() => {
  const raw = (cfg.value || {}).position_scale_by_temperature
  if (!raw) return '—'
  const keys = Object.keys(raw)
    .filter((k) => raw[k] != null && !Number.isNaN(Number(k)))
    .sort((a, b) => Number(b) - Number(a))
  if (!keys.length) return '—'
  return keys
    .map((k, i) => (i === keys.length - 1 ? '其余→' : '≥' + Number(k) + '→') + raw[k])
    .join('、')
})

async function loadStrategies() {
  try {
    const res = await waveriderApi.strategies()
    strategies.value = (res && res.data) || []
    if (!strategyId.value && strategies.value.length) {
      strategyId.value = strategies.value[0].id
    }
  } catch (e) {
    strategies.value = []
  }
}

/**
 * 配置只喂给「得分」列的说明悬浮，拉不到就把 tooltip 空着，绝不该拦住候选表出来。
 *
 * <p>后端那道 {@code requireSuperAdmin} 之后，非超管发这个请求会换回一条业务异常；
 * try/catch 吞得掉异常，吞不掉 api/index.js 拦截器弹的那条红。所以直接不发——
 * 顺带省一次往返，也不必去 api/modules.js 加 skipErrorToast。
 */
async function loadConfig() {
  if (!strategyId.value || !canSeeRules()) {
    cfg.value = null
    return
  }
  try {
    const res = await waveriderApi.strategyDetail(strategyId.value)
    cfg.value = ((res && res.data) || {}).currentConfig || null
  } catch (e) {
    cfg.value = null
  }
}

async function loadCandidates() {
  if (!strategyId.value) return
  try {
    const res = await waveriderApi.candidates(strategyId.value, date.value)
    const d = (res && res.data) || {}
    candidates.value = d.candidates || []
    reviewPool.value = d.reviewPool || null
    emptyReason.value = d.emptyReason || ''
    funnel.value = toFunnel(d.funnel)
    date.value = d.tradeDate || date.value
    warnText.value = d.runWarning ? '本次运行告警：' + d.runWarning : ''
    if (d.runStatus) {
      runMeta.value = { date: d.tradeDate, status: d.runStatus, cost: null }
    }
  } catch (e) {
    candidates.value = []
    // 一起清掉：留着上一批的验证结果、候选池却是空的，看起来像真数据而不是加载失败
    reviewPool.value = null
  }
}

async function loadReview() {
  if (!strategyId.value) return
  const to = date.value || new Date().toISOString().slice(0, 10)
  const from = shiftDays(to, -30)
  try {
    const res = await waveriderApi.review(strategyId.value, from, to)
    review.value = (res && res.data) || null
  } catch (e) {
    review.value = null
  }
}

function toFunnel(obj) {
  if (!obj) return []
  return Object.keys(obj).map((k) => ({ key: k, value: obj[k] }))
}

function shiftDays(iso, days) {
  const d = new Date(iso + 'T00:00:00')
  d.setDate(d.getDate() + days)
  return d.toISOString().slice(0, 10)
}

async function loadAll() {
  if (!strategyId.value) return
  // loadReview 排在 loadCandidates 之后是有意为之：候选接口会把 date 归一到本次实际运行日，
  // 回顾那 30 天窗口要跟它同源。config 只喂 tooltip 说明，与两者无关，并发拉。
  await Promise.all([loadCandidates(), loadConfig()])
  await loadReview()
}

async function runNow() {
  if (!strategyId.value) {
    ElMessage.warning('先选一个策略')
    return
  }
  running.value = true
  try {
    const res = await waveriderApi.run({
      strategyId: strategyId.value,
      tradeDate: date.value || null,
      dryRun: false
    })
    const d = (res && res.data) || {}
    runMeta.value = { date: d.tradeDate, status: d.status, cost: null }
    ElMessage.success('运行完成：产出 ' + (d.candidateCount || 0) + ' 只候选'
      + (d.t1Backfill === 'scheduled' ? '；T+1 表现后台补写中，稍后点刷新可见' : ''))
    await loadAll()
  } finally {
    running.value = false
  }
}

async function doExport(format) {
  if (!strategyId.value) return
  const res = await waveriderApi.exportCandidates(strategyId.value, date.value, format)
  const d = (res && res.data) || {}
  const blob = new Blob([d.content || ''], { type: 'text/plain;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = d.filename || ('waverider.' + format)
  a.click()
  URL.revokeObjectURL(url)
}

onMounted(async () => {
  loadTradingDays() // 只为日期面板的两种标识；不阻塞本页取数
  await loadStrategies()
  if (strategyId.value) {
    await loadAll()
  }
})
</script>

<style scoped>
.waverider {
  color: #cbd5e0;
}
.page-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  margin-bottom: 16px;
}
.page-head h2 {
  margin: 0 0 6px;
  color: #e1e8ed;
  font-size: 20px;
}
.sub {
  margin: 0;
  color: #8899a6;
  font-size: 13px;
  line-height: 1.6;
}
.sub b {
  color: #fbbf24;
}
.toolbar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  background: #1a2332;
  border: 1px solid #2d3748;
  border-radius: 8px;
  padding: 12px 16px;
  margin-bottom: 14px;
}
.toolbar .lab {
  color: #8899a6;
  font-size: 12.5px;
}
.run-meta {
  margin-left: auto;
  color: #6b7c8c;
  font-size: 12.5px;
}
.blk {
  background: #1a2332;
  border: 1px solid #2d3748;
  margin-bottom: 14px;
}

/* 单元格左右内边距 8px → 6px：每列省 4px，两张表一起算比逐列抠宽度有效得多。
   选择器写到三层（.tbl + .el-table + .cell）是为了在权重上稳压 Element 的
   `.el-table--small .cell{padding:0 8px}`（两层）——同权重时胜负取决于样式注入顺序，
   那种赢法不稳。只作用于本页这两张表，不动全站表格观感。 */
.tbl :deep(.el-table .cell) {
  padding: 0 6px;
}
.blk-head {
  display: flex;
  justify-content: space-between;
  align-items: baseline;
}
.blk-sub {
  color: #8899a6;
  font-size: 12.5px;
  font-weight: 400;
}
.empty {
  padding: 24px;
  text-align: center;
  color: #6b7c8c;
  font-size: 13px;
}
.num {
  font-variant-numeric: tabular-nums;
}
.up {
  color: #f87171;
}
.down {
  color: #34d399;
}
.mut {
  color: #6b7c8c;
}

/* 命中节点追踪的行左侧色条。用 box-shadow 内描边而不是 border-left：
   它不参与表格自身的边框合并，也不会把行高顶开。 */
.waverider :deep(.el-table__row.row-node > td:first-child) {
  box-shadow: inset 3px 0 0 #f87171;
}
/* 名称格 = 股票名 + 节点标签；题材格 = 通达信题材标签。
   都允许换行：窄屏下一行塞不下宁可折行，也不要横向撑破表格。 */
.nm {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 3px 6px;
}
.nm-text {
  color: #e1e8ed;
  font-weight: 600;
  cursor: pointer;
  border-bottom: 1px dashed rgba(136, 153, 166, 0.45);
}
.nm-tags,
.thm {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 3px;
}
.more {
  color: #8899a6;
  font-size: 11.5px;
  cursor: help;
}

/* 题材标签是 effect="plain"，plain 的底色落在 Element 的浅色兜底上，
   深色行里就是一颗白药丸。直接改写标签自身的语义变量，比跟 Element 的选择器比权重稳；
   多套一层容器选择器，是为了在权重上稳压 .el-tag--plain.el-tag--primary（同理见文件末尾的 .qtag）。 */
.waverider .thm .tag-theme {
  --el-tag-bg-color: rgba(56, 189, 248, 0.1);
  --el-tag-border-color: rgba(56, 189, 248, 0.34);
  --el-tag-text-color: #7dd3fc;
}
.qtag {
  margin-left: 5px;
}
/* 「警示」格可能同时挂预警与风险两个标签：窄列里换行排，别横向撑破表格。 */
.alerts {
  display: inline-flex;
  flex-wrap: wrap;
  gap: 3px;
}
.board {
  display: inline-block;
  min-width: 22px;
  padding: 1px 6px;
  border-radius: 4px;
  background: rgba(251, 191, 36, 0.14);
  color: #fbbf24;
  font-weight: 600;
  text-align: center;
}
.pos {
  color: #fbbf24;
}
.funnel {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}
.funnel-step {
  display: flex;
  align-items: center;
  gap: 6px;
  background: #16202e;
  border: 1px solid #2d3748;
  border-radius: 6px;
  padding: 6px 10px;
}
.f-lab {
  color: #8899a6;
  font-size: 12.5px;
}
.f-val {
  color: #e1e8ed;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}
.f-arrow {
  color: #4a5568;
}
.kpis {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(170px, 1fr));
  gap: 10px;
  margin-bottom: 14px;
}
.kpi {
  background: #16202e;
  border: 1px solid #2d3748;
  border-radius: 8px;
  padding: 12px 14px;
}
.k-lab {
  color: #8899a6;
  font-size: 12.5px;
  margin-bottom: 6px;
}
.k-val {
  color: #e1e8ed;
  font-size: 19px;
  font-weight: 700;
  font-variant-numeric: tabular-nums;
}
.k-fn {
  margin-top: 4px;
  color: #6b7c8c;
  font-size: 11.5px;
  line-height: 1.4;
}
.bk {
  width: 100%;
  border-collapse: collapse;
  font-size: 12.5px;
}
.bk th,
.bk td {
  border-bottom: 1px solid #2d3748;
  padding: 7px 10px;
  text-align: left;
}
.bk th {
  color: #8899a6;
  font-weight: 500;
  background: #16202e;
}
.bk td {
  color: #cbd5e0;
}
.bk td.num {
  text-align: right;
}
.bk2 {
  margin-top: 18px;
}
.fn {
  margin: 10px 0 0;
  color: #6b7c8c;
  font-size: 12px;
  line-height: 1.6;
}
.fn code {
  color: #fbbf24;
  background: rgba(251, 191, 36, 0.1);
  padding: 1px 4px;
  border-radius: 3px;
}
.disclaimer {
  margin: 6px 0 0;
  color: #6b7c8c;
  font-size: 12px;
  line-height: 1.7;
}
.disclaimer b {
  color: #8899a6;
}
.mb12 {
  margin-bottom: 12px;
}

/* ===== 得分格：总分 + 迷你堆叠条 =====
   条宽固定 52px、总长恒等于满分，所以不同行之间可以直接比「填了几成」；
   列宽因此只从 86 加到 112，不用为了塞明细把表格撑开。 */
.sc {
  display: inline-flex;
  align-items: center;
  justify-content: flex-end;
  gap: 7px;
  cursor: help;
}
.sc-val {
  color: #e1e8ed;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}
.sc-val.sc-empty {
  color: #6b7c8c;
  font-weight: 400;
}
.sc-bar {
  display: inline-flex;
  flex: none;
  width: 52px;
  height: 7px;
  border-radius: 3px;
  overflow: hidden;
  background: #0f1720;
  border: 1px solid #3a4d63;
}
/* 老行没有明细：给个空槽而不是空白，否则「没数据」和「得 0 分」长得一样 */
.sc-bar-none {
  border-style: dashed;
  border-color: #2d3748;
}
.sc-bar i {
  display: block;
  height: 100%;
}
/* 风险扣分：斜纹，跟加分的实心段区分开——分数高不等于没扣分 */
.sc-bar i.pen {
  background: repeating-linear-gradient(45deg, #34d399, #34d399 2px, #0f1720 2px, #0f1720 4px);
}

/* 得分明细面板：每行「权重 × 原始值 = 得分」 */
.sr-row {
  display: grid;
  grid-template-columns: 46px 1fr 46px;
  gap: 6px;
  align-items: baseline;
  margin-bottom: 5px;
}
.sr-v {
  color: #e1e8ed;
  text-align: right;
  font-variant-numeric: tabular-nums;
}
.sr-foot {
  margin-top: 7px;
  padding-top: 7px;
  border-top: 1px solid #3a4d63;
  color: #8899a6;
  font-size: 11.5px;
}
.sr-foot b {
  color: #fbbf24;
  font-variant-numeric: tabular-nums;
}
.sr-note-top {
  margin: 0 0 7px;
  padding: 0;
  border: 0;
}

/* 表头「得分」的说明悬浮。
   el-tooltip 的 popper 会传送到 body，宽度不受这一列 104px 的约束，
   所以换行必须靠 .sr 自己的定宽来定，不能让内容去撑列宽。
   作用域样式仍然生效：slot 里的节点带着本组件的 data-v 属性。 */
.th-score {
  display: inline-flex;
  align-items: center;
  white-space: nowrap;
}
.rule-mark {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 16px;
  height: 16px;
  margin-left: 6px;
  border-radius: 50%;
  background: #22303f;
  border: 1px solid #3a4d63;
  color: #9fb2c6;
  font-size: 11px;
  font-weight: 700;
  line-height: 1;
  cursor: help;
  vertical-align: middle;
  transition: color 0.18s, border-color 0.18s, background 0.18s;
}
.rule-mark:hover {
  color: #ffd166;
  border-color: #ffd166;
  background: #2b3d52;
}
.sr {
  width: 380px;
  line-height: 1.6;
  text-align: left;
}
.sr-title {
  display: block;
  color: #e1e8ed;
  font-size: 12.5px;
  margin-bottom: 7px;
}
/* 权重那一列固定宽度，四条公式项的说明文字才能左对齐成一栏。 */
.sr-term {
  display: grid;
  grid-template-columns: 46px 1fr;
  gap: 6px;
  margin-bottom: 5px;
}
.sr-w {
  color: #fbbf24;
  font-variant-numeric: tabular-nums;
  text-align: right;
}
.sr-body {
  display: block;
}
.sr-n {
  color: #cbd5e0;
}
.sr-d {
  display: block;
  color: #8899a6;
  font-size: 11.5px;
}
.sr-note {
  margin-top: 7px;
  padding-top: 7px;
  border-top: 1px solid #3a4d63;
  color: #8899a6;
  font-size: 11.5px;
}

/* ===== 本页独有的几处 Element 浅色兜底 =====
   这几个节点取的是 Element「浅色主题专用」的兜底变量（--el-fill-color-blank / --el-color-*-light-9），
   App.vue 的表格变量块管不到；也正因为它们只在本页出现在深色底上，才只在本页压。
   不动全站：改全站等于所有页面的输入框、告警条一起换观感，该单独决策。 */

/* 运行告警条：is-light 的底色取 --el-alert-bg-color（信息档 #f4f4f5、警告档 #fdf6ec），
   深色底上就是一整条亮带。换成暗底 + 同色系描边，语义色（图标/文字）保留。 */
.waverider :deep(.el-alert.is-light) {
  border: 1px solid #2d3748;
  background-color: #16202e;
}
.waverider :deep(.el-alert--warning.is-light) {
  border-color: rgba(251, 191, 36, .38);
  background-color: rgba(251, 191, 36, .10);
}
.waverider :deep(.el-alert.is-light .el-alert__title) {
  color: #cbd5e0;
}
.waverider :deep(.el-alert--warning.is-light .el-alert__title) {
  color: #fbbf24;
}
.waverider :deep(.el-alert__icon) {
  color: inherit;
}

/* 「排队」标记是 effect="plain" 的 el-tag，plain 的底色落在 --el-fill-color-blank（#fff），
   深色行里就是一颗纯白药丸。直接改写标签自身的语义变量，
   比跟 Element 的选择器比权重稳（作用域属性让它天然高一级）。 */
.waverider .qtag {
  --el-tag-bg-color: rgba(251, 191, 36, .12);
  --el-tag-border-color: rgba(251, 191, 36, .45);
  --el-tag-text-color: #fbbf24;
}

/* ===== 手机档：候选池 / 复盘池的卡片流 =====
   卡片本体（.m-cards / .m-card / .mc-*）已上收到 App.vue 全局，和 D4、D10 共用一份长相；
   这里只留本页窄屏特有的那几处摆位。桌面 1280/1440 的两表前三列对齐方案一行未动。 */

/* 断点必须与 utils/narrowScreen.js 的 NARROW_MAX_PX 同数：模板分叉读那边、
   这些样式读这里，两个数不一样就会出现「卡片视图配桌面内边距」的半套状态。 */
@media (max-width: 768px) {
  .page-head {
    flex-wrap: wrap;
    gap: 8px;
  }
  .page-head h2 {
    font-size: 18px;
  }
  .toolbar {
    padding: 10px 12px;
    gap: 8px;
  }
  /* 工具条上那两个控件写死了 200/170px，加上两个 .lab 一行就是 430px——
     手机上靠 flex-wrap 折成三行太碎，让它们各自占满一行、标签与控件同一行。 */
  .toolbar .lab {
    flex: 0 0 auto;
  }
  .run-meta {
    flex: 1 1 100%;
    margin-left: 0;
  }
  /* 卡片内边距 20 → 12：390 屏上左右各省 8px，正文从 324 变 340。
     改 Element 的 --el-card-padding 而不是硬覆盖 .el-card__body 的 padding，
     权重稳（作用域属性天然高一级），也不会打到别处的 el-card。 */
  .blk {
    --el-card-padding: 12px;
  }
  /* 页脚那两段 .fn 是整块口径说明（两个收益公式、标签图例、D0 挂标规则、警示判据、
     仓位公式……），已经归 $canRule 管，在 390 屏上要占三四屏。手机档只读结论，
     这些留给桌面——不是删掉，窄屏不渲染而已。 */
  .fn {
    display: none;
  }
}
</style>
