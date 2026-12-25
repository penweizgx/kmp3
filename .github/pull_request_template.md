## 变更内容与理由

<!-- 说清"改了什么"与"为什么必须这么改"；若涉及已接受的 ADR，请指明是遵守还是修订它 -->

## 关联

- 重构计划条目：Phase ___ / 任务 ___
- ADR：<!-- docs/adr/000X-....md，若无则写"无" -->

## 测试

- [ ] 新增/修改了覆盖该行为的测试（说明用例名）
- [ ] 本地执行 `./gradlew clean build` 全绿（含架构守卫与依赖禁令）
- [ ] 行为变更已在测试中钉住（不是"手工验证过"）
- [ ] 若涉及表结构：更新了模版表 schema 脚本，并执行了
      `./gradlew :platform:platform-test-support:purgeTestSchema` 后重跑测试

## 文档

- [ ] `docs/CHANGELOG.md` 已更新
- [ ] 相关文档的状态列/进度已同步（`docs/README.md`、`docs/REFACTORING_PLAN.md`）
- [ ] 接口变更时更新了 OpenAPI 文档

## 风险与后续

<!-- 有意留下的债务、未覆盖的边界、需要后续阶段处理的事项 -->
