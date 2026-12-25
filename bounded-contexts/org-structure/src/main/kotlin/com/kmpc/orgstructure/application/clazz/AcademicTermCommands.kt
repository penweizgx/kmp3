package com.kmpc.orgstructure.application.clazz

import com.kmpc.orgstructure.domain.clazz.AcademicTermType
import java.time.LocalDate


/**
 * OC1：定义学期（升级型 / 自由型分流）。
 *
 * **没有 `ordinalInYear`**：它由系统按该 `(scope, year)` 内日期排定后在读侧回显
 * （收一个必然被覆盖的入参只会造成假契约，README §8.1-OC1 / §9-T3）。
 */
data class DefineAcademicTermCmd(
    val meta: ClazzCommandMeta,
    val campusId: Long?,
    val termType: AcademicTermType,
    val name: String,
    val fromDate: LocalDate,
    val toDate: LocalDate,
    /** 学年标识（C11，人工可填）：`null` = 用系统推定值；**自由型必须为 `null`**。 */
    val year: Int? = null,
    val schemeVersion: Int,
)

/**
 * OC2：修订学期。
 *
 * **没有 `termType` / `campusId` / `schemeVersion` / `ordinalInYear`**：前三个是建设期事实不可改，
 * 序号由系统维护（提交即 `90001`）。
 */
data class ReviseAcademicTermCmd(
    val meta: ClazzCommandMeta,
    val termId: Long,
    val name: String? = null,
    /** 学年标识（C11，可提交）；自由型提交即 `90001`。 */
    val year: Int? = null,
    val fromDate: LocalDate? = null,
    val toDate: LocalDate? = null,
    /**
     * C13：该学期**已被班级引用**时，改 `year` / 边界必须显式确认"重解释历史"。
     * `name` 不受此限。
     */
    val confirmReinterpretHistory: Boolean = false,
    val reason: String,
    val expectedVersion: Long? = null,
)
