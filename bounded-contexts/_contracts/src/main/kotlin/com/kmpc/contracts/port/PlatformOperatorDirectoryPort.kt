package com.kmpc.contracts.port

/**
 * 平台运营身份目录端口（identity-access 消费）：判定账号是否为平台运营及所持平台角色。
 * 严格 fail-closed 纪律与权限码分工见 `docs/backend/design-notes/contracts.md` §1.5。
 */
interface PlatformOperatorDirectoryPort {

    /**
     * 账号 → 平台运营 id；**不是运营（或目录未实现）返回 `null`**。
     *
     * `null` 是 fail-closed 的载体：调用方必须把"查不到"与"查到了但不是运营"
     * 当作**同一个拒绝理由**处理（都返回 403），而不是"查不到就放行"。
     */
    fun operatorIdOf(accountId: Long): Long?

    /**
     * 该运营是否持有指定平台角色/权限。
     *
     * 目录未实现时恒返回 `false`（fail-closed）。调用方**不应**把本方法的结果
     * 与 [operatorIdOf] 的 null 判定混为一谈：前者答"能不能做这件事"，后者答"他是不是运营"。
     */
    fun hasPlatformRole(operatorId: Long, roleCode: String): Boolean
}
