rootProject.name = "kmp3"

include(
    ":platform:platform-domain",
    ":platform:platform-persistence",
    ":platform:platform-outbox",
    ":platform:platform-web",
    ":platform:platform-test-support",
    ":platform:platform-architecture-test",
    // 限界上下文：每上下文一个 Gradle 模块，内部四层用包分（见 docs/adr/0006）
    ":bounded-contexts:_contracts",
    ":bounded-contexts:platform-tenant",
    ":bounded-contexts:org-structure",
    ":bounded-contexts:identity-access",
    ":bounded-contexts:staffing",
    ":bounded-contexts:enrollment",
    ":bounded-contexts:attendance",
    ":bounded-contexts:billing",
    ":bounded-contexts:dictionary",
    ":bounded-contexts:access-log",
    ":app:kmp3-app",
)
