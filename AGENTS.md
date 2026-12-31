# KMP 后端

跨工程任务及交互升级 V1 按[工作区规则](../AGENTS.md)协调。

按任务读取相关章节，不通读历史资料：任务导航见 [文档与任务入口](../docs/backend/README.md)；模块与现行设计见 [docs/MODULES.md](../docs/backend/MODULES.md)；结构、编码与协作见 [docs/CONTRIBUTING.md](../docs/backend/CONTRIBUTING.md)；接口以 [docs/API.md](../docs/backend/API.md) 为权威；本地启动、环境变量、MySQL 与运维排查见 [docs/RUNBOOK.md](../docs/backend/RUNBOOK.md)（本机联调启停优先使用 `scripts/dev-server.sh start|status|logs|stop`）。

## 工程与质量

- 只使用 `./gradlew`。按影响范围运行定向测试，代码交付前串行执行一次 `./gradlew clean build`。纯文档改动检查链接与差异即可。完整口径见 [docs/TESTING.md](../docs/backend/TESTING.md) 和 [docs/CI.md](../docs/backend/CI.md)。
- Kotlin、4 空格；领域层禁止 Spring；新增模块必须接线 `platform/platform-architecture-test`。
- 新增或修订领域模型使用 `ddd-modeling` skill；聚合、事件和读模型按业务不变量设计，复杂度或性能代价明显时记录取舍并沟通。
- HTTP 只用 GET/POST：GET 只读，POST 写入；租户不在令牌内，租户请求使用 `X-Tenant-Id`，平台端点按 API 契约处理。
- 对外错误、校验与安全拒绝消息统一走 `platform-web` 国际化（`i18n/messages.properties`、`messages_en.properties`、`messages_ko.properties` 及 `ApiMessageResolver`，新增语言与维护清单见 [docs/I18N.md](../docs/backend/I18N.md)）：新增或调整 `ErrorCode`、自定义 `BizException`、`requireInvariant`、`@Valid` 校验或安全过滤器提示时，必须同步维护三语资源包（带上下文参数时使用 `messageKey`/`messageArgs`）并通过 `ApiMessageResolverTest` 完整性守卫，禁止向非中文请求泄漏裸中文。
- JPA 映射遵守 [ADR-0005](../docs/backend/adr/0005-kotlin-jpa-mapping.md)；可更新业务实体继承 `OptAuditedEntity`，主键规则及例外以该 ADR 为准。
- 独立租户库按 [ADR-0009](../docs/backend/adr/0009-tenant-database-isolation.md) 接线。`@TenantTable` 声明实体归属，平台和租户使用独立本地事务，原生 SQL 只访问当前库。
- 聚合状态与 Outbox 同事务落库；保留乐观锁与消费幂等约束。
- 数据库测试只用真实 MySQL，禁止 H2；保留号段、清场范围及同库测试串行规则以 [docs/TESTING.md](../docs/backend/TESTING.md) 为准。
- 严禁提交密钥或环境专属凭据；配置来自环境变量或未跟踪本地文件。

## 协作与文档

- 授权范围内自主推进。涉及未授权的重大业务或架构取舍时，说明影响与建议，仅暂停相关部分。涉及领域模型、架构或契约的设计变化先更新对应文档，再实现。
- 日常任务按模块索引读取现行方案；仅迁移或模型完整性审查回溯历史差异，复用已记录结论。未裁定的遗漏单独登记，不静默删减需求。
- 中文文档与中文 Conventional Commit；阶段完成更新变更日志及对应任务状态。现行领域设计位于 `docs/backend/ddd-modeling-v4/`，延期需求统一登记至 `docs/ROADMAP-DEFERRED.md`。
- 定位代码时，若 `.codegraph/` 存在且工具可用，优先 CodeGraph；不可用时使用定向搜索，避免重复索引或扫描全仓。文档与配置检查无需代码索引。
