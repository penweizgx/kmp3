package com.kmpc.staffing.application.query

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.staffing.domain.employee.EmployeeSortField
import com.kmpc.staffing.domain.employee.EmployeeSortKey

/**
 * `sort` 参数的解析与白名单校验（`GET /api/staffing/employees`）。
 *
 * 与 `ClazzQueryServices.normalizeSortTokens` **逐字同形**——那段"还原"逻辑是既有的、
 * 已被评审过的形状，不自己发明：
 *
 * | 输入（Spring 收到的 `sort`） | 含义 |
 * | --- | --- |
 * | `sort=name,asc` | Spring 按 CSV 拆成 `["name","asc"]` ⇒ 还原成 `["name,asc"]` |
 * | `sort=name,asc&sort=id,desc` | `["name","asc","id","desc"]` ⇒ 还原成两项 |
 * | `sort=name` | `["name"]` ⇒ 方向缺省 `asc` |
 *
 * ## 为什么在应用层解析、在仓储里只认枚举
 *
 * [EmployeeSortKey] 的字段是 [EmployeeSortField] 枚举，列名由仓储穷举给出 ⇒ 调用方字符串
 * **没有任何一条路径能进入 JPQL**。同时"白名单外的字段一律 `90001`，不静默忽略"
 * （静默忽略会让用户以为排序生效了）这条纪律只在这里判一次。
 *
 * ## 为什么必须先于 count 校验（`EmployeeQueryService.page` 里的顺序）
 *
 * 越界页那一条快路径**不发列表查询**。若把排序校验放在列表查询里，
 * `?page=999&sort=phone` 就会**静默成功**（`200` + 空页），而 `?page=1&sort=phone` 是 `400`——
 * 同一个非法参数因为翻页位置不同而表现不同。因此排序先解析、再 count。
 */
object EmployeeSort {

    /** 缺省排序：与改造前的 `order by e.id` 逐字一致（前端第一屏顺序不变）。 */
    private const val DEFAULT_SORT = "id,asc"

    /**
     * 解析并校验排序项；返回的是**可直接交给仓储**的白名单键。
     *
     * 未传（`emptyList()`）⇒ 缺省 `id,asc`（合并原实现在仓储里的 `ifEmpty` 兜底）。
     * 非法字段 / 非法方向 ⇒ [BizException]（`90001`），**不截断、不忽略、不排序**。
     */
    fun parse(requested: List<String>): List<EmployeeSortKey> {
        val tokens = normalizeTokens(requested).ifEmpty { listOf(DEFAULT_SORT) }
        return tokens.map { token -> toSortKey(token) }
    }

    private fun toSortKey(token: String): EmployeeSortKey {
        val parts = token.split(',', limit = 2)
        val requestedField = parts[0].trim()
        val field = EmployeeSortField.entries.firstOrNull { it.token == requestedField }
            ?: throw BizException(
                ErrorCode.PARAM_INVALID,
                "排序字段不合法：$requestedField" +
                    "（可选 ${EmployeeSortField.entries.joinToString("/") { it.token }}）",
            )
        val direction = parts.getOrNull(1)?.trim()?.lowercase() ?: "asc"
        if (direction != "asc" && direction != "desc") {
            throw BizException(ErrorCode.PARAM_INVALID, "排序方向只支持 asc / desc：$token")
        }
        return EmployeeSortKey(field = field, descending = direction == "desc")
    }

    /**
     * Spring 会把 `sort=name,asc` 按 CSV 展开成 `["name", "asc"]`，同时兼容
     * `sort=name,asc&sort=id,desc`：先还原成 `field,direction` 再交给白名单校验。
     *
     * 还原的判据是"下一项**恰好**是方向词"：`sort=name&sort=desc` 里的 `desc` 会被当成
     * `name` 的方向（而不是一个叫 `desc` 的字段）——这是既有行为，不在这里改。
     */
    private fun normalizeTokens(requested: List<String>): List<String> {
        val directions = setOf("asc", "desc")
        val result = mutableListOf<String>()
        var index = 0
        while (index < requested.size) {
            val token = requested[index]
            if (token.contains(',')) {
                result += token
                index += 1
            } else if (index + 1 < requested.size && requested[index + 1].trim().lowercase() in directions) {
                result += "${token},${requested[index + 1]}"
                index += 2
            } else {
                result += token
                index += 1
            }
        }
        return result
    }
}
