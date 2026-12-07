# 租房 Legal Agent 接入

原始模块来自 `D:\Project\frame\anyujia-frameworkjava\anyujia-legal`。核心审查、文档解析、RAG、证据快照、人工复核、任务恢复代码和测试已迁入本仓库，无需再启动原项目。

## 启动

1. 在当前 Box IM 数据库中执行 **一次** `db/更新脚本/v_legal_1.0.sql`。脚本仅维护 `legal_*` 表；包含顺序执行的 ALTER，不能重复执行。之后执行 `db/更新脚本/v_legal_1.1_chat_session.sql`（聊天窗口法律助手，可重复执行）。
2. 给 `im-platform` 设置 `LEGAL_ENABLED=true`，重启业务服务。默认关闭，尚未迁移数据库时不会注册 Legal 服务、定时任务或消费者。
3. 沿用现有 MySQL、Redis、Kafka、文件存储配置。无需 Nacos、RabbitMQ 或原项目的聊天/房源/文件微服务。
4. Web 登录后进入左侧「法律」；移动端进入「我的 → 租房法律助手」，或租客合同详情中的「法律助手审查合同」。
5. 私聊窗口也能直接打开：Web 点聊天标题栏的「法律助手」，在右侧面板分析；移动端在聊天输入区「+」工具里点「法律助手」。不需要平台合同。

基础模式无需模型密钥：规则审查可直接运行，法规问答使用已导入资料的摘录。有需要时在运行环境中配置以下变量：

| 变量 | 默认值 | 作用 |
| --- | --- | --- |
| `LEGAL_ENABLED` | `false` | 注册法律助手服务 |
| `LEGAL_AI_ENABLED` | `false` | 启用原有 DashScope 问答与风险说明增强 |
| `DASHSCOPE_API_KEY` | 空 | 在本地环境或部署 Secret 中配置 |
| `DASHSCOPE_BASE_URL` | DashScope compatible-mode/v1 | 兼容接口地址 |
| `LEGAL_CHAT_MODEL` | `qwen-plus` | 问答模型 |
| `LEGAL_EMBEDDING_ENABLED` | `false` | 启用法规向量生成 |
| `LEGAL_VECTOR_ENABLED` | `false` | 混合向量与关键词检索 |
| `LEGAL_GROUNDING_LLM_JUDGE_ENABLED` | `true` | `LEGAL_AI_ENABLED=true` 时用问答模型批量核验回答结论与引用法规是否一致；不可用时回退词面重合 |

检索为关键词 BM25 + 意图词表 + 条号精确匹配（如「民法典第710条」）三路融合，开启向量后再加一路 DashScope 嵌入余弦相似度（向量存于 `legal_source_chunk.embedding_json`，在内存中计算，不依赖独立向量库）。

追问进入固定流程前先经过规则路由 `LegalQueryRouter`，路由结果写入回答的 `evidenceManifest.route`：

| 路由 | 触发 | 处理 |
| --- | --- | --- |
| `ARTICLE_LOOKUP` | 问到具体条号（如「民法典第710条」） | 按条号直取原文后生成；库中没有该条时回退一般检索（`routeFallback=true`） |
| `CONTRACT_CLAUSE` | 提到合同、条款、约定等（「合同第5条」视为合同条款） | 额外带上该合同最近一次规则审查的风险项（`ruleFindingIds`） |
| `OUT_OF_SCOPE` | 明显非法律任务或非租赁领域，且不含租赁事实词 | 直接说明范围，不检索、不调模型、不进入人工复核 |
| `GENERAL` | 其余 | 原有检索、生成、核验流程 |

完整超时、文档上限、缓存和模型配置见 `im-platform/src/main/resources/application-legal.yml`。模型错误、超时或密钥缺失沿用原模块的降级行为；单元测试不调用真实模型。

法规库不会自动填充。管理员在 Web 法律助手页面展开「法规库维护」，输入官方原文、HTTPS 来源、适用地区和生效日期。没有匹配依据时系统不会凭空生成法规引用。低支持度的问答进入 `WAITING_REVIEW`，由管理员在「法律回答人工复核」领取并通过或驳回；租客可刷新问答记录查看后续结果。

## 业务映射

| 原服务概念 | Box IM 接入 |
| --- | --- |
| 租赁 conversationId | `rent_contract.id`，每次访问验证 `tenant_id` |
| Agent chatConversationId | `legal_contract.id`，与租客和合同快照绑定 |
| 已签署合同 | 经所有权检查后，从现有对象存储读取 PDF 并解析 |
| 待签署合同 | 从服务端租金、押金、付款方式、租期、补充条款生成文本快照 |
| 上传合同 | Web 选择现有租赁合同后上传 PDF/DOCX，保留解析页码和证据位置 |
| 聊天证据 | 冲刷尚未入库消息后，读取双方最近至多 `legal.memory.chat-window-limit` 条（默认 300，上限 500）未撤回文字消息，审查和追问都不使用缓存窗口 |
| 房源证据 | `rent_house` 当前发布信息；仅映射确实存在的字段和付款条款 |
| 异步任务 | 事务写入任务及 outbox，现有 `MQPublisher` 等待 Kafka 确认后标记已发 |
| 助手回复 | `legal_agent_reply` 私有存储，稳定请求 ID 去重，不投递给房东 |
| 短期记忆 | 现有 Redis，使用独立 `legal:*` 命名空间 |

### 聊天窗口法律助手

在私聊窗口里打开时，以聊天对象为单位建立 `legal_chat_session`（租客 + 对方唯一）。会话 ID 是雪花 ID，作为证据 conversationId 与 `rent_contract.id`（自增）共用，网关先按「会话 ID + 当前用户」查会话，查不到再按租赁合同所有权校验。

| 分析对象 | 处理 |
| --- | --- |
| 仅聊天记录 | 登记一份 `CHAT_ONLY` 占位文档；审查跳过合同条款规则，以及「某项未写入合同」类的聊天/房源比对，只保留聊天中的押金、进房等风险 |
| 聊天中的 PDF/DOCX | 文件消息（type=2）的 URL 必须在 `im_file_info` 中登记为文件，且对象键位于 `storage.file-path` 目录下，才会读取解析；消息内容由客户端提交，不校验会被伪造去读桶里其他对象。临时文件过期后提示对方重新发送 |
| 平台签约合同 | 仅限与当前聊天对象签署的合同，处理方式同上方「已签署/待签署合同」 |

房源证据取双方最近一份平台合同的房屋；没有合同且对方只发布了一套房源时使用该房源，否则不带房源证据。

每次「开始/重新分析」会记录当时的最大消息序号。之后面板显示「报告生成后聊天新增 N 条消息，结论可能已过时」，提醒重新分析；追问始终读取最新聊天，不受旧报告影响。

同一房东与租客涉及多套房屋时，聊天证据仍是双方私聊的最近文字记录；现有 IM 消息没有房源级会话标签。界面展示历史问答时最多读取当前租赁合同关联的最近 20 个任务。新的合同文本会产生新的快照；之前的问答仍保留。

上传原件沿用项目的对象存储实现，保存到 `legal-contract` 前缀，不返回公共 URL。对象存储的桶和访问策略沿用现有部署配置。

## 接口与鉴权

所有接口使用当前项目的 `accessToken`，响应格式为 `{code:200,message,data}`。原项目的 `userId`、`userType`、`userFrom` **请求头不参与鉴权**：集成拦截器在现有登录拦截器之后从验证后的 session 生成请求属性，管理员权限每次读取用户表。

| 接口 | 用途 |
| --- | --- |
| `GET /legal/status` | 查看是否启用，关闭时仍可访问 |
| `GET /legal/workspace/contracts` | 当前用户作为租客的最近 100 份合同 |
| `POST /legal/workspace/contracts/{rentContractId}/prepare` | 读取合同、建立审查快照与私有助手绑定 |
| `POST /legal/contracts/upload?conversationId={rentContractId}` | 上传合同，multipart 字段 `file` |
| `POST /legal/workspace/bind/{legalContractId}` | 上传后绑定当前租客自己的合同快照 |
| `POST /legal/assessments` / `GET /legal/assessments/{jobId}` | 开始审查及读取报告 |
| `POST /legal/agent/tasks` / `GET /legal/agent/tasks/{taskId}` | 异步追问及读取回答 |
| `GET /legal/workspace/history/{conversationId}` | 当前租客的问答记录（租赁合同 ID 或聊天会话 ID） |
| `GET /legal/workspace/assessments/{conversationId}/latest` | 当前租客的最新报告，可重新打开查看 |
| `GET /legal/workspace/chat/{peerId}` | 与该聊天对象的助手状态：会话 ID、当前分析对象、最新报告、新增消息数、聊天中的合同文件、双方平台合同 |
| `POST /legal/workspace/chat/{peerId}/prepare` | 选择分析对象并绑定，不开始审查。body：`{source: CHAT_ONLY\|CHAT_FILE\|RENT_CONTRACT, messageId?, rentContractId?}` |
| `POST /legal/workspace/chat/{peerId}/analyze` | 同上并立即开始审查，记录分析时的消息位置；可带 `requestId` 幂等 |
| `GET /legal/workspace/replies/{conversationId}` | 当前租客的已投递助手回复 |
| `GET /legal/agent/tasks/{taskId}/events` | 保留原模块的 SSE 事件重放 |
| `POST /legal/knowledge/sources` | 管理员维护法规 |
| `POST /legal/agent/reviews/claim` | 管理员领取待复核回答 |
| `POST /legal/agent/tasks/{taskId}/review/approve` 或 `reject` | 管理员提交复核结论 |

房东身份本身不授予租客报告或证据的访问权。管理员仅通过专门的复核接口处理待复核回答，普通合同/报告查询仍按租客所有权过滤。客户端以文本渲染模型和证据内容，法规来源链接仅允许 HTTPS。

## 验证

```powershell
. .\build-env.ps1
mvn -pl im-platform -am test
cd im-web
npm ci
npm run build
```

测试覆盖原规则、PDF/DOCX 解析、证据一致性、检索与模型降级，并补充 Box IM 的租客隔离、伪造身份头、管理员角色和启用/关闭时 Spring 装配验证。装配测试对基础设施使用 mock，不代表已完成真实数据库、Kafka、Redis 联调。

移动端使用仓库现有 HBuilderX 工程；此仓库未提供 uniapp 命令行构建脚本。Web 支持额外上传合同，移动端目前从现有租赁合同发起审查与追问。

2026-11-06 本次验证结果：

| 检查 | 结果 |
| --- | --- |
| `mvn -pl im-platform -am test` | 76 项通过，0 失败，0 错误，0 跳过 |
| `mvn package -DskipTests` | 全模块打包通过，生成 im-platform.jar / im-server.jar |
| `npm run build` | Vue 类型检查与 Vite 生产构建通过 |
| 新增 Web 页面与 API 的 ESLint | 通过 |
| 移动端 3 个相关 Vue SFC 解析/编译、pages.json JSONC 路由检查 | 通过 |
| SQL 静态范围/字段检查 | 仅 18 张 legal 表，实体字段名均存在于迁移脚本 |
| 真实 MySQL / Redis / Kafka / 对象存储联调、移动设备运行 | 尚未执行；当前 Docker 服务未运行，未改动现有数据库 |
