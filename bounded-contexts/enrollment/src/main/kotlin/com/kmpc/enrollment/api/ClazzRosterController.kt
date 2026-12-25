package com.kmpc.enrollment.api

import com.kmpc.contracts.response.ApiResponse
import com.kmpc.enrollment.application.query.ClazzRosterQueryService
import com.kmpc.enrollment.application.query.ClazzRosterView
import org.springframework.format.annotation.DateTimeFormat
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDate

/**
 * 班级名册的入站适配器（`docs/API.md` §3.10 端点 53）。
 *
 * ## 为什么单独一个控制器，而不是挂进班级或学生控制器
 *
 * 端点的**资源是班级**（`/api/enrollment/clazzes/{clazzId}/roster`），但数据全部来自归属；
 * 它的权限码也是独一份的 `enroll:roster:read`（"我班名册"，与 `enroll:student:read`
 * "全校学生档案"刻意分开——Q5 裁决：教师默认只应拿到前者，这是本轮唯一真正的越权面）。
 * 挂到 `ClazzMembershipController`（那是写侧）或 `StudentController`（学生维度）都会让
 * 权限码与资源对不上，而权限码一旦按资源对齐，就不该再按编写顺序归类。
 *
 * ## 刻意不分页
 *
 * 明细行数受班级容量约束（一个班几十人，与 F4-A 任教名单同理：不随租户规模增长），
 * 一次性返回让前端"名册 + 人数"是**同一个快照**——分页会让两个计数与列表来自不同时刻。
 *
 * ## `termId` 与 `asOfDate` 可以同时给
 *
 * 契约写"二选一"，同时给不报错：`termId` 语义更强（它指的是整段学期），
 * 此时横截面固定为该学期最后一天（`query-readmodels.md` §2.1 H5），响应回显该日期。
 *
 * ⚠️ 类与函数必须是 `open`：Kotlin 类默认 `final`，Spring CGLIB 无法代理。
 */
@RestController
@RequestMapping("/api/enrollment/clazzes")
open class ClazzRosterController(
    private val queries: ClazzRosterQueryService,
) {

    /**
     * 班级名册（端点 53）。
     *
     * 控制器不做任何时间口径判断：`asOfDate` 缺省 = 业务今天、`termId` 的横截面、
     * 班级不存在（`20002`）与学期不存在（`20004`）全部由
     * [ClazzRosterQueryService.roster] 决定（域内口径必须只有一处实现）。
     */
    @GetMapping("/{clazzId}/roster")
    @PreAuthorize("hasAuthority('enroll:roster:read')")
    open fun roster(
        @PathVariable clazzId: Long,
        @RequestParam(required = false) termId: Long?,
        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) asOfDate: LocalDate?,
    ): ApiResponse<ClazzRosterView> = ApiResponse.ok(queries.roster(clazzId = clazzId, termId = termId, asOfDate = asOfDate))
}
