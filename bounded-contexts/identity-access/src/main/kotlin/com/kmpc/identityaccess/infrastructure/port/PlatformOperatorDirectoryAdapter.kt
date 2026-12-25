package com.kmpc.identityaccess.infrastructure.port

import com.kmpc.contracts.port.PlatformOperatorDirectoryPort
import com.kmpc.identityaccess.application.platform.PlatformAccessService

/**
 * `PlatformOperatorDirectoryPort` 真实实现（fail-closed，数据源为 [PlatformAccessService]）。
 * `operatorId` 映射为稳定的 `accountId`（避免授权行撤销重授后代理 id 变更）。
 * 详见 `docs/backend/design-notes/identity-access.md`。
 */
class PlatformOperatorDirectoryAdapter(
    private val platformAccess: PlatformAccessService,
) : PlatformOperatorDirectoryPort {

    override fun operatorIdOf(accountId: Long): Long? =
        if (platformAccess.isOperator(accountId)) accountId else null

    override fun hasPlatformRole(operatorId: Long, roleCode: String): Boolean =
        platformAccess.hasPlatformRole(operatorId, roleCode)
}
