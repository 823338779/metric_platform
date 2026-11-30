# 指标平台只读 MCP 服务实施计划

> 执行者使用 superpowers:executing-plans，或按选定的分工使用 superpowers:subagent-driven-development。逐项勾选，每项先红后绿，完成本计划后在 metric-platform 单独提交一次。

**目标**　独立客户端能以平台账号通过远程 MCP 发现环境，在当前已发布构建上查指标、维度和数值。
**架构**　建议在 metric-app 的现有 Servlet 与平台安全链内提供 `/api/mcp`，复用与 HTTP 控制器相同的应用操作、租户范围、查询审计和 dbt-service 端口。已有 Python stdio 进程使用独立七工具契约，其中 submit_build 可写，query_metrics 的输入以资源 ID 为主。远程入口显式注册六项，保持两个入口分别可测试。
**技术**　Java 21、Spring Boot 4.1、Spring Security、Maven、JUnit。计划采用官方 Java MCP SDK 的 Servlet 传输，版本在 P1 以本仓库依赖树和握手测试锁定。[Java SDK](https://github.com/modelcontextprotocol/java-sdk)
**设计**　[已批准的工作区设计](../../../../docs/superpowers/specs/2026-11-28-metric-qa-mcp-design.md)。文中源码路径均相对本产品仓库。

## 全局约束

- 请求身份取自已认证平台账号；每次校验租户、环境和构建，再按既有资产规则鉴权。账号和查询目标均不得从模型文本推断。
- 六个工具使用设计约定的 camelCase 参数、inputSchema/outputSchema、结构化回执和文本兼容表示。业务错误保留可操作错误码；Bearer 认证失败走传输层。
- 复用平台应用代码、当前部署和构建时区。独立构建；本计划没有 dbt-service 变更或对 data-agent 的启动依赖。
- 提交范围仅覆盖本计划涉及的文件。按工作区规范保留已有修改；使用现有 Java 风格、字段注释、必要逻辑块注释和配置惯例。

## 评审重点

1. 旧 stdio 的构建工具不能进入远程工具目录（P1）。
2. 环境可见但未部署、多个目标冲突、单环境上游超时可区分（P2）。
3. 同名指标和跨构建游标不能误导取数（P3）。
4. 权限在发现和实际查询之间撤销时，取数按最新授权执行（P4）。
5. 发布切换及上游身份错误必须可区分，异步处理保持可信租户与登录身份（P1、P2、P4）。

## P1　固定工具契约和受认证的远程入口

**文件**　新增 `api/mcp/metric-qa.json`（六项工具描述、输入/成功输出 schema）、`api/mcp/examples.json`（合成调用与成功/错误样例）；在 `backend/metric-app/src/main/java/com/metricplatform/mcp/MetricMcpServer.java` 注册入口，调整同模块的 pom.xml、security/PlatformSecurityConfig.java、security/PlatformTokenAuthenticationFilter.java（按现有匹配逻辑）、README.md、AGENTS.md 和 api/openapi.yaml 的传输入口说明。其他 REST 接口沿用已有契约。测试位于该模块 `src/test/java/com/metricplatform/mcp/MetricMcpProtocolTest.java`。

- [x] 写 `discoversOnlySixReadTools`、`rejectsAnonymousBeforeDispatch`、`keepsCallerIdentityAcrossDispatch`。分别断言六个名称精确相等，未认证得 401，两账号并发回调得到各自的 principal/tenant。记录红测。
- [x] 将认证入口挂在平台同源 `/api/mcp`，使用无会话或逐请求认证的 Streamable HTTP。仅投影可信身份到工具执行作用域，结束后释放；输出和示例不含令牌。把 schema 作为测试和运行时共用资源（从 api/mcp 打入对应构建产物），并同步说明单用户 Agent 的只读接入边界。
- [x] 用 TCP 端口上的 SDK 客户端实际完成 initialize、initialized 和 tools/list。交付下游可复制的合成样例：生产/测试两环境、两个不同 buildId、QUERY、EXPLAIN、零行、403 和发布切换。声明稳定业务码 `DEPLOYMENT_CHANGED`，客户端据此决定是否重解析。
- [x] 从产品根目录运行下方定向命令，选择 MetricMcpProtocolTest。P1 的交接判据为协议发现与 schema 示例通过，业务 handler 的真实结果由后续任务验收。

## P2　按环境发现生效构建

**文件**　新增 metric-app 的 `src/main/java/com/metricplatform/catalog/QueryEnvironmentResolver.java` 和对应 `src/test/java/com/metricplatform/catalog/QueryEnvironmentResolverTest.java`；复用 environment/EnvironmentService.java、catalog/DeployedAssets.java、catalog/OntologyBindingService.java 的既有生效目标逻辑。新增 `mcp/MetricMcpTools.java` 于 metric-app 的 `src/main/java/com/metricplatform` 下作为六工具的业务处理入口。

- [x] 测试 `listsPartialAvailability`：同一租户三个环境分别返回 READY、UNDEPLOYED、UNAVAILABLE；来源故障不会把前者清空。两个同时生效的目标视作 UNAVAILABLE。另测不同租户的环境及构建不能互换。
- [x] 提供 `list() -> 环境摘要列表` 和 `resolve(environmentId, expectedBuildId?) -> scope`。通过登录租户的已知目标校验实际部署和构建归属；没有目标和读取失败分别返回。时区从生效构建快照读取。查询时重新解析，列表中的 activeBuildId 只供界面显示。
- [x] 接通 `list_query_environments({})`，验证四个返回字段 environmentId/name/state/activeBuildId；在环境 A 提交 B 的 expectedBuildId 得业务错误，验证失败前后均不调用数据查询。
- [x] 运行 QueryEnvironmentResolverTest、DeploymentSwitchTest、OntologyBindingServiceTest，确认提取共用逻辑后原有行为通过。

## P3　交付三个发现工具

**文件**　扩展上一步的 MetricMcpTools.java；查阅 catalog/api/PublishedCatalogController.java、catalog/api/AssetAccessController.java 和 catalog/AssetAccessService.java。按需将已有的含授权应用操作提取为公用方法供两个入口调用。新增 `src/test/java/com/metricplatform/mcp/MetricMcpDiscoveryTest.java`。

- [x] 建立三组失败测试：同名指标精确读取带 queryNameUnique=false；跨构建续页拒绝；两个指标只返回共同维度且原始 granted、operators、granularities 保真。
- [x] 接通 `search_metrics(environmentId,expectedBuildId?,keyword,cursor?,limit?)` 投影 queryName、label、description；续页要求原作用域和构建，首次默认 20 条。
- [x] 接通 `get_metric_definition(environmentId,expectedBuildId,resourceId)`，用精确查找核对类型和唯一性，用固定构建原生资源投影定义；缺失单位、公式等为 null。接通 `list_metric_dimensions(environmentId,expectedBuildId,metrics)`，输入使用查询名，保留选项所属模型、可用粒度与授权。
- [x] 在发布切换时检查返回 scope/实际构建，返回 DEPLOYMENT_CHANGED。运行 MetricMcpDiscoveryTest、TenantAssetAccessTest、BuildApiContractTest。把真实协议成功样例与 P1 schema 比对。

## P4　取维度值、执行查询及供应方验收

**文件**　修改 MetricMcpTools.java、query/api/QueryController.java、query/QueryService.java；现有控制器的 tenantBuild、请求校验、AssetAccessService.check 及 userId 审计以单一受权入口复用。新增 `src/test/java/com/metricplatform/mcp/MetricMcpQueryTest.java`，扩展 P1 协议测试。

- [x] 测试 `deniedAfterDiscoveryDoesNotQuery` 和 `retainsNativeValueTypes`：授权撤销后无引擎查询；DIMENSION_VALUES 保留原始代码、null 和精度。分别断言上游凭据失败保留业务错误，固定账号无权返回 FORBIDDEN。
- [x] 接通 `list_dimension_values` 及 `query_metrics`，严格区分 DIMENSION_VALUES、QUERY、EXPLAIN 的平台请求；保留 shared/bound 分组、类型化过滤与排序。QUERY 回显 appliedQuery、normalizedTimeRange、resultTruncated；EXPLAIN 返回 sql；scope 与提交、返回的构建一致。测试在查询前后部署切换时返回明确状态，丢弃失效结果。
- [x] 验证空行、截断、显式绑定、两种查询模式、审计固定账号。通过已启动的远程 MCP 使用合成数据完整走六项工具。额外运行已有 stdio 回归以防两套同名 query_metrics 契约意外混用。
- [x] 按 README 从产品根目录执行定向和完整后端验证，在 `mcp/` 执行 stdio 回归；交付通过验证的远程 schema、样例、平台 URL 配置说明和两环境联调方法。完成计划后单独提交，建议消息 `feat: 提供按环境授权的只读指标 MCP 服务`。

## 验证命令及交接

定向命令（将 -Dtest 换成该任务列出的测试类），对应结果为选中用例运行且 failures/errors 为 0。

```powershell
mvn -f backend/pom.xml -B -pl metric-app -am '-Dtest=MetricMcpProtocolTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
mvn -B verify
```

在 mcp/ 中执行 `uv run --frozen pytest -q`。P1 的 schema 与样例即可供 data-agent 离线开发；P4 实际开户授权并准备两个可查询环境后，双方执行真服务联调。平台仅按请求中的环境执行，用户切换所选环境时不变更已经受理的调用。

## 验证记录

- 官方 Java MCP SDK 固定为 2.2.0。TCP 握手协商 2025-11-25，发现六个只读工具。两名账号并发调用时分别保留各自身份和租户。
- 八个相关测试类共 46 项，失败及错误均为 0，已有本体测试跳过 1 项。TCP 测试通过实际 Servlet、安全链和业务处理器核对十份合成回执，另覆盖共享与逐指标绑定、排序和显式 null 过滤值。独立 stdio 回归 24 项通过，1 项可选 Inspector 测试跳过。
- 在两个已部署环境中，固定只读账号完成六项远程工具调用，包括维度值、QUERY 和 EXPLAIN。联调覆盖取数受阻期间切换环境、下一轮查询新环境，以及撤销授权后的拒绝取数。联调暴露的可选 grain 回显问题已修复；嵌套维度绑定采用同一投影，保留结果行和过滤值中的 null。
- 默认 `mvn -B verify` 在 metric-engine 的既有格式差异处停止，涉及 `HttpEnvironmentBuildGateway.java` 和 `HttpBuildGatewayTest.java`。本次变更的 Java 文件单独执行 Spotless，完整测试复验将每个测试连接池限制为四个连接，避免多个 Spring 测试上下文占满容器 PostgreSQL 的连接数。
- 2026-11-28 的完整 Maven reactor 复验通过。持久化、引擎和应用模块分别报告 23、59 和 174 项，合计 256 项，失败和错误均为 0，已有条件测试跳过 2 项。Spotless 覆盖本次变更的全部 12 个 Java 文件。
