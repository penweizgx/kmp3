package com.kmpc.enrollment.domain.student

import com.kmpc.platform.domain.BaseAggregateRoot
import java.time.Instant
import java.time.LocalDate

/**
 * 学籍聚合（`t_student`）：表达学生在学校的存在（`ACTIVE --离校(EC5)--> LEFT` 终态），不含班级归属、学籍号与监护人。
 * [name]/[gender]/[birthDate] 仅可通过 [revise] 受控修改。
 * 详述见 `docs/backend/design-notes/enrollment.md` §4.1。
 */
class Student private constructor(
    val studentId: Long,
    val tenantId: Long,
    name: String,
    gender: String?,
    birthDate: LocalDate?,
    status: StudentStatus,
) : BaseAggregateRoot(studentId) {

    /** 姓名（已去除首尾空白；非空）。只能经 [revise] 更正。 */
    var name: String = name
        private set

    /** 性别：自由文本，`null` = 未填（**不是"未知"这个取值**）。只能经 [revise] 更正。 */
    var gender: String? = gender
        private set

    /** 出生日期；`null` = 未填。只能经 [revise] 更正。 */
    var birthDate: LocalDate? = birthDate
        private set

    /**
     * 学籍状态：`ACTIVE` / `LEFT`。
     *
     * `private set`：状态只能经由 [leave] 迁移。把 `status` 开成可外部赋值，会让这里的状态机
     * 退化成一句注释——**写入口必须和守卫在一起**。
     */
    var status: StudentStatus = status
        private set

    /** 是否已离校（终态）。 */
    val isLeft: Boolean get() = status.isLeft

    /**
     * EC5 离校（`docs/API.md` §3.10 端点 52）：`ACTIVE` → `LEFT`，状态机上**唯一**的迁移。
     *
     * ## 终态不重复生效
     *
     * 已 `LEFT` 再离校 ⇒ `400 + 50004`（与 EC4 对已闭合归属同一口径：终态不是"再确认一次"）。
     * 同一 `commandId` 的**重放**由应用层的幂等块挡住（重复提交返回首次结果）；
     * 这里只回答"这个学生的状态是否已经不在 `ACTIVE`"这一条事实。
     *
     * ## 为什么这里只改状态，不碰任何归属
     *
     * 离校要级联关闭 N 条开放关系并发出 N 条 EE5——那是**命令编排**（应用层），
     * 而归属是**另一个聚合**。一个聚合在自己的方法里顺手改另一个聚合，正是 v4 要拆掉的东西。
     * 因此本方法不查库、不读班级：它只把"这个学生离校了"写下来并注册 EE2。
     *
     * @param leftDate 离校日（业务日）；同时是被关闭关系的 `validTo` 取值上界（应用层取 `min`）。
     */
    fun leave(leftDate: LocalDate, reason: String, leftAt: Instant): StudentLeftEvt {
        if (isLeft) studentAlreadyLeft(studentId)
        status = StudentStatus.LEFT
        val event = StudentLeftEvt(
            studentId = studentId,
            tenantId = tenantId,
            leftDate = leftDate,
            reason = reason,
            leftAt = leftAt,
        )
        register(event)
        return event
    }

    /**
     * EC7 更正档案（端点 56）：仅改 `name`/`gender`/`birthDate`，`null` 表示不修改，清空须用 `clearXxx`。
     * 至少一项真变化且允许更正 `LEFT` 学生（Q7 裁决）；返回 [StudentRevisedEvt] 供回执取 `changedFields`。
     * 详述见 `docs/backend/design-notes/enrollment.md` §4.1。
     */
    fun revise(
        name: String?,
        gender: String?,
        birthDate: LocalDate?,
        clearGender: Boolean,
        clearBirthDate: Boolean,
        reason: String,
        today: LocalDate,
        revisedAt: Instant,
    ): StudentRevisedEvt {
        requireStudentRule(
            !(clearGender && gender != null),
            "clearGender 与 gender 不能同时提供：要清空就不要传 gender",
        )
        requireStudentRule(
            !(clearBirthDate && birthDate != null),
            "clearBirthDate 与 birthDate 不能同时提供：要清空就不要传 birthDate",
        )
        requireStudentRule(
            name != null || gender != null || birthDate != null || clearGender || clearBirthDate,
            "更正学生档案至少要提供一项：name / gender / birthDate，或用 clearGender / clearBirthDate 清空",
        )

        val trimmedName = name?.trim()
        if (trimmedName != null) {
            requireStudentRule(trimmedName.isNotEmpty(), "学生姓名不能为空或只有空白字符")
            requireStudentRule(
                trimmedName.length <= MAX_NAME_LENGTH,
                "学生姓名不能超过 $MAX_NAME_LENGTH 个字符，实际为 ${trimmedName.length} 个",
            )
        }
        // 与 EC1 同口径：空白串归一为 `null`（"没填"只有一种表示）。
        val trimmedGender = gender?.trim()?.takeIf { it.isNotEmpty() }
        requireStudentRule(
            gender == null || trimmedGender == null || trimmedGender.length <= MAX_GENDER_LENGTH,
            "性别不能超过 $MAX_GENDER_LENGTH 个字符，实际为 ${trimmedGender?.length} 个",
        )
        requireStudentRule(
            birthDate == null || !birthDate.isAfter(today),
            "出生日期不能晚于业务今天：birthDate=$birthDate、today=$today",
        )

        val changedFields = mutableListOf<String>()
        if (trimmedName != null && trimmedName != this.name) {
            this.name = trimmedName
            changedFields += FIELD_NAME
        }
        // 传了 gender（含空白串 ⇒ 归一为 null）或要求清空，且取值真的变了。
        val targetGender = if (clearGender) null else trimmedGender
        if ((clearGender || gender != null) && targetGender != this.gender) {
            this.gender = targetGender
            changedFields += FIELD_GENDER
        }
        val targetBirthDate = if (clearBirthDate) null else birthDate
        if ((clearBirthDate || birthDate != null) && targetBirthDate != this.birthDate) {
            this.birthDate = targetBirthDate
            changedFields += FIELD_BIRTH_DATE
        }
        requireStudentRule(
            changedFields.isNotEmpty(),
            "更正没有产生任何实际变化：请提供至少一项与当前值不同的档案字段",
        )

        val event = StudentRevisedEvt(
            studentId = studentId,
            tenantId = tenantId,
            name = this.name,
            gender = this.gender,
            birthDate = this.birthDate,
            reason = reason,
            changedFields = changedFields.toList(),
            revisedAt = revisedAt,
        )
        register(event)
        return event
    }

    companion object {

        /** 姓名列宽（`t_student.name`，与 DDL 的 `VARCHAR(50)` 一致）。 */
        const val MAX_NAME_LENGTH = 50

        /** 性别列宽（`t_student.gender`，自由文本）。 */
        const val MAX_GENDER_LENGTH = 32

        /**
         * `changedFields` 的取值（EC7 的**对外契约字符串**，改一个字都是契约变更）。
         *
         * 它们与 REST 请求体里的字段名逐字一致——前端拿 `changedFields` 回填表单时不希望
         * 再维护一张映射表，而"更名"这种事不该由前端猜。
         */
        const val FIELD_NAME = "name"

        /** 见 [FIELD_NAME]。 */
        const val FIELD_GENDER = "gender"

        /** 见 [FIELD_NAME]。 */
        const val FIELD_BIRTH_DATE = "birthDate"

        /**
         * EC1 建档：**唯一**创建学籍的入口。
         *
         * ## 守卫（顺序即报错优先级，四条都是用户能修的错误 ⇒ `400 + 90001`）
         *
         * 1. 姓名去除首尾空白后非空；
         * 2. 姓名不超 [MAX_NAME_LENGTH] / 性别不超 [MAX_GENDER_LENGTH]（避免数据库层截断报错，
         *    那条错误到用户眼里是"系统内部错误"）；
         * 3. 出生日期不晚于 [today]（**业务今天**，由应用层从 `Clock` 取，领域不读时钟）；
         * 4. 性别去除首尾空白，空白串归一为 `null`（"没填"只有一种表示）。
         *
         * ## 刻意**不**做的校验
         *
         * **不以姓名（或姓名+出生日期）判重**：同名同生日是合法情形（幼儿园里重名很常见），
         * 拒绝会让真实的学生建不上档。"命中既有 LEFT 学籍"只产生一个**提示**
         * （[com.kmpc.enrollment.application.command.RegisterStudentResult.duplicateLeftHint]），
         * 由操作人决定新建还是复用——这个判断在应用层，不在聚合。
         *
         * @param today 业务今天（Asia/Shanghai 的自然日），由应用层传入以保持领域纯函数可测。
         */
        fun register(
            studentId: Long,
            tenantId: Long,
            name: String,
            gender: String?,
            birthDate: LocalDate?,
            today: LocalDate,
            registeredAt: Instant,
        ): Student {
            val trimmedName = name.trim()
            requireStudentRule(trimmedName.isNotEmpty(), "学生姓名不能为空或只有空白字符")
            requireStudentRule(
                trimmedName.length <= MAX_NAME_LENGTH,
                "学生姓名不能超过 $MAX_NAME_LENGTH 个字符，实际为 ${trimmedName.length} 个",
            )
            val trimmedGender = gender?.trim()?.takeIf { it.isNotEmpty() }
            requireStudentRule(
                trimmedGender == null || trimmedGender.length <= MAX_GENDER_LENGTH,
                "性别不能超过 $MAX_GENDER_LENGTH 个字符，实际为 ${trimmedGender?.length} 个",
            )
            requireStudentRule(
                birthDate == null || !birthDate.isAfter(today),
                "出生日期不能晚于业务今天：birthDate=$birthDate、today=$today",
            )

            val student = Student(
                studentId = studentId,
                tenantId = tenantId,
                name = trimmedName,
                gender = trimmedGender,
                birthDate = birthDate,
                status = StudentStatus.ACTIVE,
            )
            student.register(
                StudentRegisteredEvt(
                    studentId = studentId,
                    tenantId = tenantId,
                    name = trimmedName,
                    gender = trimmedGender,
                    birthDate = birthDate,
                    registeredAt = registeredAt,
                ),
            )
            return student
        }

        /**
         * 从持久化快照重建（**只允许仓储适配器调用**）。
         *
         * 不做任何守卫：库里已有的行就是事实，重建时再校验一次只会让
         * "历史上合法、按今天的规则不合法"的行读不出来（例如将来收紧姓名长度）。
         */
        fun rehydrate(
            studentId: Long,
            tenantId: Long,
            name: String,
            gender: String?,
            birthDate: LocalDate?,
            status: StudentStatus,
            version: Long,
        ): Student = Student(studentId, tenantId, name, gender, birthDate, status)
            .also { it.restorePersistedVersion(version) }
    }
}
