# 压测环境故障注入与对照开关说明

[返回优化文档索引](../README.md)

> **安全边界**：所有故障注入与性能对照开关均**默认关闭**（生产安全），仅在独立压测环境显式注入配置时生效，严禁用于生产环境。

## 一、`im-platform` 故障注入与埋点控制（默认关闭）

- 生效条件：`--im.bench.fault.enabled=true`（源码 `@ConditionalOnProperty(prefix="im.bench.fault", name="enabled", havingValue="true", matchIfMissing=false)`，见 [BenchFaultController.java](../../../im-platform/src/main/java/com/bx/implatform/bench/BenchFaultController.java) 与 [BenchRuntimeConfig.java](../../../im-platform/src/main/java/com/bx/implatform/bench/BenchRuntimeConfig.java)）。
- 仅通过私网 Nginx 内部路径 `/bench-p1/bench/fault/*` 与 `/bench-p2/bench/fault/*` 访问，绝不暴露公网。

| 参数名 | 默认值 | 用途 |
|---|---|---|
| `groupLegacyLock` | `false` | 还原历史 `58be3e1f` 群级 `@RedisLock` + 同步 MySQL 落库路径（专项一 Group A 对照） |
| `sendDelayRatio` / `sendDelayMaxMs` | `0.0` / `0` | 在 Redis Lua 发号之后、Kafka 发送之前注入随机延迟（专项二 S1 并发乱序） |
| `holdBatchFlush` | `false` | 暂停定时批量落库线程（专项二 S5 Redis 暂存未落库验证） |
| `holdFlushBeforeInsertMs` / `holdFlushBeforeAckMs` | `0` / `0` | 在批量落库事务提交前后注入可控窗口（专项二 S5 并发一致性窗口验证） |
| `failSyncFlush` / `failSyncRedis` | `false` / `false` | 模拟 `flushPending()` 或 Redis 查询异常（验证 `confirmed=false` 不非法跳过） |
| `syncInjectErrorCode` / `syncInjectDelayMs` / `syncInjectRemaining` | `0` / `0` / `0` | 模拟 `/sync` HTTP 500、429 与请求超时（专项二 S7 退避与重试上限验证） |

## 二、`im-server` 对照实验开关（默认全开优化）

| 启动参数 | 生产默认值 | 对照关闭含义 |
|---|---|---|
| `--websocket.use-epoll` | `true` | 设为 `false` 切回 JDK NIO EventLoop（专项三 Group A） |
| `--websocket.share-codec` | `true` | 设为 `false` 还原每连接独立编解码器实例（专项三 Group A/B） |
| `--websocket.fresh-mapper-per-frame` | `false` | 设为 `true` 还原每帧 `new ObjectMapper()`（专项一/三对照） |
| `--websocket.pre-encoded-heartbeat` | `true` | 设为 `false` 还原心跳每次构造 `IMSendInfo` + 反射/序列化（专项三 Group A/B/C） |
| `--im.bench.broadcast-frame-reuse` | `true` | 设为 `false` 还原群广播逐人序列化（专项一 Group A/B） |
| `--im.bench.hot-log-enabled` | `false` | 设为 `true` 开启热路径 `log.info`（专项一 Group A/B/C） |

## 三、命令行工具

```bash
# 查看双 im-platform 实时埋点（含批次统计与 10ms 分桶）
python bench/fault-injection/fault_cli.py metrics --buckets

# 注入 S1 并发乱序（双实例同步生效）
python bench/fault-injection/fault_cli.py config --json '{"sendDelayRatio":0.3,"sendDelayMaxMs":200}'

# 一键复位所有故障与计数器
python bench/fault-injection/fault_cli.py reset
```
