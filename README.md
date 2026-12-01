# ScofenEmotion

A 股短线情绪复盘工具。后端使用 Java 8、Spring Boot 2.7、MyBatis-Plus、MySQL、Flyway 和 Quartz，前端使用 Vue 3、Element Plus 和 ECharts。业务行情与评分全平台共享，超管维护复盘和配置，持仓台账按账号隔离。

## 现行业务口径

| 页面 | 用途 |
|---|---|
| D1、D2、D11 | 五维温度、复盘录入、模型配置。五维为大盘、主线、连板、首板、高位生态。评分落库时记录模型版本、时间和分解。旧记录缺分解时显示当前规则预览。超管可通过 /api/records/score-history 查看已留档版本。 |
| D3–D7 | 按交易日读大盘、日内核心、连板、首板和高位数据。收盘三池写入记录批次，数据不全或截断时保留上一批。 |
| D6、D8、D9 | 年线首板、节点、身位和风险评分生成候选。启用价格上限时须有收盘价，默认上限 25 元。策略保留已发布批次，T+1 以交易日历为准并关联候选批次。 |
| D10 | 个人持仓快照、清仓与裁决。跨日清仓在单个事务内提交，编辑使用版本校验防止覆盖另一次保存。 |

D9 的次日涨幅相对信号日收盘，次日盘中涨幅相对次日开盘。两者是行情表现。历史批次可通过 `GET /api/waverider/runs/{id}/snapshot` 查询。自动节点识别与成交模拟仍属于 PRD 设计范围。题材档位影响通过年线筛选后的首板排序。

## 本地启动

先创建 `emotion_dashboard` 数据库。配置 `MYSQL_IP`、`MYSQL_USERNAME`、`MYSQL_PASSWORD` 和至少 32 字节的 `JWT_SECRET`，也可以在 `emotion-server` 目录下使用未跟踪的 `application-local.yml`。从该目录运行后端：

```bash
mvn spring-boot:run
```

空库初始化时可通过 `BOOTSTRAP_ADMIN_USERNAME` 和 `BOOTSTRAP_ADMIN_PASSWORD` 创建首个管理员。已有管理员时启动不会修改其账户。初始化后移除这两个变量。

从 `emotion-web` 目录运行前端：

```bash
npm ci
npm run dev
```

开发页面位于 `http://localhost:5173`，Vite 将 `/api` 代理到 8080。

## 行情与调度

- `GET /api/market/snapshot` 回读已存客观快照。超管用 `POST /api/market/snapshot` 刷新，也可在 D2 使用带进度的复盘拉取。
- `GET /api/shouban/screen/status` 提供逐日年线筛选状态。区分待行情、缺日线、待复权核对、完整结果。
- 本地默认关闭 Quartz 和应用任务装载。生产通过 `prod` profile 显式启用。以下为仓库种子时间，实际排班以 `t_scheduler_job` 为准。

| 时间（北京时间） | 任务 |
|---|---|
| 周一 08:30 | 股票字典同步 |
| 09:26 | 竞价定格 |
| 15:30 | 年线首板及策略选股 |
| 19:00 | 落库收盘三池和客观行情 |
| 19:12 | 分时拉取 |
| 19:30 | 复盘客观评分，补齐已发布候选的空仓位 |
| 20:30 | 候选 T+1 表现回补 |

交易日由休市表与周末规则共同确定。每年按交易所公告更新休市表。

## 验证与发布

- 后端执行 `mvn verify`，前端执行 `npm test` 和 `npm run build`。测试夹具使用合成样例或公开行情，不向仓库加入实际持仓、仓位和账号转储。
- Flyway 空库从 V1 执行。旧库仅在确认其结构已覆盖 V1–V24 时使用 24 基线。已生效迁移的内容和校验值应保留，新增结构通过新版本迁移。
- GitHub Actions 在 MySQL 8 上检查空库、旧库基线和生产调度配置。main 使用通过验证的构建产物发布。生产配置与回滚见 [部署文档](deploy/alinux/README.md)。
