package com.kmpc.dictionary.infrastructure.resource

import com.kmpc.contracts.port.ResourceCatalogPort
import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.contracts.vo.ResourceType

/**
 * 数据字典模块的资源树声明（平台基线管理 + 租户字典配置）。
 */
class DictionaryResourceCatalog : ResourceCatalogPort {

    override fun allResources(): List<ResourceNode> = listOf(
        // 平台层：数据字典基线管理
        ResourceNode(
            code = "platform.dictionary",
            type = ResourceType.MENU,
            parentCode = "platform",
            name = "数据字典基线",
            route = "/platform/dictionaries",
            component = "/platform/dictionary/index",
            sort = 50,
            permissionCode = "platform:dict:read",
            tier = PermissionTier.PLATFORM,
        ),
        ResourceNode(
            code = "platform.dictionary.manage",
            type = ResourceType.BUTTON,
            parentCode = "platform.dictionary",
            name = "维护平台字典基线",
            sort = 1,
            permissionCode = "platform:dict:manage",
            tier = PermissionTier.PLATFORM,
        ),
        // 租户层：租户字典配置
        ResourceNode(
            code = "dictionary",
            type = ResourceType.DIRECTORY,
            name = "数据字典",
            sort = 85,
        ),
        ResourceNode(
            code = "dictionary.config",
            type = ResourceType.MENU,
            parentCode = "dictionary",
            name = "字典配置",
            route = "/system/dictionaries",
            component = "/system/dictionary/index",
            sort = 1,
            permissionCode = "tenant:dict:read",
        ),
        ResourceNode(
            code = "dictionary.config.manage",
            type = ResourceType.BUTTON,
            parentCode = "dictionary.config",
            name = "维护租户字典配置",
            sort = 1,
            permissionCode = "tenant:dict:manage",
        ),
    )
}
