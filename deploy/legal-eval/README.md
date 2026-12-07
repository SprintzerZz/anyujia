# 离线检索评测

从仓库根目录运行（JDK 17、Maven；首次构建需要下载依赖，评测本身不调用 API、不需要数据库）：

```powershell
. .\build-env.ps1
mvn -pl im-platform -am test '-Dtest=RetrievalEvaluationTest' '-Dsurefire.failIfNoSpecifiedTests=false'
```

默认加载 `im-platform/src/test/resources/legal-eval/template.json` 的 5 道 smoke 题，输出到 `im-platform/target/legal-eval/summary.csv` 和 `details.json`。这是虚构合同的流程样例，分数不可作为检索质量结论或简历数据。

复制模板，录入真实语料与标注后运行：

```powershell
mvn -pl im-platform -am test '-Dtest=RetrievalEvaluationTest' '-Dsurefire.failIfNoSpecifiedTests=false' '-Dlegal.eval.dataset=D:/datasets/rental.json' '-Dlegal.eval.split=test' '-Dlegal.eval.k=4' '-Dlegal.eval.modes=bm25,intent,article,hybrid' '-Dlegal.eval.output=D:/results/rental-v1'
```

路径推荐使用绝对路径。JUnit 入口直接调用 `LegalKnowledgeRetriever.retrieve()`，由真实 `HybridLegalRanker` 排序；测试内的 Mapper 适配器仅模拟 source/status、source IN、article IN、ID 排序及 LIMIT 查询。没有 Spring 上下文，也不会读取服务的 API 配置；若意外调用 embedding，立即失败。此入口评测知识库分块检索，不评测独立的合同检索链路、路由或答案生成。

## 标注约定

- `sources`：固定 ID、标题、地区（全国通用用 GLOBAL）、生效起止日期、status=1；正式语料填写官方来源 URL、发布机关。收集完整民法典租赁章 703～734 条及目标法规，并保留不相关干扰条款，不能只放每题标准答案。
- `chunks`：全局唯一固定 ID、sourceId、chunkIndex、articleNumber、原始正文。一个条款拆为多块时，逐块标注；本入口指标单位是 chunk，不能将其报告为法条级指标。数据库导出和离线文件必须保持 ID 一致。
- `questions`：唯一 id、口语化 query、region、固定 asOf 日期、split（smoke/dev/test）、reviewed、relevance。relevance 将 chunk ID 映射为 1（补充相关）、2（相关）、3（直接回答）；未列出按不相关处理。每题至少一个正例，不可回答/越界题应另做路由评测。
- 正式集建议 100～200 题，覆盖押金、维修、转租、租期、退房、条号查询等，包含多正例和容易混淆的问题。问题先写再标注，不照抄原文；明确条号题单独统计，避免大量条号题夸大总体效果。
- 人工核验语料、适用日期和所有相关分块，再设置 reviewed=true；非 smoke 分区有未审核题会拒绝运行。按问题家族划分 dev/test，固定测试集后不要依据其结果调词表。审核标记是流程约束，不替代人工审核。
- 输入检查覆盖重复 ID、悬空 gold、等级范围、地区和日期适用性。另需人工确认没有把已被新版本替代的旧 source 标成 gold。

## 消融定义

| mode | 意图及领域词表 | 条号精确通道/补充候选 | RRF | 重排 |
|---|---|---|---|---|
| bm25 | 关 | 关 | 关 | 关 |
| intent | 开 | 关 | 关 | 关 |
| article | 开 | 开 | 关 | 关 |
| hybrid | 开 | 开 | 开 | 开 |
| article_rrf | 开 | 开 | 开 | 关 |
| article_rerank | 开 | 开 | 关 | 开 |

模式名后可加 `@` 覆盖权重做 dev 集调参，不改生产默认值，例如 `hybrid@rerankWeight=0.2;rrfK=10`。支持 lexicalWeight、intentWeight、articleWeight、rerankWeight、rrfK。只在 dev 分区上比较，test 分区每个结论只跑一次。

所有配置关闭向量。无 RRF 时，每通道以最高分归一化后按现有权重相加；bm25 单通道排序与原始词法分排序一致。意图开关同时控制现有租赁条号启发式，它不只是同义词扩展。条号开关控制显式条号匹配与候选窗口外补召回。重排关闭后也不应用覆盖度、权威性和领域惩罚。

生产配置新增 `legal.ai.retrieval.intent-enabled/article-enabled/rrf-enabled/rerank-enabled`，默认均为 true，保持原行为；向量仍由原有配置控制。本次不提供向量消融，避免把空向量回退伪装成向量实验。

词法评分沿用生产代码的 **BM25 变体**（固定平均长度 800、中文二元词及整词、带偏移的 IDF），不是标准 BM25 库实现。各组保留相同候选和重排窗口上限；真实检索有按 ID 截断的候选窗口，报告 details.json 会记录参数，不能将其解释为全库穷尽检索。

## LLM 阶段（查询改写 / 重排）

模式名可追加 `+rewrite`（LLM 把口语改写成法条用语，原问题与改写各检索一次后 RRF 合并）和 `+llmrerank`（LLM 对前 N 个候选做 listwise 排序，N 由 `-Dlegal.eval.llmRerankCandidates` 指定，默认 20），例如 `hybrid+rewrite+llmrerank`。

这两种模式会真实调用 OpenAI 兼容接口，Key 只从环境变量 `LEGAL_EVAL_API_KEY` 或 `DEEPSEEK_API_KEY` 读取，不写入报告。默认 `-Dlegal.eval.baseUrl=https://api.deepseek.com`、`-Dlegal.eval.chatModel=deepseek-chat`。details.json 的 `rewrites` 字段记录每题的改写结果；`<degraded>` 表示调用失败、已退回词法检索。模型输出有随机性（即使 temperature=0），报告时注明模型名和运行日期。

生产环境对应 `legal.ai.retrieval.query-rewrite-enabled` / `llm-rerank-enabled`，默认关闭；只对单个用户问题生效，含明确条号的问题和合同评估的批量检索不调用模型。

## 路由评测

```powershell
py deploy\legal-eval\prepare_routing.py   # 重新生成会清空审核标记
mvn -pl im-platform -am test '-Dtest=RoutingEvaluationTest' '-Dsurefire.failIfNoSpecifiedTests=false' '-Dlegal.eval.routingDataset=D:/Project/box-im/deploy/legal-eval/routing-v1.json' '-Dlegal.eval.split=test' '-Dlegal.eval.allowUnreviewed=true'
```

`standaloneAccuracy` 模拟 `LegalAnswerService`：问题里能解析出条号就视为受理（数据集中的条号都在语料里），否则按 `isRentalQuestion` 判断。

## 已知局限

见 `review-notes.md`：120 道自然问题中有 43 道含有排序器硬编码的加分关键词，需要分组报告；routing-v1 已用于修路由规则，不再是盲测。

## 指标与复现

全部为逐题宏平均，K 可取 1～10（生产返回上限）。重复 chunk 去重，不足 K 不补齐：

- Recall@K：前 K 个命中的正例数 / 全部标注正例数。
- HitRate@K：前 K 个至少命中一个正例的题目比例。
- MRR@K：首个正例排名的倒数；未命中为 0。不是“平均排名”，也不是无限深度 MRR。
- nDCG@K：gain=2^grade−1，discount=log2(rank+1)，IDCG 从所有 gold 的等级排序取前 K。

details.json 保存数据 SHA-256、分区、K、完整配置、每题 gold、命中 ID/正文/分数和指标；summary.csv 保存汇总。每次输出会覆盖同名文件，请为不同实验指定不同目录，并一同保存代码 commit（若工作区未提交，保存 diff）、原始数据文件和运行命令。用同一冻结测试集和配置比较提升，不承诺组件必然改善指标。
