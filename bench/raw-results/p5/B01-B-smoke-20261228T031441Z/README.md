# P5-B01 私聊在线冒烟

2026-12-28 11:14:41 开始建连（UTC+8）。P5 B 版，单端在线，128 字节文本，ACK 开启，目标 50 请求/秒，发送 60 秒。发压机和服务机各 8 vCPU、约 15 GiB 内存，经私网连接。两网关各承载 500 个连接，两个 Platform 由 Nginx 分发。

| 项目 | 实测 |
|---|---:|
| 建连成功 / 失败 | 1000 / 0 |
| 发送尝试 / 业务成功 | 2999 / 2999 |
| 实际成功 QPS | 49.98 |
| HTTP P50 / P95 / P99 | 15.4 / 20.3 / 25.2 ms |
| 端到端 P50 / P95 / P99 | 16.1 / 20.4 / 24.0 ms |
| WS 接收 / 客户端 ACK 发送 | 2999 / 2999 |
| 两 Platform 服务端 ACK 样本合计 | 2999 |
| 限流 / 超时 / 失败 | 0 / 0 / 0 |
| MySQL 本轮新增 / 新增去重 localId | 2999 / 2999 |
| 采集时 ACK / 投递补偿 / 存储 Pending | 0 / 0 / 0 |
| 驱动退出码 | 0 |

MySQL 开始时已有预检的 29 条消息和 29 个不同 localId，排空后为 3028 条和 3028 个。WS 和 ACK 目前是聚合计数。本轮缺少按消息及终端的逐条对账，也未采集完整的压测窗口与等时空载命令增量，因此暂无法验证终端零缺失或计算每条 Redis 命令成本。A/B 对照、100 QPS 预热及后续阶梯待测。

## 构建和环境

- 当前工作树基于 `f0fbdbcc`。B 版使用 JDK 17 运行 `mvn -o clean package`，全模块构建成功，168 个测试通过。远端 JAR 的 SHA-256 与本地一致，见 [service-after.txt](service-after.txt)。A 版已从 `f0fbdbcc` 单独构建。
- 服务机使用测试专用 MySQL、Redis、Kafka 和 MinIO。基础 schema 缺少 `im_user.is_landlord` 等列，应用仓库既有 `v_rent_1.0.sql` 后恢复。重新生成了测试环账号的密码哈希，登录实测返回业务码 200。种子导入使用新库，跳过原脚本清表操作。
- boxbench 先执行 `go test -mod=mod ./...` 和 `go build -mod=mod -o boxbench .`，均退出 0，Go 包无测试文件。定时发压按截止时间跳过超出窗口的预约发送。汇总参数中的密码和签名密钥已脱敏，并轮换了预检用签名密钥。

脱敏命令如下，`TEST_HTTP` 和 `TEST_WS_LIST` 对应私网地址。

~~~bash
./boxbench -mode mixed -http "$TEST_HTTP" -ws "$TEST_WS_LIST" \
  -secret "$TEST_JWT_SECRET" -from 1 -to 1000 -ring 1000 -friends 50 \
  -active-ratio 1 -churn-rate 0 -rate 100 -msgsize 128 \
  -qps 50 -hold 1m -drain 60s -ack=true -label "$RUN_ID" -out "$SUMMARY"
~~~

原始记录见 [summary.jsonl](summary.jsonl)、[console.log](console.log)、[服务端采样](service-samples.prom)。
