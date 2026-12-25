package com.kmpc.staffing.application.query

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode

/**
 * 员工列表的分页请求（`GET /api/staffing/employees` 的 `page` / `size` / `sort`）。
 *
 * 形状与 `ClazzPageRequest`（org-structure）**逐字对齐**：同一套分页约定不该有两个版本。
 *
 * ## 为什么不抽到 `_contracts` 共用（2026-10-05 裁决）
 *
 * `staffing` 不依赖 `org-structure`，而 `_contracts` 今天没有任何 Page 类型；
 * 抽公共类型是一次**跨上下文重构**（要改 org 的两个查询服务 + 两个 controller + 相关测试，
 * 且要逐字搬 `sort` 的语义与 `totalPages` 的派生逻辑）。把它夹在"给员工列表加分页"里，
 * 会让这一片从"可用改造前后等价性自动验证的重构"变成"一次跨模块重构"，回滚与评审成本都上去了。
 * **第三张列表出现时**才是抽公共类型的时机（三处才能看出真正的共同部分）。
 *
 * ## 校验为什么在构造器里抛
 *
 * 与 `ClazzPageRequest` 同一手法：非法参数**立刻**抛 [BizException]（`90001`），
 * 由 `platform-web` 的 `ApiExceptionAdvice` 翻成 `400`。放在 `init` 里而不是"用的时候再判"，
 * 是为了让"传了非法 `page` 却因为结果恰好为空而没被拒绝"这类漏洞不可能出现。
 *
 * @property page 页号，**从 1 起**。
 * @property size 每页条数，`1..200`（硬上限 200，与班级/学期同一约定）。
 * @property sort 排序项，格式 `field` 或 `field,asc|desc`；**校验不在这里**
 *   （见 [EmployeeSort.parse]）——它与分页参数是两件事：`sort` 由白名单校验，且**越界页也要拒绝**。
 */
data class EmployeePageRequest(
    val page: Int = 1,
    val size: Int = 20,
    val sort: List<String> = emptyList(),
) {
    init {
        if (page < 1) throw BizException(ErrorCode.PARAM_INVALID, "page 必须从 1 开始")
        if (size !in 1..200) throw BizException(ErrorCode.PARAM_INVALID, "size 必须在 1~200 之间")
    }

    /** 跳过的行数（`page=1` ⇒ 0）。 */
    val offset: Int get() = (page - 1) * size
}

/**
 * 员工列表的分页结果（REST 出参外壳）。
 *
 * ## 字段类型不是自由选择（前端必须按这个读）
 *
 * - [total] 是 `Long` ⇒ 平台的 `Long → ToStringSerializer` 约定把它序列化成 **JSON 字符串**
 *   （`"137"`），与班级/学期分页一致；**不要**为了"看起来整齐"改成别的类型
 *   （改了它就是全仓唯一特例）。
 * - [page] / [size] / [totalPages] 是 `Int` ⇒ JSON **数字**。
 * - [items] 恒为数组，空结果是 `[]`（**绝不打 `null`**）。
 *
 * [total] 的口径是**筛选后条数**（应用了 `unitId` ∧ `status` 之后的行数，不含软删行），
 * **不是**租户人数——后者是 RM4 / UC-Q4 的问题（"这个机构有多少人"），
 * 与"这份列表有几条"是两个问题，混在一起之后任何一处口径变动都会同时影响两件事。
 *
 * @property page 回显生效页号（= 请求页号；**越界时也原样回显，不回夹紧值**）。
 */
data class EmployeePage<T>(
    val items: List<T>,
    val page: Int,
    val size: Int,
    val total: Long,
) {
    /**
     * 总页数（派生）：`total = 0` 时为 `0`（不是 1）。
     *
     * 除法先在 `Long` 上做完再 `toInt()`：`total` 是 `Long`，先转 `Int` 会在大数上溢出
     * （今天不可能有 21 亿员工，但"不可能"不该是正确性的依据）。
     */
    val totalPages: Int
        get() = if (total == 0L) 0 else ((total - 1) / size + 1).toInt()
}
