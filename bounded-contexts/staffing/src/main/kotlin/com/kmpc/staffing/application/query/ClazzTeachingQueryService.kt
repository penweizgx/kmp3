package com.kmpc.staffing.application.query

import com.kmpc.contracts.port.ClazzQueryPort
import com.kmpc.contracts.vo.TeachingType
import com.kmpc.staffing.application.TeachingClazzInvalidException
import com.kmpc.staffing.domain.port.EmployeeRepository
import com.kmpc.staffing.domain.port.OpenTeachingRow
import java.time.LocalDate

/**
 * 班级任教名单读侧（`UC-Q5` / F4-A）：按“当前 = `endDate IS NULL`”返回班级开放任教段，与派生教师角色同源。
 * 走元组投影（组合根恒 2 条 SQL），顺序由纯函数 [assemble] 决定。详见 `docs/backend/design-notes/staffing.md`。
 */
open class ClazzTeachingQueryService(
    private val employees: EmployeeRepository,
    private val clazzes: ClazzQueryPort,
) {

    /**
     * 某班当前的任教名单（**没有开放段时返回空清单，不是 null**）。
     *
     * @throws TeachingClazzInvalidException `clazzId` 不存在（含已逻辑删除）⇒ `400 + 90001`。
     *   刻意**响亮拒绝**而不是答 `200 + []`：后者会让一个拼错的 `clazzId` 显示成
     *   "该班暂无任课教师"——静默的错误答案（`docs/API.md` §3.9）。
     */
    fun teachingsOf(clazzId: Long): List<ClazzTeachingView> {
        requireClazzExists(clazzId)
        return assemble(employees.findOpenTeachingRows(clazzId))
    }

    /**
     * 班级存在性守卫：一次 `clazzBriefs` 拿齐（它的契约就是批量快照），
     * 与写侧 `EmployeeCommandHandler.validateClazz` 同一手法、同一个端口。
     *
     * **不查"是否已结班"**：那会多一次判断，而结班后的开放段由 `ClazzClosedTeachingTruncator`
     * 异步截断（秒级窗口，`docs/API.md` §3.9「结班联动」）——读侧按日期或按状态去"补偿"那个窗口，
     * 正是本文档反复禁止的"用派生口径掩盖异步窗口"。
     */
    private fun requireClazzExists(clazzId: Long) {
        val exists = clazzes.clazzBriefs(listOf(clazzId)).any { it.clazzId == clazzId }
        if (!exists) throw TeachingClazzInvalidException(clazzId)
    }

    companion object {

        /**
         * 类型序（`docs/API.md` §3.9 §4.5）：**班主任 → 普通老师 → 生活老师**。
         *
         * 用 `when` 穷举而不是查表：新增一个 [TeachingType] 时这里**编译不过**，
         * 而查表会静默给出一个默认名次（名单顺序悄悄变化，没有任何报错）。
         */
        fun typeRank(type: TeachingType): Int = when (type) {
            TeachingType.HEAD_TEACHER -> 0
            TeachingType.TEACHER -> 1
            TeachingType.LIFE_TEACHER -> 2
        }

        /**
         * 元组行 → 视图，并按"类型序 → `employeeId` 数值升序"排序（纯函数，可单测）。
         *
         * ⚠️ 组内按 **`employeeId` 数值**序（不是字符串序，也不是人名）：前端拿到的是字符串 id，
         * 因此这条顺序必须由后端定死，前端不得再排一次（`docs/API.md` §3.9）。
         */
        fun assemble(rows: List<OpenTeachingRow>): List<ClazzTeachingView> =
            rows.map { row ->
                ClazzTeachingView(
                    employeeId = row.employeeId,
                    employeeName = row.employeeName,
                    type = row.type,
                    typeName = row.type.displayName,
                    fromDate = row.fromDate,
                    // 派生角色码取枚举上的唯一定义点（`TeachingType.roleCode`），不写第二份字面量。
                    derivedRoleCode = row.type.roleCode,
                )
            }.sortedWith(compareBy({ typeRank(it.type) }, { it.employeeId }))
    }
}

/**
 * 班级任教名单的一行（应用层视图；`api` 层据此出参）。
 *
 * 字段就是契约的全部（`docs/API.md` §3.9）：多一个恒定字段（`endDate`/`isOpen`）
 * 或多一个别处已有的名字（班级名/校区名）都会被前端当成"这里可能不一样"。
 */
data class ClazzTeachingView(
    val employeeId: Long,
    val employeeName: String,
    val type: TeachingType,
    /** 类型中文名（`TeachingType.displayName`，唯一映射处）。 */
    val typeName: String,
    val fromDate: LocalDate,
    /** 该任教类型派生的角色 code（与教师权限同源）。 */
    val derivedRoleCode: String,
)
