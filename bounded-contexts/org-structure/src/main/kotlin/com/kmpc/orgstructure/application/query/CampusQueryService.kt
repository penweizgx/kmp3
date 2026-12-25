package com.kmpc.orgstructure.application.query

import com.kmpc.contracts.vo.SchoolStage
import com.kmpc.orgstructure.domain.orgnode.CampusBriefView
import com.kmpc.orgstructure.domain.orgnode.CampusListReader
import com.kmpc.orgstructure.domain.orgnode.InvalidCampusStageException

/**
 * 校区查询服务（读模型 RM2 `CampusBriefView`，端点 T5 `GET /api/org/campuses`）。
 *
 * ## 为什么单独一个查询服务，而不是加进 [StructureQueryService]
 *
 * 两者回答的问题不同：`StructureQueryService` 是**组织节点通用**读写装配（节点名称/类型/所属单位/
 * 全路径，被 OHS 端口与组织页共用），本服务只回答"校区清单 + 学段"这一件事，
 * 是前端**校区下拉与年级域**的唯一数据源（`docs/ddd-modeling-v4/clazz/api.md` §3.5）。
 * 各自演进（校区侧还要补 `keyword`/`stage` 过滤、将来可能补分页）时不该互相牵动。
 *
 * ## 只做两件事
 *
 * 1. 把 HTTP 传来的 `stage` 原始值**解析一次**（不合法即 `90001`，见 [ErrorCode.PARAM_INVALID]）；
 * 2. 把过滤条件原样交给端口。
 *
 * 装配（fullPath、`stage` 为空的存量校区）在适配器里完成：本层不认识表结构，
 * 也不该把"校区是顶层单位 ⇒ 全路径 = 名字"这条规则复制第二遍（端口实现处的注释写了依据）。
 */
open class CampusQueryService(
    private val campuses: CampusListReader,
) {

    /**
     * 校区列表（按 `campusId` 升序，不分页）。
     *
     * @param keyword 名称 / 全路径模糊匹配；空白视为**不过滤**（前端清空输入框会传空串）
     * @param stage 学段过滤，原始提交值；不传 = 不过滤。
     *   取值不在枚举内 ⇒ `90001` + `data.fieldErrors.stage`（`docs/API.md` §3.3 / `api.md` §3.5
     *   的错误码口径一致）：这是"参数写错了"，重试无用，必须让调用方改参数。
     *   与 T12/T13 的非法取值**共用** [InvalidCampusStageException]，保证三处 400 的形状一致。
     */
    fun list(keyword: String?, stage: String?): List<CampusBriefView> {
        val normalizedKeyword = keyword?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedStage = stage?.trim()?.takeIf { it.isNotEmpty() }
        val parsedStage = normalizedStage?.let {
            SchoolStage.of(it) ?: throw InvalidCampusStageException(
                it,
                SchoolStage.entries.joinToString(" / ") { stageValue -> stageValue.name },
            )
        }
        return campuses.list(normalizedKeyword, parsedStage)
    }
}
