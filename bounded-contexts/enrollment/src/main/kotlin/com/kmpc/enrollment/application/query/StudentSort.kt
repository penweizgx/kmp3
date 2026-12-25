package com.kmpc.enrollment.application.query

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.enrollment.domain.student.StudentSortField
import com.kmpc.enrollment.domain.student.StudentSortKey

/**
 * `sort` 参数的解析与白名单校验（端点 47）。
 *
 * 与 `staffing` 的 `EmployeeSort` **逐字同形**——那段"还原"逻辑是既有的、已被评审过的形状，
 * 不自己发明：
 *
 * | 输入（Spring 收到的 `sort`） | 含义 |
 * | --- | --- |
 * | `sort=name,asc` | Spring 按 CSV 拆成 `["name","asc"]` ⇒ 还原成 `["name,asc"]` |
 * | `sort=name,asc&sort=id,desc` | `["name","asc","id","desc"]` ⇒ 还原成两项 |
 * | `sort=name` | `["name"]` ⇒ 方向缺省 `asc` |
 *
 * ## 为什么在应用层解析、在仓储里只认枚举
 *
 * [StudentSortKey] 的字段是 [StudentSortField] 枚举，列名由仓储穷举给出 ⇒ 调用方字符串
 * **没有任何一条路径能进入 JPQL**。同时"白名单外的字段一律 `90001`，不静默忽略"
 * 这条纪律只在这里判一次（静默忽略会让用户以为排序生效了）。
 *
 * ## 为什么必须先于 count 与列表查询
 *
 * 见 [StudentQueryService.list]：`total == 0` 时那条快路径**不发列表查询**。
 * 若把排序校验放在列表查询里，`?page=99&sort=phone` 就会**静默成功**（`200` + 空页），
 * 而 `?page=1&sort=phone` 是 `400`——同一个非法参数因为翻页位置不同而表现不同。
 */
object StudentSorts {

    /** 缺省排序：`id asc`（建档顺序；无 `sort` 时前端第一屏顺序稳定）。 */
    private const val DEFAULT_SORT = "id,asc"

    /**
     * 解析并校验排序项；返回的是**可直接交给仓储**的白名单键。
     *
     * 未传（`emptyList()`）⇒ 缺省 `id,asc`。合法但**不含 `id`** 的排序由仓储在末尾追加
     * `id asc` 兜底（`orderClause`），因为排序键并列时 SQL 的返回顺序不保证稳定，
     * 而分页是按"第几行到第几行"切的 ⇒ 同一份数据翻两页可能重复或漏行。
     */
    fun parse(requested: List<String>): List<StudentSortKey> {
        val tokens = normalizeTokens(requested).ifEmpty { listOf(DEFAULT_SORT) }
        return tokens.map { token -> toSortKey(token) }
    }

    private fun toSortKey(token: String): StudentSortKey {
        val parts = token.split(',', limit = 2)
        val requestedField = parts[0].trim()
        val field = StudentSortField.entries.firstOrNull { it.token == requestedField }
            ?: throw BizException(
                ErrorCode.PARAM_INVALID,
                "排序字段不合法：$requestedField" +
                    "（可选 ${StudentSortField.entries.joinToString("/") { it.token }}）",
            )
        val direction = parts.getOrNull(1)?.trim()?.lowercase() ?: "asc"
        if (direction != "asc" && direction != "desc") {
            throw BizException(ErrorCode.PARAM_INVALID, "排序方向只支持 asc / desc：$token")
        }
        return StudentSortKey(field = field, descending = direction == "desc")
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
