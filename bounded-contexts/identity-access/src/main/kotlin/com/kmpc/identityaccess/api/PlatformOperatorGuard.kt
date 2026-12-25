package com.kmpc.identityaccess.api

import com.kmpc.contracts.port.PlatformOperatorDirectoryPort
import com.kmpc.contracts.security.AccountPrincipal
import org.springframework.security.access.AccessDeniedException

/**
 * 总控侧端点的**平台身份守卫**（2026-11-04 抽取，PC1~PC4 与 MC1 共用）。
 *
 * ## 为什么是"身份判定"而不是 `@PreAuthorize`
 *
 * 平台层权限码 `platform:role-template:manage`（`domain-commands.md` §1.4）今天**不在资源目录里**
 * （SD-3）：`BindablePermissions` 只允许绑定目录里真实存在的码，因此声明
 * `@PreAuthorize("hasAuthority('platform:role-template:manage')")` 等于"看起来接线了、实际谁都进不来"。
 * 总控侧的门因此只用 [PlatformOperatorDirectoryPort] 的身份判定把住。
 *
 * ## 为什么方法里要传 `deniedMessage`（而不是守卫自己给一句通用文案）
 *
 * 两个使用方的拒因**不同且都需要可操作**：模板 CRUD 是"你不是平台管理员"，
 * 存量迁移是"这条路径不该日常使用，请走配置驱动 runner"。文案是排障信息的一部分，
 * 由使用方给最准确；守卫只负责**判定口径与 fail-closed 语义**这一件事。
 *
 * ## fail-closed 的两层含义
 *
 * `operatorIdOf == null`（账号没有平台身份）与 `hasPlatformRole == false`（有身份但没有该角色）
 * **合并成同一个拒因**：区分它们等于给攻击者一个"这个账号是不是平台运营"的枚举边信道。
 *
 * 该类是 `internal`：它只服务于本上下文的 api 包，不是对外契约。
 */
internal class PlatformOperatorGuard(private val operators: PlatformOperatorDirectoryPort) {

    /**
     * 要求 [principal] 是持有 [PLATFORM_ROLE_TEMPLATE_MANAGE] 的平台管理员。
     *
     * @throws AccessDeniedException 不是平台管理员（全局 advice 映射为 403 `ACCESS_DENIED`）。
     */
    fun requireOperator(principal: AccountPrincipal, deniedMessage: String) {
        val operatorId = operators.operatorIdOf(principal.accountId)
        val allowed = operatorId != null && operators.hasPlatformRole(operatorId, PLATFORM_ROLE_TEMPLATE_MANAGE)
        if (!allowed) {
            throw AccessDeniedException(deniedMessage)
        }
    }

    companion object {

        /**
         * 判定所需的平台角色/权限标识（`domain-commands.md` §1.4 的 `platform:role-template:manage`）。
         *
         * 它**不是**资源目录里的权限码：它只是传给身份端口的一个角色标识。
         * `PlatformAccessService.hasPlatformRole` 的判定是"持有 `platform-admin`（伞角色）
         * **或**精确匹配这个 code"——因此今天持有 `platform-admin` 的平台管理员就能通过，
         * 而将来这个 code 真进目录时调用方**不需要改代码**。
         */
        const val PLATFORM_ROLE_TEMPLATE_MANAGE = "platform:role-template:manage"
    }
}
