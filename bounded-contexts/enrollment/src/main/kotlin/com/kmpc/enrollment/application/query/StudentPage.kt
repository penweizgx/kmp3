package com.kmpc.enrollment.application.query

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.enrollment.domain.student.StudentStatus
import java.time.LocalDate

/*
 * 学生列表（端点 47）的读侧形状。
 *
 * 与 staffing 的 `EmployeePage.kt` 同构：请求对象在 `init` 里校验并抛 `400 + 90001`、
 * 分页外壳的 `total` 用 `Long`（JSON 里序列化成字符串，见 `docs/API.md` §一）。
 */

/**
 * 学生列表的分页请求。
 *
 * ## 上限 200 是"抗抓取 + 抗误用"，不是性能调优
 *
 * 一次 200 行足够任何一屏列表（前端每页 20），而"一次拉全表"的请求在学生规模上千后
 * 会变成数据库的时间黑洞。非法值一律拒绝（缺失才用缺省）：`size=0` 静默按 1 处理
 * 会让前端分页器与后端页长不一致，属于看不见的错误。
 *
 * ## `sort` 刻意**不在这里**解析
 *
 * 它是**白名单**参数（见 [StudentSorts]），校验必须发生在 count 与列表查询之前，
 * 否则 `?page=99&sort=phone` 会走"total==0 ⇒ 直接返回空页"的快路径而**静默成功**。
 * 因此本对象只管分页，`sort` 由 [StudentQueryService.list] 第一步解析。
 *
 * @property sort 排序项原文，格式 `field` 或 `field,asc|desc`（可重复）。
 */
data class StudentPageRequest(
    val page: Int = 1,
    val size: Int = 20,
    val sort: List<String> = emptyList(),
) {
    init {
        if (page < 1) {
            throw BizException(ErrorCode.PARAM_INVALID, "page 必须从 1 开始")
        }
        if (size !in MIN_SIZE..MAX_SIZE) {
            throw BizException(ErrorCode.PARAM_INVALID, "size 必须在 $MIN_SIZE~$MAX_SIZE 之间")
        }
    }

    /** SQL 的 `offset`。 */
    val offset: Int get() = (page - 1) * size

    companion object {

        /** 页长下限。 */
        const val MIN_SIZE = 1

        /** 页长上限（契约：`docs/API.md` §3.10 端点 47 的 `size` ∈ 1..200）。 */
        const val MAX_SIZE = 200
    }
}

/**
 * 分页外壳（`{items,page,size,total,totalPages}`），与班级/员工列表逐字段一致。
 *
 * `total` 是 `Long`（学生数可能到万级），JSON 里按契约序列化为字符串。
 * [totalPages] 由服务端算而不是让前端算：`total=0` 时它必须是 `0`（不是 `1`），
 * 这个边界让前端分页器少一次特判。
 *
 * ## `asOfDate` 为什么在这个通用外壳里
 *
 * 它是**时点事实**的回显（学生列表里的"当前主班"依赖业务日），契约把它与分页字段
 * 放在**同一层**（`docs/API.md` §3.10 端点 47）。声明成可空且默认 `null`，是因为
 * 班级/员工列表的同一形状外壳不携带时点——只有一个上下文的时点参数，不值得为它
 * 另造一个外壳类型（那样两处分页形状会各自漂移，而契约要求它们逐字一致）。
 * **enrollment 的 47 一定带上它**（非空）。
 */
data class StudentPage<T>(
    val items: List<T>,
    val page: Int,
    val size: Int,
    val total: Long,
    val asOfDate: LocalDate? = null,
) {
    val totalPages: Int get() = if (total == 0L) 0 else ((total - 1) / size + 1).toInt()
}

/**
 * 学生列表项（端点 47 的 `items[]`）。
 *
 * ## `primaryClazzId` / `primaryClazzDisplayName` 是读侧派生
 *
 * 它们来自**归属**（`ClazzMembership`）与班级快照（`ClazzBrief`），由
 * [StudentQueryService] 按响应回显的那个 `asOfDate` 现算（派生口径的唯一实现在
 * `MembershipEffectiveness`），**不落库**。
 *
 * `null` 有三种成因，前端都按"暂无当前主班"显示（**不是**空串）：
 * ① 学生尚未分班；② 该学生的有效主班已随班级到期（`asOfDate > 班级生效结束日`）；
 * ③ 同一时点存在多条有效主班（数据破损）——契约要求返回 `null` 并告警，不任取一条。
 *
 * 前端必须按 `null` 分支，不许把 `null` 显示成除了"未分班"之外的任何东西。
 */
data class StudentListItem(
    val studentId: Long,
    val name: String,
    val gender: String?,
    val birthDate: LocalDate?,
    val status: StudentStatus,
    val primaryClazzId: Long? = null,
    val primaryClazzDisplayName: String? = null,
)

/** 学生列表的完整响应载荷。 */
data class StudentPageView(
    val items: List<StudentListItem>,
    val page: Int,
    val size: Int,
    val total: Long,
    /**
     * 本次查询的**业务时点**（Asia/Shanghai 的自然日，取自组合根的 `Clock`）。
     *
     * 学生列表里的"主班"是**时点事实**（归属有有效期），因此响应必须回显用的是哪一天：
     * 否则前端无法解释"昨天看到的班今天没了"，运维也无法复现。
     */
    val asOfDate: LocalDate,
) {
    /** 转成契约里的分页外壳（`asOfDate` 与分页字段同层，见 `docs/API.md` §3.10 端点 47）。 */
    fun <T> toPage(transform: (StudentListItem) -> T): StudentPage<T> =
        StudentPage(
            items = items.map(transform),
            page = page,
            size = size,
            total = total,
            asOfDate = asOfDate,
        )
}
