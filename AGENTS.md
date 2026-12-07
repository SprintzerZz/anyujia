## graphify

This project has a knowledge graph at graphify-out/ with god nodes, community structure, and cross-file relationships.

When the user types `/graphify`, use the installed graphify skill or instructions before doing anything else.

Rules:
- When graphify-out/graph.json exists, run `graphify query "<question>"` before your first grep, search or source-file read for a codebase question, and put this rule in every subagent prompt that explores code. Read raw files only for lines the graph or an earlier read already located. Use `graphify path "<A>" "<B>"` for relationships and `graphify explain "<concept>"` for focused concepts. These return a scoped subgraph, usually much smaller than GRAPH_REPORT.md or raw grep output.
- Dirty graphify-out/ files are expected after hooks or incremental updates; dirty graph files are not a reason to skip graphify. Only skip graphify if the task is about stale or incorrect graph output, or the user explicitly says not to use it.
- If graphify-out/wiki/index.md exists, use it for broad navigation instead of raw source browsing.
- Read graphify-out/GRAPH_REPORT.md only for broad architecture review or when query/path/explain do not surface enough context.
- After modifying code, run `graphify update .` to keep the graph current (AST-only, no API cost).
- A committed graphify-out/graph.json is rewritten whole on every build, so a large diff to it in a pull request is expected. Do not flag it as churn or suggest skipping the graph rebuild or its hooks.


<!-- BEGIN AI-WORKFLOW-SETUP -->
## AI 协作流程

- 保留并遵循上方 graphify 规则；本段不替代已有架构和索引约定。
- 开始先检查 Git 状态，保护用户已有未提交改动。
- 复杂任务先读 docs/ai/REQUIREMENTS.md、PLAN.md、TASKS.md，核实源码后按依赖实现；普通任务简短规划，简单任务直接执行相关验证。
- Java 后端遵循 Java-Backend-Standards：真实调用链、事务传播与失效、缓存一致性、消息幂等、索引与兼容性、异常和并发。
- .agents/skills 下提供 java-backend-review、spring-redis-kafka、java-test-runner、docs-writer；按任务选用，不强制每次全部执行。
- Gemini 仅通过官方 Antigravity 客户端规划和独立审查，使用 docs/ai 文件交接；不导出或反代 Google 订阅凭据。
- 同一工作目录同一时间只允许一个编码者；审查者只读。并行编码需独立工作树和明确文件所有权。
- 执行真实测试并记录命令、退出码、用例统计和限制；不将模板或未执行项标为成功。
- 不自动 commit/push/merge，不修改生产凭据，不删除业务数据。
<!-- END AI-WORKFLOW-SETUP -->
