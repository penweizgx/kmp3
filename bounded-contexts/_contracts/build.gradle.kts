/**
 * 跨上下文契约模块（REFACTORING_PLAN §2.2 补充、ADR-0006）。
 *
 * 为什么独立成模块：依赖方向必须是「消费方 → `_contracts` ← 供应方」。
 * 端口接口定义在**消费方**（V2 文档约定 1），但接口要能在编译期被供应方实现，
 * 就必须有一个双方都依赖的模块；否则消费方只能依赖供应方模块，
 * 跨上下文就从"经契约解耦"退化成"直接耦合"。
 *
 * **本模块只放四类东西**（越界即是架构退化）：
 * 1. 跨上下文集成事件的**负载**；
 * 2. 跨上下文**端口接口**；
 * 3. 跨边界传递的**值对象快照**；
 * 4. **对外 HTTP 契约类型**（`api` 包：`ApiResponse` / `ErrorCode` / `BizException`）。
 *    这一类是 2026-09-18「统一返回体」改造加进来的：错误码目录必须**所有上下文共用一份**
 *    （否则"同一件事在两处措辞不同"永远发现不了），而各上下文都依赖本模块，
 *    放这里才不会出现"某个上下文依赖另一个上下文"的横向耦合。它同样是纯 Kotlin、无框架依赖
 *    （`httpStatus` 用 `Int` 而不是 Spring 的 `HttpStatus`，就是为了守住这条）。
 *
 * 禁止放：聚合实体、领域服务、业务规则、任何形式的可变状态。
 * 这条禁令由 `platform-architecture-test` 的 ArchUnit 规则强制（`_contracts` 不得含 `@Entity`）。
 *
 * 依赖限制：只依赖 `platform-domain`（事件契约），**不依赖任何限界上下文模块**，
 * 也不依赖持久化/发件箱实现——契约必须能脱离实现独立演进。
 */
dependencies {
    api(project(":platform:platform-domain"))
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property")
    }
}
