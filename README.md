# ThermoStream · 智算中心 GPU 服务器监控与告警平台

基于 **React + TypeScript + Spring Boot 3.4 + Apache Kafka 3.9 + PostgreSQL 16 + WebSocket** 构建的独立全栈运维监控平台，覆盖 **机柜 → 服务器 → 物理 GPU 卡** 三级建模、真实遥测接入、30s 滑动窗口温升斜率预警、告警指纹去重与并发认领处置、全量操作审计。

## 核心模块（7 个一级菜单）
1. **监控总览**：实时快照 KPI（与历史趋势时间窗分离）、数据新鲜度状态、KPI 异常下钻、机柜健康矩阵、活跃告警流
2. **机柜管理**：机柜 CRUD、下属设备聚合（GPU 合计功耗与最高卡温，明确区分整柜 PDU 电力）
3. **GPU 设备**：服务器 CRUD、批量启用/停用监控、维护期、三维状态（连接态 / 健康态 / 监控态）；右侧 6 标签抽屉（最新遥测 / 历史曲线 `MIN_MAX_AVG` / 关联告警 / 访问凭据轮换吊销 / 生效规则 / 基本信息）
4. **告警中心**：五级严重度 + 四状态生命周期、指派与转派、单条与批量认领/确认/清除、`action_version` 原子防并发冲突、规则快照、告警前后 5 分钟曲线、真实后端 CSV 导出
5. **告警规则**：`HIGH_TEMPERATURE` / `THERMAL_SLOPE` / `DEVICE_OFFLINE` 三类参数化规则与迟滞带，作用域优先级 `DEVICE > RACK > GLOBAL`
6. **处理链路**：只读实时链路状态（HTTP 接入 → Kafka 分区/Lag → 去重/乱序 → 滑窗计算 → 告警引擎 → PG 微批 → WebSocket → Outbox 通知）
7. **审计日志**：管理员只读审计记录与修改前后 JSON 快照差异

## 本地一键启动
```powershell
# 1. 启动 PostgreSQL 16 (15432) 与 Apache Kafka 3.9 KRaft (19092)
docker compose up -d

# 2. 启动 Spring Boot 后端 (8090，启动时自动执行 Flyway 建表与初始化账号)
mvn -f backend/pom.xml spring-boot:run

# 3. 启动 React 前端 (5173，Vite 已配置 /api 与 /ws 同源代理)
npm --prefix frontend run dev
```

## 默认测试账号
| 账号 | 密码 | 角色 | 权限 |
| --- | --- | --- | --- |
| `admin` | `admin123` | `ADMIN` | 全量管理、规则、凭据、审计日志 |
| `zhang_ops` | `ops123` | `OPERATOR` | 认领、转派、确认、清除、备注 |
| `li_ops` | `ops123` | `OPERATOR` | 认领、转派、确认、清除、备注 |
| `viewer` | `viewer123` | `VIEWER` | 只读查看 |

## 压测与验收脚本
见 [`scripts/benchmarks/README.md`](scripts/benchmarks/README.md)。所有模拟流量、升温回放、重复/乱序消息与 20 路并发认领测试均通过真实接口执行。

## 自动化测试与构建验证
- **后端 JUnit 5**（`mvn -o -s settings-aliyun.xml -f backend/pom.xml test`）：**33/33 passed**（6 个 JUnit 5 测试套件：`TelemetryOrderingPolicyTest`、`ThermalSlopeCalculatorTest`、`TelemetryStreamProcessorTest`、`AlarmControllerTest`、`SecurityContractTest`、`DeviceAndRackSqlTest`；基线为 0 测试），覆盖 `FOR SHARE` rule epoch 校验、窗口重建重算斜率、`P1-03` 短窗口无对齐边界、M5 批去重与保存点隔离、auth cache generation 防并发回写、`device -> alarm` 锁序、CSV 导出全量/公式注入中和与 CSRF/RBAC/Ingest HTTP 400 契约。
- **前端 Vitest & Vite 构建**（`frontend/` 下执行 `npx vitest run` 与 `npm run build`）：**3 个测试文件 / 23 项测试全部通过**，`tsc -b && vite build` 退出码 `0`；`dist/index.html` 首屏静态 JS 由单包 **422.57 KB gzip**（1,314.77 KB raw）降至 **~54.1 KB gzip**（`echarts` 与 `zrender` 按需懒加载）。

## 实测验收指标对比（本地 PostgreSQL 16 + Kafka 3.9 KRaft）
> 基线为 8 台服务器 / 64 GPU（优化前）；最终实测为 12 台服务器 / 96 GPU（R1–R4 全量硬化与独立 Per-Device 并发压测），全部数字均来自真实端到端压测与 `verify_all.py` 对账输出。

| 验收项 | 基线（8 台 / 64 GPU，优化前） | 最终实测（12 台 / 96 GPU，R1–R4 验证后） |
| --- | --- | --- |
| **预热基准**（`steady_load.py 2 0.2 --wait-drain`） | — | `ok=120, err=0, achievedHzPerDevice=5.00Hz, p50=42.5ms, p99=469.9ms, drain=0.28s` |
| **50Hz 突发写入与消费排空**（`steady_load.py 5 0.02 --wait-drain`） | `ok=1816, err=0, p50=8.5ms, p99=28.1ms`；停压 2s 后 `kafka.lag=876`，`alarmEngine.created=110` | `ok=2579, err=0, 20,632 dp`, `achievedHzPerDevice=42.91Hz`, `p50=18.9ms, p99=59.2ms`（Pre-M5 单消费者 12 台 1,488 msgs 排空 **`22.38s`**）；**`kafka.lag=0` 排空耗时 `1.05s`**（`<= 5.0s PASS`） |
| **10Hz 稳态 10s 压测**（`steady_load.py 10 0.1 --wait-drain`） | `ok=784, err=0, p50=9.9ms, p99=190.7ms`；**25 条误报 `THERMAL_SLOPE`** | `ok=1200, err=0, 9,600 dp`, `achievedHzPerDevice=10.00Hz`, `p50=20.5ms, p99=71.5ms`, 排空 **`1.06s`**；**0 条误报** |
| **10Hz 稳态 25s OLS 校验**（`steady_load.py 25 0.1 --wait-drain`） | 无真实 OLS 温升统计 | `ok=3000, err=0, 24,000 dp`, `achievedHzPerDevice=10.00Hz`, `p50=19.9ms, p99=98.2ms`, 排空 **`0.86s`**, `span=24.9s`, **`slope_pts=9536/24000`**, **`false_slope_alarms=0`** |
| **零静默丢数对账**（`verify_all.py`） | 先 ACK 后批刷、内存 256-ID 去重 | PG 对账 `2579/2579` msgs & `20632/20632` pts（`dlqSent=0`，`processed_telemetry_message` 与 `telemetry` 完全对齐） |
| **幂等去重与乱序隔离**（`duplicate_and_ooo.py`） | 仅内存 LRU 去重 | 5× 重复 `messageId` -> `dedupDropped+=4`, `pg_rows=1`；`-30s` 迟到包 -> `outOfOrder+=1`, `latest=68.5°C` |
| **升温斜率提前预警与恢复**（`thermal_ramp.py 0`） | 2 点即时斜率易抖动 | `THERMAL_SLOPE` 关联 `HIGH_TEMPERATURE`，真实 **`leadTimeSec=15s`**，双方均 `AUTO_RECOVERY` |
| **20 路 Barrier 并发认领**（`concurrent_claim.py 20`） | 无 Barrier 同步，复用现有告警 | 隔离新建并清理测试告警，严格 **`1x HTTP 200` + `19x HTTP 409`**，`actionVersion=0->1`，`CLAIMED=1` |
| **链路状态采集耗时**（`GET /api/v1/pipeline/status`） | `47.2ms`（每请求重建 `AdminClient`） | **`avg=18.82ms`**（`p99=31.60ms`，20 次采样，共享缓存 `AdminClient`） |
| **告警 CSV 导出**（`GET /api/v1/alarms/export`） | 静默截断 `100` 行 | 移除 100 行上限，实测导出 **`263/263`** 行并验证公式注入中和 |
| **CTE 功耗聚合准确性** | `telemetry_latest × alarm` 乘法放大 | `>= 3` 活跃告警实测：`activeAlarmCount=3, device=2720W, rack=8952W`，与 PG `SUM(power_w)` 完全一致 |
