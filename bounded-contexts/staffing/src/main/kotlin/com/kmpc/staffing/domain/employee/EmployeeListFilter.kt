package com.kmpc.staffing.domain.employee

/**
 * 员工列表筛选条件（纯值对象，作为 [com.kmpc.staffing.domain.port.EmployeeRepository] 契约的一部分置于领域层）。
 * 收敛为单一对象确保 `count` 与列表查询共用同一段 `where`；关键字加工见 [EmployeeListKeyword.parse]。
 * 详见 `docs/backend/design-notes/staffing.md`。
 */
data class EmployeeListFilter(
    val unitId: Long? = null,
    val status: EmployeeStatus? = null,
    val keyword: EmployeeListKeyword? = null,
    val activeTeacherOnly: Boolean = false,
)

/**
 * 员工列表**排序字段白名单**的枚举形态（`docs/API.md` §3.3.1「分页与排序」的员工那一行）。
 *
 * ## 为什么是枚举而不是 `Map<String, String>`
 *
 * 白名单的作用是"调用方给的字符串**永远不能**变成 SQL 片段"。用一个枚举把"字段"与
 * "列"彻底分开之后：① 解析层（应用层）只认这里的取值，别的一律 `90001`；
 * ② 列名由仓储里的 `when(field)` **穷举**给出（Kotlin 编译器保证不漏分支），
 * 因此整条链路上没有任何一处把调用方字符串拼进 JPQL——比"先查 Map 再拼"少一个可出错环节。
 *
 * **不给的字段**（见 `docs/API.md` §3.3.1）：`phone`（响应里是掩码号，按完整号码排序会让
 * 相邻行的掩码顺序看起来是乱的，还等于开了一条从排序反推号码的旁路）、`idCardNo`/`address`
 * （敏感且无诉求）、**任何派生字段**（`derivedRoleCodes`/`teachings`/`canPurgeDirectly`/
 * `accountId`/`unitName`/`campusName`——它们不在 SQL 里）。
 */
enum class EmployeeSortField(val token: String) {
    ID("id"),
    NAME("name"),
    UNIT_ID("unitId"),
    STATUS("status"),
    ONBOARDED_AT("onboardedAt"),
    RESIGNED_AT("resignedAt"),
}

/**
 * 一个排序键：白名单字段 + 方向。
 *
 * 方向用 `Boolean` 而不是字符串：`descending` 只有真假两种取值，
 * "方向写错"在类型上就不可能（字符串形态下 `DESC`/`desc`/`dESC` 都要各自防一遍）。
 */
data class EmployeeSortKey(val field: EmployeeSortField, val descending: Boolean = false)
