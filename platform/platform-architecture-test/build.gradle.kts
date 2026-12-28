// 架构守卫模块（Phase 0.6）。
//
// 为什么独立成模块：ArchUnit 需要**所有被测模块的字节码**在类路径上，
// 塞进业务模块会把平台实现细节拖进它们的测试范围；独立后 CI 也能单独跑这一个 job。
// 新增限界上下文时，在这里追加对应的 `testImplementation(project(":bounded-contexts:xxx"))`，
// 否则该上下文的代码不会被任何架构规则扫描（有专门的"非空跑"守护用例盯着这一点）。
dependencies {
    testImplementation("com.tngtech.archunit:archunit-junit5:1.5.0")
    testImplementation("org.springframework.boot:spring-boot-starter-test")

    // 被测字节码：平台基座 + 组合根
    testImplementation(project(":platform:platform-domain"))
    testImplementation(project(":platform:platform-persistence"))
    testImplementation(project(":platform:platform-outbox"))
    testImplementation(project(":platform:platform-web"))
    testImplementation(project(":app:kmp3-app"))

    // 被测字节码：限界上下文（新增上下文必须在此接线，否则分层/隔离规则不覆盖它；
    // ImportSanityTest 会以"目录已登记但类不在扫描范围"的形式让 CI 变红）
    testImplementation(project(":bounded-contexts:_contracts"))
    testImplementation(project(":bounded-contexts:platform-tenant"))
    testImplementation(project(":bounded-contexts:org-structure"))
    testImplementation(project(":bounded-contexts:identity-access"))
    testImplementation(project(":bounded-contexts:staffing"))
    testImplementation(project(":bounded-contexts:enrollment"))
    testImplementation(project(":bounded-contexts:attendance"))
    testImplementation(project(":bounded-contexts:billing"))
    testImplementation(project(":bounded-contexts:dictionary"))
    testImplementation(project(":bounded-contexts:access-log"))
}
