package com.kmpc.identityaccess.application.port

import com.kmpc.contracts.vo.ResourceNode

/**
 * 资源树的**持久化读取**端口（只读）。
 *
 * ## 为什么它存在（而不是让查询服务直接用 EntityManager）
 *
 * 六边形分层要求 application 不得依赖 infrastructure（ArchUnit 强制）。建树与剪枝是
 * **业务规则**（"看不到没权限的菜单"），因此必须在 application；而"从 `p_resource` 读行"
 * 是基础设施细节，必须留在 infrastructure。端口就是这条分界。
 *
 * ## 只读
 *
 * **没有任何写方法**：写入由 `PermissionResourceRegistrar` 走原生 JDBC（理由见该类 KDoc——
 * 它要在 JPA/EntityManager 之前探测表是否存在）。把写方法加到这里会诱导出第二条写路径，
 * 而"表里的内容由代码声明决定"这条口径必须只有一处落点。
 */
interface ResourceRepository {

    /**
     * 全部**未退役**的资源节点（扁平清单，`children` 恒为空——建树由调用方做）。
     *
     * @param tenantOnly true = 只取租户层（`tier = TENANT`）；false = 含平台层
     */
    fun findAll(tenantOnly: Boolean): List<ResourceNode>
}
