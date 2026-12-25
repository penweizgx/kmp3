package com.kmpc.orgstructure.application.query

import com.kmpc.contracts.vo.OrgNodeType
import com.kmpc.orgstructure.domain.orgnode.InvalidOrgNodeTypeException
import com.kmpc.orgstructure.domain.orgnode.OrgNodeBriefView
import com.kmpc.orgstructure.domain.orgnode.OrgNodeListReader

/**
 * 组织节点枚举查询服务（RM5 / T17 / UC-Q2）：解析 `type` 并委托 [OrgNodeListReader]。
 * `parentId` 存在性校验与全路径拼接均在适配器单次查询内完成。
 * 详见 `docs/backend/design-notes/org-structure.md#orgnodequeryservicekt`。
 */
open class OrgNodeQueryService(
    private val nodes: OrgNodeListReader,
) {

    /**
     * 按 `nodeId` 升序枚举组织节点（不分页）；`parentId` 与 `type` 独立过滤。
     * 不传或全空白 `type` 视为不过滤；非法 `type` 抛 `90001`，非法 `parentId` 由端口抛 `20001`。
     * 参数组合表见 `docs/backend/design-notes/org-structure.md#orgnodequeryservicekt`。
     */
    fun list(parentId: Long?, type: String?): List<OrgNodeBriefView> {
        val normalizedType = type?.trim()?.takeIf { it.isNotEmpty() }
        val parsedType = normalizedType?.let { submitted ->
            val parsed = OrgNodeType.of(submitted)
            if (parsed == null || parsed !in LISTABLE_TYPES) {
                throw InvalidOrgNodeTypeException(
                    submitted,
                    LISTABLE_TYPES.joinToString(" / ") { nodeType -> nodeType.name },
                )
            }
            parsed
        }
        return nodes.list(parentId, parsedType)
    }

    private companion object {

        /**
         * 可枚举的节点类型 = **`t_org_node` 表里真实存在的类型**。
         *
         * `CLAZZ` 刻意不在其中：它是跨上下文的 id 分类值，班级不在组织节点表里
         * （见 `OrgNodeType.CLAZZ` 的 KDoc），班级清单是 T7 `GET /api/org/clazzes`。
         * 把它列进来会让"这个端点不回答班级问题"被读成"这个租户没有班级"
         * （详见 [InvalidOrgNodeTypeException] 的 KDoc）。
         *
         * 用集合而不是 `when (type)`：这里的语义是"取值域"，不是"分支处理"，
         * 而集合同时被用来生成给调用方看的可选值清单（两者必须是同一份，免得清单与判定漂移）。
         */
        val LISTABLE_TYPES: List<OrgNodeType> = listOf(
            OrgNodeType.HQ,
            OrgNodeType.CAMPUS,
            OrgNodeType.DEPARTMENT,
        )
    }
}
