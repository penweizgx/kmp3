/**
 * 对外 HTTP 契约的**翻译层**：统一返回体的异常映射（全局 advice）与它的自动装配。
 *
 * ## 为什么单独成模块，而不是写在组合根里
 *
 * 改造时第一版把 advice 放在 `app/kmp3-app`（组合根）——"横切设施放组合根"看起来最自然，
 * 但立刻踩到两个坑：
 *
 * 1. **模块级 IT 的上下文里没有 advice**：`identity-access` 等模块的测试应用只装配本模块，
 *    业务异常于是以 `ServletException` 冒到 MockMvc（原本断言 409/401 的用例全红）。
 *    这些用例测的正是模块对外契约，不该因为"翻译层在组合根"而失去覆盖；
 * 2. 每个上下文都要重新写一遍自己的 advice 才能自测——那正是本次要消灭的东西。
 *
 * 放在 `platform/` 下、由各上下文与组合根共同依赖，与 `platform-persistence`
 * （JPA 基座）和 `platform-outbox`（发件箱）是同一个层次的东西：**所有上下文共享的技术基座**。
 *
 * ## 依赖方向
 *
 * `platform-web` → `_contracts`（统一返回体与错误码目录）→ `platform-domain`，
 * 以及 `platform-web` → `platform-persistence`（`TenantContextMissingException` 的映射）。
 * 都是单向的：上下文依赖本模块，本模块不依赖任何上下文——否则"统一"会退化成"某个上下文说了算"。
 */
dependencies {
    implementation(project(":bounded-contexts:_contracts"))
    implementation(project(":platform:platform-persistence"))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    // 只为映射 `AccessDeniedException` / `AuthenticationException`：`@PreAuthorize` 的拒绝
    // 是在**方法拦截器**里抛的，会先落到本模块的 advice，而不是安全链的拒绝处理器。
    // 不引这个依赖时，那条路径会被 advice 的兜底 handler 吞成 500（实测踩过）。
    implementation("org.springframework.security:spring-security-core")
    // 只为映射 `ConstraintViolationException`（`@Validated` + 参数约束）。
    // 不引它时那条路径会掉进兜底 handler 变成 500——实测踩过。
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-autoconfigure")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property")
    }
}
