# 指标平台实施计划：统一资产发现与本体拓扑

> 执行时使用 superpowers:subagent-driven-development 或 superpowers:executing-plans，按任务复核。计划完成后在 metric-platform 单独提交一次。

**目标**　以固定普通账号，通过只读 MCP 浏览环境三类资产、核对使用权、查看直接本体关系，并继续使用已有类型化指标查询。

**架构与技术**　在 metric-app 现有安全链和 MCP Servlet 中增加三个工具，复用 Java 21、Spring Boot、MCP Java SDK、平台资产授权服务、Neo4j 本体存储端口及 dbt-service 网关。本文路径以产品仓库为基准；Java 文件名指所在模块下同名类。

**依据**　[跨产品设计](../../../../docs/superpowers/specs/2026-11-28-asset-discovery-and-query-design.md)；[原平台契约计划](2026-11-28-metric-qa-mcp-server.md)。本仓测试无需 data-agent 源码或运行实例。

## 约束与评审重点

原六工具及独立 stdio 契约继续服务已有业务；新增能力仅限登录租户和当前生效构建，实际取数由现有 QueryService 鉴权。Java、租户、OpenAPI、临时文件与独立构建遵守本仓 AGENTS.md。

1. 同名且仅一项获权的指标不能因筛选变为唯一（P2）。
2. 游标不得跨账号、构建、图版本或筛选复用；授权在翻页中途可以变化（P2、P3）。
3. 图的隐藏端点、属性和数量不能经关系或精确 ID 泄露（P3）。
4. 图已编辑但部署未变、部署已切换但图未编辑，应返回不同诊断（P3）。
5. 目录浏览和 SQL 取数路径独立；目录看得到、维度被撤权时仍须在执行边界拒绝（P4）。

## P1　冻结三工具契约并向客户端交付样例

**接口及文件**　api/mcp/metric-qa.json、api/mcp/examples.json、api/openapi.yaml、metric-app 的 MetricMcpServer.java、MetricMcpTools.java 和 MetricMcpProtocolTest.java。线上的传输入口仍是 /api/mcp；OpenAPI 记录传输和授权差异，业务 schema 由 api/mcp 发布。

- [x] 先写协议测试 `discoversSixLegacyAndThreeDiscoveryTools`。断言 `assertThat(names).hasSize(9)`，新增名称恰为 search_assets、list_ontology_objects、get_ontology_topology，旧六项的输入/输出 schema 与已发布快照一致。先运行 P1 定向测试，记录缺失工具失败。
- [x] 按设计第 2 节实现输入/输出 schema、注册和错误投影。图 revision 独立于 buildId，参数不接受账号或租户。成功与错误都保持现有 MCP 输出形态。
- [x] 每个新工具交付正常、空页样例；另含同名未登记指标、维度归属、两条同端点不同角色边、隐藏端点、旧 revision、旧 build、错误游标样例。样例使用合成标识，可由消费仓原样复制。通过真实 TCP 握手、tools/list 及 schema 验证后允许 A1 接入。

## P2　实现三类目录与实时授权分页

**接口及文件**　新增 metric-app 的 catalog/AssetDiscoveryService.java，提供 `search(scope, assetTypes, keyword, access, limit, cursor) → AssetPage`；在 MetricMcpTools 分派。沿用 QueryEnvironmentResolver、DeployedAssets、AssetAccessService、TenantAssets 与 metric-core 的 AssetGrantRepository；查询门户已有 REST 行为保持兼容。测试放在 metric-app 的 mcp/AssetDiscoveryTest.java。

- [x] 构造 METRIC、DATASET、两个同名但归属不同的业务维度，以及两个同 queryName、不同 resourceId 的原生指标。测无关键词返回三类、单类分页、含空白关键字、中文标签、译名无匹配、无说明为 null。先在旧实现观察无目录能力的失败。
- [x] 实现按构建汇合目录与当前账号成员。以原生节点全集计算指标唯一性，以平台登记的语义模型与维度身份生成维度条目；DATASET 使用已发布模型。授权缺失使用设计约定，原生重名指标两项均可分别用于定义读取。批量读取目录和账号成员，避免按每行试查或逐指标调用查询引擎。
- [x] 在过滤后稳定排序并按最后展示键续读，给 TenantAssets 的游标作用域加入 principal、工具、构建与规范化条件。测试 `QUERYABLE` 排除冲突指标、第二页前撤权即时消失、非授权元数据信息按租户既有目录规则展示。混用另一账号、环境或筛选的游标必须失败。
- [x] 运行 AssetDiscoveryTest、MetricMcpDiscoveryTest、QueryEnvironmentResolverTest；通过真实 MCP 工具验证空页与实际响应 schema，确认定义工具接受 search_assets 返回的原生 resourceId。

## P3　为普通账号提供授权后的本体对象与关系

**接口及文件**　新增 metric-app 的 ontology/OntologyDiscoveryService.java，提供 `listObjects(scope, expectedRevision, keyword, limit, cursor)` 与 `topology(scope, expectedRevision, objectId, targetObjectId, limit, cursor)`。复用 OntologyStore、OntologyContracts、OntologyBindingService 的报告读取逻辑及 AssetGrantRepository；保留 OntologyService 的编辑和管理端身份边界。测试为 mcp/OntologyDiscoveryTest.java，并回归 ontology/api/OntologyControllerTest.java。

- [x] 测试图含订单、客户、未授权供应商、自环及两条不同角色的订单→客户边。断言可见列表恰有前两对象，关系有两条独立 relationId，自环只出现一次，按不可见 ID 与随机 ID 查询的错误一致，空直接关系为成功空页。
- [x] 先取得可信租户、当前环境及生效构建授权，裁剪对象与双端可见的边，再过滤、排序和分页。按对象与关系 ID 提供稳定顺序。投影业务属性名、方向、基数和绑定状态；省略后台物理观测细节。提取仅查有效已保存报告的入口：现有 OntologyBindingService.check 即使 refresh=false，缓存未命中时仍可能探查并保存。MCP 缺少合适报告时给 UNVERIFIED，测试断言零物理探查、零报告写入。图库或授权依赖故障与空结果分别处理。
- [x] 测试授权在两页间被撤、相同 revision 下切构建、相同构建下改 revision，以及协议输出 schema。断言旧图游标无法读到另一个图或环境的数据；返回前复查范围，出现换版丢弃该次回执。管理接口普通账号仍被拒绝，普通账号经 MCP 只能读取裁剪结果。
- [x] 运行 P3 定向测试及现有 EnvironmentOntologyIntegrationTest；记录绑定证据为空、兼容与需修复的三类真实工具回执。

## P4　验证问数链路、兼容与交接

- [x] 扩展 MetricMcpProtocolTest、MetricMcpQueryTest，用新目录回执的 resourceId 完成定义读取；按查询名发现维度和类型化原值，然后发送公共设计第 4 节的 QueryRequest。断言真实处理器收到 `orderBy[0].direction=DESC`、`limit=3`，执行审计属于固定账号。把维度资产 UUID 充作 optionId 时应拒绝。
- [x] 在发现维度后撤权，即使先前页签发了可用标记也不能通过 query_metrics。模拟图库不可用，原目录、定义和合法查询仍通过。更新 README 的普通账号接入与发布次序。
- [x] 在产品根运行下列命令。分任务时将 -Dtest 替换为对应测试类名。预期各目标测试确有执行，failures/errors 为 0。完整验证和现有 stdio 回归按 README 记录条件跳过或基线问题。

```powershell
mvn -f backend/pom.xml -B -pl metric-app -am '-Dtest=MetricMcpProtocolTest,AssetDiscoveryTest,OntologyDiscoveryTest,MetricMcpDiscoveryTest,MetricMcpQueryTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
mvn -B verify
```

- [x] 交付九项工具 schema 及合成样例、带两个 READY 环境的联调平台、普通账号及可撤销的渠道/数据集授权，由双方执行设计 A–D 验收。真实账号和凭据通过隔离环境注入。完成后检查本仓及根仓状态，按该计划范围提交一次，建议消息 `feat: 提供统一资产目录与授权本体拓扑`。


## 平台验证记录（2026-11-28）

- 旧服务的 TCP 工具清单测试先报期望 9 项、实际 6 项。新服务通过 SDK 的 initialize、tools/list 和 tools/call，20 条发布样例均核对兼容文本；成功样例同时核对结构化回执及输出 schema。原六项工具的 schema 与原十条样例逐项和提交 `85cde17` 对比一致。
- P4 指定五个测试类运行 21 项，全部通过。真实 TCP 查询通过授权服务和查询处理器校验 `net_sales`、`sales_region=EAST`、渠道分组、降序和前三，成功查询记录到固定普通账号。撤销渠道授权及以资产 UUID 冒用查询选项均返回 `FORBIDDEN`。
- 可见订单与客户之间按真实关系 ID 返回两个角色。仅当前构建和图版本的已保存证据参与展示，未核实、兼容与需修复三种状态均已核对。隐藏边的临时故障不会改变可见边的状态，空页的绑定构建为 null。图库故障时指标发现、定义、维度、维值和查询仍可完成。
- 独立 stdio 测试 24 项通过。额外的 MCP Inspector 对照用例因未设置 `MCP_INSPECTOR_ENTRY` 跳过。
- 默认 `mvn -B verify` 在 metric-engine 的 `HttpEnvironmentBuildGateway.java` 和 `HttpBuildGatewayTest.java` 原有 Spotless 格式检查处停止。另行检查 metric-app 也发现既有的 `BuildHistoryController.java` 和 `DeploymentSwitchTest.java` 格式差异。本次涉及的 12 个 Java 文件通过限定范围的 Spotless 检查。
- 执行 `mvn -B -Dspotless.check.skip=true verify` 后六个 reactor 项全部成功，测试共 264 项，失败和错误均为 0，跳过 2 项。完整后端构建生成的可执行 jar 已提供给隔离环境联调。
