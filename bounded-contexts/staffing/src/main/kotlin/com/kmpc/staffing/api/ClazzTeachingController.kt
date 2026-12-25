package com.kmpc.staffing.api

import com.kmpc.contracts.response.ApiResponse
import com.kmpc.staffing.application.query.ClazzTeachingQueryService
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * 班级任教名单 REST 入站适配器（`UC-Q5` / F4-A，路径 `/api/staffing/clazzes/{clazzId}/teachings`）。
 * 使用独立权限码 `staff:teaching:read`，返回开放任教段数组（无数据时为 `[]`）。
 * 契约与取舍见 `docs/backend/design-notes/staffing.md` 及 `docs/backend/api/staffing.md`。
 */
@RestController
@RequestMapping("/api/staffing/clazzes")
open class ClazzTeachingController(
    private val queries: ClazzTeachingQueryService,
) {

    /**
     * 班级任教名单：该班**当前开放**任教段（班主任 → 普通老师 → 生活老师，组内按 `employeeId` 数值升序）。
     *
     * `clazzId` 非数字时**不到达本方法**：Spring 的类型转换失败（`MethodArgumentTypeMismatchException`，
     * 是 `TypeMismatchException` 的子类）由组合根的 advice 映射为
     * **`400 + 90001`**（`handleBindingFailure`，文案用异常自带的那句、**没有** `fieldErrors`）——
     * 与"班级不存在"**同码不同文案**：两者都是"这个参数不对"，前端处理动作一致（把班级项标红）。
     */
    @GetMapping("/{clazzId}/teachings")
    @PreAuthorize("hasAuthority('staff:teaching:read')")
    open fun teachings(@PathVariable clazzId: Long): ApiResponse<List<ClazzTeachingResponse>> =
        ApiResponse.ok(queries.teachingsOf(clazzId).map { ClazzTeachingResponse.from(it) })
}
