package com.kmpc.enrollment.domain.student

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode

/**
 * 学生列表（端点 47）读侧过滤值对象：确保 `count` 与分页查询共用同一份解析结果。
 * 未传 [studentId] 时 `status` 缺省 `ACTIVE`；传了 [studentId] 时缺省不限（`null`），以便查出 `LEFT` 学生。
 * 详述见 `docs/backend/design-notes/enrollment.md` §4.2。
 */
data class StudentListFilter(
    /** 姓名关键字；`null` = 不过滤（**不是**"关键字为空串"）。 */
    val keyword: StudentListKeyword?,
    /** 学籍状态过滤；`null` = 不限（只在按 [studentId] 精确查询且未显式传 status 时出现）。 */
    val status: StudentStatus?,
    /**
     * 学籍号；`null` = 不过滤。传它即是"精确取单个学生"的入口
     * （`docs/API.md` §3.10 端点 47；也是端点 56 详情回显的来源）。
     *
     * 非法形态（如不大于 0）**不新增错误码**：`t_student` 的主键是正整数，这类值
     * 天然查不到任何行，结果是一个 `total = "0"` 的空页，而不是 400。
     */
    val studentId: Long? = null,
    /** 班级 id；`null` = 不过滤。传它时只返回在 `asOfDate` 仍有效归属于该班级的学生。 */
    val clazzId: Long? = null,
) {

    companion object {

        /** 学生列表的缺省状态（见类 KDoc）。 */
        val DEFAULT_STATUS: StudentStatus = StudentStatus.ACTIVE

        /**
         * 从 HTTP 查询参数解析。
         *
         * `status` 大小写不敏感（`active` / `ACTIVE` 都收）：URL 里的大小写是手滑重灾区，
         * 而它的取值集合极小且无歧义，为此返 400 是纯粹的形式主义。
         * 非法取值仍然**拒绝**（`400 + 90001`）——静默按缺省处理会让"筛了 LEFT 却看到在读"
         * 变成一个看不见的错误答案（与 [StudentListKeyword] 拒绝超长关键字同一个理由）。
         *
         * `status` 未传时的缺省分两种（见类 KDoc）：不传 [studentId] ⇒ [DEFAULT_STATUS]；
         * 传了 [studentId] ⇒ `null`（不限）。
         */
        fun of(
            keyword: String?,
            status: String?,
            studentId: Long? = null,
            clazzId: Long? = null,
        ): StudentListFilter {
            if (clazzId != null && clazzId <= 0L) {
                throw BizException(
                    ErrorCode.PARAM_INVALID,
                    "clazzId 必须为正整数：$clazzId",
                    mapOf("fieldErrors" to mapOf("clazzId" to "必须为正整数：$clazzId")),
                )
            }
            val normalized = status?.trim()?.takeIf { it.isNotEmpty() }
            return StudentListFilter(
                keyword = StudentListKeyword.parse(keyword),
                status = when {
                    // 显式值优先：两种情形都按显式值过滤，不特殊化。
                    normalized != null -> parseStatus(normalized)
                    // 精确查询：详情页/深链无从预知该学生是否已离校，缺省必须"不限"。
                    studentId != null -> null
                    // 列表检索：保持既有行为不变，缺省"在读"。
                    else -> DEFAULT_STATUS
                },
                studentId = studentId,
                clazzId = clazzId,
            )
        }

        /** 解析 `status` 查询参数；`null` / 全空白 ⇒ [DEFAULT_STATUS]。 */
        fun parseStatus(raw: String?): StudentStatus {
            val normalized = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return DEFAULT_STATUS
            return StudentStatus.entries.firstOrNull { it.name.equals(normalized, ignoreCase = true) }
                ?: throw BizException(
                    ErrorCode.PARAM_INVALID,
                    "status 取值非法：$raw（只接受 ${StudentStatus.entries.joinToString(" / ") { it.name }}）",
                    // 与 `@Valid` 校验失败的形状保持一致（`data.fieldErrors.<字段>`）。
                    mapOf("fieldErrors" to mapOf("status" to "取值非法：$raw")),
                )
        }
    }
}
