# 盒子IM

![MIT协议](https://img.shields.io/badge/license-MIT-red)
[![star](https://gitee.com/bluexsx/box-im/badge/star.svg)](https://gitee.com/bluexsx/box-im)
[![star](https://img.shields.io/github/stars/bluexsx/box-im.svg?style=flat&logo=GitHub)](https://github.com/bluexsx/box-im)
<a href="#加入交流群"><img src="https://img.shields.io/badge/交流群-green.svg?style=plasticr"></a>

盒子IM 是一个类似微信效果的即时通讯系统，不依赖任何第三方收费组件。

- 支持私聊、群聊、离线消息、语音 / 图片 / 文件、已读未读、群 @ 等功能
- 支持音视频通话，基于原生 WebRTC 实现，不依赖收费第三方 SDK
- uniapp 端兼容 App、H5、微信小程序，可与 Web 端同时在线，支持消息同步
- 后端采用 Spring Boot + Netty，网页端用 Vue，移动端用 uniapp
- 服务器支持集群化部署，具备良好的横向扩展能力

技术文档：https://www.yuque.com/u1475064/mufu2a

## 管理后台

管理后台为**独立仓库**，提供用户、群组、消息、敏感词等后台能力。建议先完成本仓库业务服务的启动，再按后台仓库文档搭建管理端。

- Gitee：https://gitee.com/bluexsx/box-im-admin
- GitHub：https://github.com/bluexsx/box-im-admin

## 近期重大更新

- 网页端技术框架升级至 Vue3 + Vite + TS
- 正式兼容纯血华为鸿蒙 App
- 本地消息重构，采用 IndexedDB / SQLite 存储本地消息

## 在线体验

| 终端     | 说明                                                                                                   |
|--------|------------------------------------------------------------------------------------------------------|
| Web    | https://www.boximchat.com                                                                            |
| 安卓 App | https://www.boximchat.com/download/boxim.apk                                                         |
| iOS App | 已上架 App Store，搜索「盒子IM」即可下载                                                                           |
| 微信小程序  | 已上架，搜索「盒子IM」即可进入                                                                                     |
| H5     | https://www.boximchat.com/h5/ <br> ![H5二维码](%E6%88%AA%E5%9B%BE/h5%E4%BA%8C%E7%BB%B4%E7%A0%81.png) |

**体验账号：** 张三 / Aa888999 、李四 / Aa888999

**说明：**

1. **请勿利用测试账号辱骂他人、发布低俗内容**
2. 为防止有人利用演示环境进行非法用途，演示环境注册通道已关闭
3. 演示环境部署的是商业版本，与开源版本功能存在一定差异，具体请参考：  
   https://www.yuque.com/u1475064/imk5n2/qtezcg32q1d0dr29#SbvXq

## 性能测试

- 压测模拟器：https://gitee.com/bluexsx/box-im-simulator
- 性能测试文档：https://www.yuque.com/u1475064/mufu2a/yhcxi9i6yqbkmm54

## 付费服务

- 商业版：https://www.yuque.com/u1475064/imk5n2/qtezcg32q1d0dr29
- 代部署：https://www.yuque.com/u1475064/imk5n2/qgq5cvgmavallqnl

## 项目结构

### 租房法律助手

已接入租赁合同审查、法规检索、异步追问及人工复核。Web 左侧「法律」、移动端「我的 → 租房法律助手」可进入。首次使用先执行 Legal 数据库迁移，再为 `im-platform` 设置 `LEGAL_ENABLED=true`；完整配置和业务映射见 [接入说明](docs/legal-agent.md)。

| 模块 | 功能 |
|------|------|
| im-platform | 业务平台服务，负责处理来自用户的业务请求（HTTP） |
| im-server | 消息推送服务，不依赖业务，负责将消息推送给用户（WS） |
| im-client | 消息推送 SDK，其他服务可集成此 SDK 与 im-server 通信 |
| im-common | 公共包，后端服务均依赖此包 |
| im-web | Web 页面 |
| im-uniapp | uniapp 页面，可打包成 App、H5、微信小程序 |

## 消息推送方案

私聊消息发送时先生成数据库消息 ID，并写入 Redis 暂存区；`im-platform` 每 100 毫秒最多批量写入 100 条到 MySQL。写入成功后才清理暂存记录，失败会重试；数据库用消息 ID 去重。撤回、已读会处理尚未入库的消息，查询历史和离线消息前会先冲刷暂存区。按消息或会话删除使用预生成 ID 记录删除位置。

生产环境应为 Redis 开启持久化并使用不驱逐键的内存策略；消息在 MySQL 落库前以 Redis 为唯一持久副本，Redis 数据丢失会导致这段时间的消息丢失。需监控 `im:message:private:pending:ids` 的长度和批量入库失败日志。

当消息的发送者和接收者连的不是同一个 server 时，消息无法直接推送，因此设计了支持跨节点推送的方案：

![消息推送集群化](%E6%88%AA%E5%9B%BE/%E6%B6%88%E6%81%AF%E6%8E%A8%E9%80%81%E9%9B%86%E7%BE%A4%E5%8C%96.jpg)

- 私聊、群聊、系统消息按 `serverId` 投递到 Kafka topic；每个 im-server 只消费自己的 topic。推送类消息失败不重试、直接进入对应的 `.dlq` topic，避免重复推送；其余消息重试 2 次后进入 `.dlq`
- 发送回执、上下线事件和强制下线命令也通过 Kafka 转发；Redis 继续记录用户连接所在的 im-server 和在线状态
- 管理后台在独立仓库中仍向 Redis 写入封禁、解封命令；这三个外部命令队列暂时保留 Redis 消费者
- 每个服务节点的转发 topic 使用单分区保持原有队列顺序，由节点在启动 ws 服务前创建；节点 ID 每次重启递增，im-server 通过 `im:server:alive:${serverId}` 心跳标记存活，并定时删除下线超过在线超时时间（600 秒）再加 5 分钟的节点 topic 和消费组
- 发送回执和上下线事件是多个 im-platform 实例共享的 topic，默认 4 个分区（`KAFKA_SHARED_PARTITIONS`），多实例可分摊消费；上下线事件按用户 ID 分区，保证同一用户的事件有序
- 消费端按批拉取（`KAFKA_CONSUMER_MAX_POLL_RECORDS`，默认 100），整批处理后提交位点
- im-platform 投递消息时同步等待 broker 确认，失败会抛出异常（超时 `KAFKA_SEND_TIMEOUT_MS`，默认 5000 毫秒）；im-server 在 Netty 线程上异步投递，失败记录错误日志。所有投递都经单独的发送线程执行，Kafka 不可用时最多阻塞该线程 `KAFKA_PRODUCER_MAX_BLOCK_MS`（默认 5000 毫秒），不会阻塞 Netty 线程

Kafka Producer 按 partition 原生批量发送。默认 `batch.size=65536` 字节、`linger.ms=10` 毫秒，可通过 `KAFKA_PRODUCER_BATCH_BYTES` 和 `KAFKA_PRODUCER_LINGER_MS` 调整。批量条数取决于消息大小与同一 topic 的流量，不固定为 20～50 条；低流量时最多增加约 10 毫秒的等待时间。上线后应结合 producer 的 batch-size-avg、request-rate 与消息端到端延迟指标调参。

从 Redis 转发队列切换时，先停止旧版本写入并排空私聊、群聊、系统消息的节点转发 List，以及 `im:result:*`、`im:user:event`、`im:user:force_logout:*` 的旧 List，再启动 Kafka 版本；旧 List 中的消息不会自动迁移。私聊批量入库的 Redis 暂存区不属于这次转发队列迁移。

## 本地启动

### 1. 安装运行环境

- Node：v18.19.0
- JDK：17
- Maven：3.9.6
- MySQL：8.0（账号密码均为 `root` / `root`），创建名为 `im_platform` 的数据库，并执行 `db/im_platfrom.sql` 脚本
- Redis：6.2
- Kafka：默认连接 `localhost:9092`；可通过 `KAFKA_BOOTSTRAP_SERVERS` 配置，集群部署时通过 `KAFKA_REPLICATION_FACTOR` 配置 topic 副本数
- MinIO：RELEASE.2024-xx，使用默认账号、密码、端口

### 2. 启动后端服务

```bash
mvn clean package
java -jar ./im-platform/target/im-platform.jar
java -jar ./im-server/target/im-server.jar
```

### 3. 启动前端 Web

```bash
cd im-web
npm install
npm run serve
```

访问 http://localhost:8080

### 4. 启动 uniapp H5

将 `im-uniapp` 目录导入 HBuilderX，点击菜单「运行」→「开发环境-h5」

访问 http://localhost:5173

## 界面截图

**私聊：**

![私聊](%E6%88%AA%E5%9B%BE/web/%E7%A7%81%E8%81%8A.jpg)

**群聊：**

![群聊](%E6%88%AA%E5%9B%BE/web/%E7%BE%A4%E8%81%8A.jpg)

**群通话（商业版）：**

![群通话](%E6%88%AA%E5%9B%BE/web/%E5%A4%9A%E4%BA%BA%E9%80%9A%E8%AF%9D.jpg)

**好友列表：**

![好友列表](%E6%88%AA%E5%9B%BE/web/%E5%A5%BD%E5%8F%8B.jpg)

**群列表：**

![群列表](%E6%88%AA%E5%9B%BE/web/%E7%BE%A4%E5%88%97%E8%A1%A8.jpg)

**移动端 App：**

![移动端App1](%E6%88%AA%E5%9B%BE/app/1.png)

![移动端App2](%E6%88%AA%E5%9B%BE/app/2.png)

## 加入交流群

从 2026-01-01 开始，我们正式开通了企业微信群（原来的 QQ 群不再开放）：

![交流群二维码](%E6%88%AA%E5%9B%BE/%E7%BE%A4%E4%BA%8C%E7%BB%B4%E7%A0%81.png)

欢迎进群与小伙们一起交流，**申请加群前请务必先 star 哦**

## 点下 star 吧

如果项目对您有帮助，请点亮右上方的 star，支持一下作者吧！

## 说明几点

1. 开源版允许用于商业用途，且不收费，**但切记不要用于任何非法用途**，本软件作者不会为此承担任何责任
2. 基于本系统二次开发后再次开源的项目，请注明引用出处，以避免引发不必要的误会
3. 为方便管理，要 PR 的同学请将代码提交到 `v_4.0.0` 分支，作者会在功能上线时合并到 `master` 分支
