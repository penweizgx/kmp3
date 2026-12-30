package com.kmpc.staffing.application

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode

/*
 * staffing 的应用层异常（**都带错误码**）。
 *
 * 2026-09-18 起本族继承 [BizException]：对外错误码、HTTP 状态码与默认文案由 [ErrorCode] 目录
 * 统一决定，本文件只保留"这个异常携带哪些字段"与"更具体的文案"。
 * 原先 api 层的 `StaffingExceptionHandler` 按**具体类型**推断 404/409 的映射表已删除：
 * 那是组合根 `GlobalExceptionHandler` 的职责——每个上下文各写一份映射，
 * 就会出现"同一件事在两处映射不一致"（staffing 给 400、org 给 409 正是这么来的）。
 *
 * 字段仍然保留：错误码回答"是什么错误"，字段回答"是哪个对象"，
 * 排查时后者才是能直接拿去查库的东西（`ErrorCode` 的 `msg` 做不到这点）。
 */

/** 员工不存在（[ErrorCode.EMPLOYEE_NOT_FOUND] ⇒ 404）。 */
class EmployeeNotFoundException(val employeeId: Long) :
    BizException(
        ErrorCode.EMPLOYEE_NOT_FOUND,
        "员工不存在：$employeeId",
        messageKey = "error.employee_not_found.detail",
        messageArgs = arrayOf(employeeId),
    )

/** 员工-账号关联不存在（[ErrorCode.EMPLOYEE_LINK_NOT_FOUND] ⇒ 404）。 */
class LinkNotFoundException(val employeeId: Long, val tenantId: Long) :
    BizException(
        ErrorCode.EMPLOYEE_LINK_NOT_FOUND,
        "员工 $employeeId 在租户 $tenantId 下没有有效账号关联",
        messageKey = "error.employee_link_not_found.detail",
        messageArgs = arrayOf(employeeId, tenantId),
    )

/**
 * 同账号同租户已有有效关联（不变量：同账号同租户**只能有一条有效**关联）。
 *
 * 应用层**预检查**给出这条友好报错，数据库唯一索引作并发兜底（两者必须同一语义）。
 */
class AccountAlreadyLinkedException(
    val accountId: Long,
    val tenantId: Long,
    /**
     * 冲突的那条关联指向的员工。
     *
     * **可空**是因为有两条路径抛出本异常：应用层预检查（知道是哪名员工）与
     * 数据库唯一索引的**并发兜底**（只知道撞了键，不知道对方是谁）。
     */
    val existingEmployeeId: Long?,
) : BizException(
    ErrorCode.ACCOUNT_ALREADY_LINKED,
    "账号 $accountId 在租户 $tenantId 下已有有效关联" +
        (existingEmployeeId?.let { "（员工 $it）" } ?: "（并发写入，详情见唯一索引冲突）") +
        "：请先解除原关联，再建立新的（历史关联会保留成已注销行）",
)

/** 同员工同租户已有有效关联（一个员工同一时刻只能被一个账号关联）。 */
class EmployeeAlreadyLinkedException(
    val employeeId: Long,
    /** 冲突的那条关联指向的账号；并发兜底路径下未知（见 [AccountAlreadyLinkedException.existingEmployeeId]）。 */
    val existingAccountId: Long?,
) : BizException(
    ErrorCode.EMPLOYEE_ALREADY_LINKED,
    "员工 $employeeId 已关联账号" +
        (existingAccountId?.let { " $it" } ?: "（并发写入，详情见唯一索引冲突）") +
        "：请先解除原关联",
)

/** 员工所属单位在组织树里不存在，或不是"单位"（总部/校区）。 */
class EmployeeUnitInvalidException(val unitId: Long, val detail: String) :
    BizException(ErrorCode.EMPLOYEE_UNIT_INVALID, "员工所属单位不合法：$detail（unitId=$unitId）")

/** 员工的下属部门/班级不合法（不存在、类型不对、或不属于该单位）。 */
class EmployeeSubNodeInvalidException(val nodeId: Long, val label: String, val detail: String) :
    BizException(ErrorCode.EMPLOYEE_SUB_NODE_INVALID, "员工${label}不合法：$detail（nodeId=$nodeId）")

/** 角色 code 在租户的角色目录里不存在。 */
class RoleCodeNotFoundException(val code: String) :
    BizException(
        ErrorCode.ROLE_CODE_NOT_FOUND,
        "角色 code 不存在：$code",
        messageKey = "error.role_code_not_found.detail",
        messageArgs = arrayOf(code),
    )

/**
 * 该角色是**内置派生角色**，不能手工授予。
 *
 * 三类教师角色（班主任 / 普通老师 / 生活老师）通过"加入班级"获得，
 * 手工 `/roles/grant` 传它们会被这条守卫拒绝（需求 6）。
 */
class RoleNotAssignableException(val code: String) :
    BizException(
        ErrorCode.ROLE_NOT_ASSIGNABLE,
        "角色「$code」是内置派生角色，不能手工授予：请通过「加入班级」的方式获取" +
            "（班主任 / 普通老师 / 生活老师三类角色由任教关系派生）",
        messageKey = "error.role_not_assignable.detail",
        messageArgs = arrayOf(code),
    )

/** 该手机号在本租户已被**其他员工**使用（员工手机号租户内唯一）。 */
class EmployeePhoneTakenException(val phone: String, val employeeId: Long?) :
    BizException(
        ErrorCode.EMPLOYEE_PHONE_TAKEN,
        "手机号 $phone 在本租户已被其他员工使用" +
            (employeeId?.let { "（本次建档的员工 $it）" } ?: "（并发写入，详情见唯一索引冲突）"),
    )

/**
 * 建档已超过 1 小时且员工未注销，不能彻底删除。
 *
 * 删除规则（需求 2）：建档 1 小时内可直接删除；超过 1 小时须先注销再彻底删除。
 */
class EmployeeDeleteWindowExpiredException(val employeeId: Long) :
    BizException(
        ErrorCode.EMPLOYEE_DELETE_WINDOW_EXPIRED,
        "员工 $employeeId 建档已超过 1 小时，须先注销（注销后状态可查询）才能彻底删除",
        messageKey = "error.employee_delete_window_expired.detail",
        messageArgs = arrayOf(employeeId),
    )

/** 该员工在此班级的**同类型任教段已存在且未结束**（同班同类型至多一条开放段）。 */
class TeachingAssignmentConflictException(
    val employeeId: Long,
    val clazzId: Long,
    val type: com.kmpc.contracts.vo.TeachingType,
) : BizException(
    ErrorCode.TEACHING_ASSIGNMENT_CONFLICT,
    "员工 $employeeId 在班级 $clazzId 已有未结束的「${type.displayName}」任教段：" +
        "如需调整请先解除，或指定其他类型",
)

/** 该员工在此班级**没有开放的同类型任教段**（无从解除）。 */
class TeachingAssignmentNotFoundException(
    val employeeId: Long,
    val clazzId: Long,
    val type: com.kmpc.contracts.vo.TeachingType,
) : BizException(
    ErrorCode.TEACHING_ASSIGNMENT_NOT_FOUND,
    "员工 $employeeId 在班级 $clazzId 没有生效中的「${type.displayName}」任教段",
)

/** 显式指定的账号不存在（收口 `docs/API.md` §3.9 登记的"传错 accountId 静默成功"缺陷）。 */
class AccountNotFoundException(val accountId: Long) :
    BizException(
        ErrorCode.EMPLOYEE_ACCOUNT_NOT_FOUND,
        "账号不存在：$accountId",
        messageKey = "error.employee_account_not_found.detail",
        messageArgs = arrayOf(accountId),
    )

/**
 * **班级任教名单**读侧的 `clazzId` 不合法（不存在 / 已逻辑删除）⇒ `400 + 90001`
 * + `data.fieldErrors.clazzId`（`UC-Q5` / F4-A，2026-10-05 维护者裁定）。
 *
 * ## 为什么是 `90001`（平台段的"参数校验失败"），而不是别的码
 *
 * - **不新增错误码**：本批的纪律是"不扩大契约面"，而"路径上给了一个不存在的班级 id"
 *   本来就属参数校验家族；
 * - **不用 `20002`**（org 段位的"班级不存在"）：那种码归 org 发——staffing 读侧发出 org 段位的码
 *   会让按段位做路由/归因的前端与排障工具错判归属；
 * - **不用 `30006`**（`EMPLOYEE_SUB_NODE_INVALID`）：它的语义是**写侧**的"你要挂的班级/部门不合法"，
 *   读侧套不上；
 * - **不用 `30001`**：那是"员工不存在"，本端点问的是班级。
 *
 * ## 为什么"响亮拒绝"而不是 `200 + []`
 *
 * 答 `200 + []` 时，一个**拼错的** `clazzId` 与"这个班真的还没有老师"在下游**完全同形**——
 * 界面显示"暂无任课教师"，没有任何人会发现 id 拼错了。这与本仓对"静默的错误答案"的
 * 一贯处置相反（先例：`GET /api/org/clazzes/{id}` → `20002`、`GET /api/staffing/employees/{id}` → `30001`）。
 *
 * `data.fieldErrors` 的形状与 `platform-web` 的字段级校验一致（`{"clazzId": "原因"}`）：
 * 前端据此把提示挂到"班级"这一项上，而不是弹一句泛化的"参数不合法"。
 */
class TeachingClazzInvalidException(val clazzId: Long) :
    BizException(
        ErrorCode.PARAM_INVALID,
        "参数校验失败：班级不存在：$clazzId（或已被删除）",
        data = mapOf("fieldErrors" to mapOf("clazzId" to "班级不存在（或已被删除）")),
    )
