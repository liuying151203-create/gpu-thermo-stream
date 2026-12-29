# ThermoStream 压测与验收脚本

所有演示/故障注入/并发校验均通过正式业务接口执行，前台运维 UI 不再保留任何演示按钮。

## 前置步骤
```powershell
# 1. 启动 PostgreSQL + Kafka
docker compose up -d

# 2. 启动 Spring Boot 后端（端口 8090）
mvn -o -s settings-aliyun.xml -f backend/pom.xml spring-boot:run

# 3. 注册 12 台测试 GPU 服务器（自动合并保存 Token 至 .bench_devices.json，已被 .gitignore 忽略）
python scripts/benchmarks/register_devices.py 12
```

## 脚本清单
| 脚本 | 用途 |
| --- | --- |
| `common.py` | 共享 Cookie/CSRF 会话客户端、`.bench_devices.json` 原子读写、Kafka 排空轮询与 PG 查询器（`psycopg`/`psycopg2` 或 `docker exec psql`） |
| `register_devices.py [N] [--rotate-existing]` | 调用正式 `POST /api/v1/devices` 注册 `N` 台服务器，并在设备已存在时保留既有 `.bench_devices.json` Token |
| `steady_load.py [sec] [interval] [--wait-drain] [--run-id ID]` | 按实际 `gpuCount` 持续上报真实遥测，输出 `p50/p99`，可选 `--wait-drain` 校验 `collectionStatus == "OK"` 且 `kafka.lag == 0` |
| `thermal_ramp.py [deviceIdx]` | 单卡 `62°C → 90.5°C → 72°C` 升温回放，通过 `/api/v1/alarms` 断言 `THERMAL_SLOPE`、关联 `HIGH_TEMPERATURE`、`leadTimeSec > 0` 与 `AUTO_RECOVERY` |
| `duplicate_and_ooo.py` | 每次运行生成唯一 `bootId`，断言 5× 重复 `messageId` 去重、`outOfOrderCount+1`、`/telemetry/latest` 不被 `-30s` 覆盖及 PG 仅落库 1 行 |
| `concurrent_claim.py [N]` | 使用 `threading.Barrier` 并发抢占未认领告警，断言严格 `1x 200` + `19x 409`、`actionVersion + 1` 且 `CLAIMED == 1` |
| `verify_all.py` | Gate 1 综合对账：消息/GPU 点零丢数校验、25s 稳态非空斜率与 0 误报校验、`>= 3` 活跃告警 CTE 功耗聚合校验、`/pipeline/status` `avg < 20ms`（`p99 < 50ms`）及 CSV 全量导出与公式注入中和校验 |

## 实测验收运行命令与结果（12 台服务器 / 96 GPU，本地 PG 16 + Kafka 3.9 KRaft）

### 自动化单测与构建
- 后端：`mvn -o -s settings-aliyun.xml -f backend/pom.xml test` → **33/33 passed**（6 个 JUnit 5 测试套件：`TelemetryOrderingPolicyTest`、`ThermalSlopeCalculatorTest`、`TelemetryStreamProcessorTest`、`AlarmControllerTest`、`SecurityContractTest`、`DeviceAndRackSqlTest`）
- 前端（在 `frontend/` 目录）：`npx vitest run` → **3 files, 23 tests passed**；`npm run build` → `tsc -b && vite build` Exit 0，首屏静态 JS **~54.1 KB gzip**（基线单包 **422.57 KB gzip**；`echarts` 与 `zrender` 按需懒加载）

### 实时压测与全链路校验结果
```powershell
python scripts/benchmarks/steady_load.py 2 0.2 --wait-drain
python scripts/benchmarks/steady_load.py 10 0.1 --wait-drain
python scripts/benchmarks/steady_load.py 25 0.1 --wait-drain
python scripts/benchmarks/steady_load.py 5 0.02 --wait-drain
python scripts/benchmarks/duplicate_and_ooo.py
python scripts/benchmarks/thermal_ramp.py 0
python scripts/benchmarks/concurrent_claim.py 20
python scripts/benchmarks/verify_all.py
```

| 场景 | 优化前基线（8 台 / 64 GPU） | Pre-M5（12 台 / 96 GPU，单消费者） | 最终实测（12 台 / 96 GPU，R1–R4 验证后） |
| --- | --- | --- | --- |
| `steady_load.py 2 0.2 --wait-drain` | — | — | `ok=120, err=0, achievedHzPerDevice=5.00Hz, p50=42.5ms, p99=469.9ms, drain=0.28s` |
| `steady_load.py 10 0.1 --wait-drain` | `ok=784, err=0, p50=9.9ms, p99=190.7ms`, **25 条误报** | — | `ok=1200, err=0, 9,600 dp, achievedHzPerDevice=10.00Hz, p50=20.5ms, p99=71.5ms, drain=1.06s`, `0` 误报 |
| `steady_load.py 25 0.1 --wait-drain` | 未测 | — | `ok=3000, err=0, 24,000 dp, achievedHzPerDevice=10.00Hz, p50=19.9ms, p99=98.2ms, drain=0.86s, span=24.9s, slope_pts=9536/24000, false_slope_alarms=0` |
| `steady_load.py 5 0.02 --wait-drain` | `ok=1816, err=0, p50=8.5ms, p99=28.1ms`, 2s 后 `lag=876`, `created=110` | `1,488 msgs / 11,904 pts`, `p50=16.0ms, p99=51.6ms`, 排空 **`22.38s`** | `ok=2579, err=0, 20,632 dp, achievedHzPerDevice=42.91Hz, p50=18.9ms, p99=59.2ms`, **`drain=1.05s` (`<= 5.0s PASS`)** |
| `duplicate_and_ooo.py` | 仅内存 256-ID 去重 | — | `dedupDropped+=4, outOfOrder+=1, latest=68.5°C, pg_rows=1` |
| `thermal_ramp.py 0` | 2 点即时斜率 | — | `THERMAL_SLOPE` 关联 `HIGH_TEMPERATURE`，真实 **`leadTimeSec=15s`**，双方均 `AUTO_RECOVERY` |
| `concurrent_claim.py 20` | 无 Barrier | — | 隔离测试告警：**`1x 200 + 19x 409`**, `actionVersion=0->1`, `CLAIMED=1` |
| `verify_all.py` | 未对账 / 47.2ms / 100 行截断 | — | PG 对账 `2579/2579` msgs & `20632/20632` pts；`>= 3` 告警 CTE `activeAlarmCount=3, device=2720W, rack=8952W`；`/pipeline/status` **`avg=18.82ms, p99=31.60ms`**；CSV 导出 **`263/263`** 行 |
