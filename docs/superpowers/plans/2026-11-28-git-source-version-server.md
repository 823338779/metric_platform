# Metric Platform 实施计划 · 环境部署来源 MCP

> 执行时使用 superpowers:subagent-driven-development 或 superpowers:executing-plans，按任务验收。计划完成后在本仓单独提交一次。

**目标**　让固定普通账号通过 MCP 取得可核实的环境、仓库、分支和实际部署版本，供 Agent 对照 Git。

**架构与技术**　Java 21、现有 Spring MCP 服务、BuildGateway、租户作用域。dbt-service 持有发布指针。复用 QueryEnvironmentResolver 的单活动目标及归属检查，以窄投影发布第十项工具。

**依据**　[定稿设计](../../../../docs/superpowers/specs/2026-11-28-git-source-version-design.md)。下述路径相对于 metric-platform。

**全局约束**　服务端只读，沿用固定账号及现有 MCP 错误形态。保持九项原契约、环境选择器和其他产品构建独立。仓库标识不能包含访问令牌或密码。客户端上线顺序见设计第 5 节。

**验收重点**　同环境多目标、租户归属、实际 SHA 与请求 SHA 混淆、指针读取期间被切换、九工具客户端的严格握手。分别由 P2、P2、P1/P2、P2、P3 覆盖。

## P1　冻结第十项工具的线协议

涉及 `api/mcp/metric-qa.json`、`api/mcp/examples.json`、`api/openapi.yaml` 和 `backend/metric-app/src/test/java/com/metricplatform/mcp/MetricMcpProtocolTest.java`。工具名固定为 get_query_environment_source。

- [x] 增加契约及 TCP 发现用例，先验证当前只有九项。输入为 environmentId 和可选 expectedBuildId，输出必须有 environmentId、environmentName、repository、branchName、activeBuildId、activeCommitSha。UUID 格式、完整 SHA、严格字段集和 structuredContent/文本一致性均作断言。
- [x] 编写成功、未部署、过期构建、不可核实来源的合成样例。与既有九项已发布工具逐项对照输入和输出 schema，含环境列表的 Item。OpenAPI 的 MCP 入口描述同步列出新增能力。
- [x] 将 schema 和样例提供给 Agent 计划 A1；两仓测试分别使用本地副本，验收时比较哈希。契约交接不依赖真实 Git 服务。

## P2　从唯一活动部署解析可信来源

涉及 `backend/metric-app/src/main/java/com/metricplatform/catalog/{DeployedAssets,QueryEnvironmentResolver}.java`、同模块的 `com/metricplatform/mcp/{MetricMcpTools,MetricMcpServer}.java`，核对 `backend/metric-core/src/main/java/com/metricplatform/catalog/BuildContracts.java` 中已有的 DeploymentTargetView、BuildView。测试使用 `QueryEnvironmentResolverTest` 和 `MetricMcpDiscoveryTest`。

- [x] 写失败用例，覆盖一个 READY 目标、多个历史目标仅一个活动、无部署、两个活动、越租户、缺少完整 SHA、指针与固定构建的仓库/分支/环境/SHA 矛盾。构造 requestedCommitSha、observedHeadSha 和最新失败尝试与活动提交不同，断言只取活动提交。
- [x] 在 metric-engine 的 `com/metricplatform/engine/dbt/runtime/{HttpBuildGateway,HttpBuildGatewayTest}.java` 对当前部署回包做真实 HTTP 解码测试。缺失、null 或非法 version 必须能与真实版本 0 区分并上报不可核实；限定在部署指针读取路径，不全局修改 JSON 反序列化行为。
- [x] 实现 `resolveSource(UUID environmentId, UUID expectedBuildId) → Source`。在现有按 key 核实租户的活动指针上保留 activeCommitSha 和 version，用相同 activeBuildId 读取固定 BuildView，逐项比对。针对来源读取复读唯一生效目标及指针版本，覆盖 A→B 以及 A→B→A 的同一指针版本变化。保留原工具既有回执和权限语义。
- [x] 在 MetricMcpTools 的通用“业务工具需要 expectedBuildId”检查之前分派来源工具，允许首查省略预期构建。错误映射到设计第 2 节；检查普通用户可用，错误不泄露其他租户目标或 Git 凭据。
- [x] 在前后两次读取之间启用另一候选目标，断言复读全环境时拒绝多个活动目标。首查无部署与先有构建后撤下分别断言 UNDEPLOYED 和 DEPLOYMENT_CHANGED。
- [x] 用真 TCP MCP 发送首查、带 expectedBuildId 的复核、非法额外字段和故障请求。一个环境故障时其他环境继续可查；整个流程不得触发 Git、查询执行或部署变更。

## P3　验证交接与独立提交

- [x] 在产品根运行 `mvn -B -pl backend/metric-app -am '-Dtest=QueryEnvironmentResolverTest,MetricMcpDiscoveryTest,MetricMcpProtocolTest,MetricMcpQueryTest' '-Dsurefire.failIfNoSpecifiedTests=false' test`，核对目标类实际运行。再按 README 运行 `mvn -B verify`；既有格式基线与本次失败分别记录。
- [x] 向 Agent 提供普通测试账号可访问的两个合成环境及十工具端点。两环境可指向不同分支；至少验证一次“同 SHA 不同 buildId”和“有新的 Git 提交但未部署”。平台回执应始终描述真实活动部署，Git 头部变化只在 Agent 侧判断。
- [x] README 说明激活版本、能力升级以及只读账号的边界。核对暂存文件与本计划一致，在 metric-platform 单独提交，例如 `feat: 通过 MCP 提供问数环境的部署来源`。

### 已核实的验收结果

- 两仓的十工具清单与样例分别逐字节一致。原九项工具的输入和输出 schema 与产品基线一致。真实 TCP 发现用例在实现前报告预期十项、实际九项。
- 指定的四个 metric-app 测试类共 42 项通过，HttpBuildGatewayTest 的 38 项通过。常规 `mvn -B verify` 在未改动的 HttpEnvironmentBuildGateway.java 因既有 Spotless 格式违规停止。将 Spotless 限定到本次八个 Java 文件后，完整 Maven verify 成功；metric-app 报告 207 项、跳过 2 项，失败 0 项。
- 普通账号在真实 TCP MCP 可读取两个不同分支，携带活动构建的复核成功。一个环境上游回包缺少 version 时只影响该环境。推送仅修改 README 的提交后，平台仍返回原活动提交。同一 SHA 重新构建并部署后，旧构建复核返回 DEPLOYMENT_CHANGED。来源读取期间远端 Git 和业务查询调用次数均为零。
