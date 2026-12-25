package com.kmpc.orgstructure.infrastructure.supplier

import com.kmpc.contracts.port.ClazzTeachingSpec
import com.kmpc.contracts.port.EnrollmentPort
import com.kmpc.contracts.port.StaffingValidationPort
import java.time.LocalDate

/*
 * Phase 3 供应方端口（staffing / enrollment）的 permissive stub：**默认不注册，禁止在生产开启**。
 * 仅当显式开启 `OrgStructureSupplierSwitch` 对应开关时装配，绝不默认静默放行。
 * 详见 `docs/backend/design-notes/org-structure.md#phase3supplierstubskt`。
 */

/**
 * `StaffingValidationPort` 的 permissive 实现（**仅用于 Phase 0.7~3 的开发与测试，生产禁止**）。
 *
 * 行为：
 * - `validateTeachers` 恒返回**空清单**（=全部视为合法）。这是唯一"看起来像放行"的地方，
 *   它之所以可接受，是因为**默认根本不会装配这个 Bean**——只有显式打开开关才会。
 * - `assignTeaching` 只记日志，不做任何落库。
 *
 * 生产禁止的理由：教师在职校验（R4）是薪资/任教范围错误的入口，
 * 而"没人教却能点名"正是 V1 的已知缺陷之一。
 */
class PermissiveStaffingValidationPort(
    private val log: (String) -> Unit = { },
) : StaffingValidationPort {

    override fun validateTeachers(teacherIds: Collection<Long>): List<Long> {
        log(
            "PERMISSIVE：跳过在职教师校验，${teacherIds.size} 个教师 id 视为全部合法" +
                "（供应方 staffing 未装配，${OrgStructureSupplierSwitch.PERMISSIVE_STAFFING_PROPERTY}=true 已开启，生产禁止）",
        )
        return emptyList()
    }

    override fun assignTeaching(
        clazzId: Long,
        campusId: Long,
        spec: ClazzTeachingSpec,
        fromDate: LocalDate,
    ) {
        log(
            "PERMISSIVE：忽略开班任教分配 clazzId=$clazzId campus=$campusId " +
                "assignments=${spec.flattened().size} from=$fromDate" +
                "（供应方 staffing 未装配，${OrgStructureSupplierSwitch.PERMISSIVE_STAFFING_PROPERTY}=true，生产禁止）",
        )
    }
}

/**
 * `EnrollmentPort` 的 permissive 实现（**仅用于 Phase 0.7~3 的开发与测试，生产禁止**）。
 *
 * 行为：`countActiveStudents` 恒返回 **0**（=班上没有在读学生），**无论 `asOfDate` 是哪一天**。
 *
 * 这条"0"是本文件里**最危险**的一条：它让"结班前置：无在读学生"（R3）永远通过。
 * 之所以仍然这么做而不是抛异常，是因为在不开启开关的情况下它根本不存在；
 * 而开启开关的场景（Phase 0.7~3 的开发/测试）恰恰需要"能结班"这个能力来跑通流程。
 * 任何在开启开关的环境里执行的真实结班操作，都会在日志里留下上面那行 PERMISSIVE 记录。
 *
 * 2026-10-10（S0）起日志里会带上调用方给的 `asOfDate`：口径由"今天"改成"调用方显式指定的业务日"，
 * 但 stub 的答案没变——留痕是为了在回溯类问题里能看出"当时问的是哪一天"。
 */
class PermissiveEnrollmentPort(
    private val log: (String) -> Unit = { },
) : EnrollmentPort {

    override fun countActiveStudents(clazzId: Long, asOfDate: LocalDate): Long {
        log(
            "PERMISSIVE：在读学生计数恒为 0，classId=$clazzId、asOfDate=$asOfDate 的结班前置校验被跳过" +
                "（供应方 enrollment 属 Phase 3，${OrgStructureSupplierSwitch.PERMISSIVE_ENROLLMENT_PROPERTY}=true 已开启，生产禁止）",
        )
        return 0L
    }
}

/**
 * permissive 供应商 stub 的开关（配置项名与默认值集中在此，避免多处写错）。
 *
 * ## 为什么是**两个**开关而不是一个
 *
 * 原先只有一个 `kmpc.org.suppliers.permissive`，理由是"两个供应方都没交付"。
 * staffing 交付之后这条前提不再成立：组合根里已经有 `StaffingValidationPort` 的真实实现，
 * 若仍然用一个开关同时控制两个 stub，打开它就会**同时**装配出 permissive 的 staffing 实现，
 * 与真实实现形成同一个端口的两个 Bean ⇒ 注入点报 `NoUniqueBeanDefinitionException`（启动失败），
 * 或者更糟：谁先生效取决于 Bean 注册顺序。
 *
 * 拆成两个开关后，语义也变得更准确：**每个缺口各自开关**，
 * "哪些校验真的没做"在配置里一目了然（而不是一个含糊的"permissive"）。
 */
object OrgStructureSupplierSwitch {

    /** 配置项：显式允许"staffing 供应方缺失"运行。 */
    const val PERMISSIVE_STAFFING_PROPERTY = "kmpc.org.suppliers.permissive-staffing"

    /** 配置项：显式允许"enrollment 供应方缺失"运行。 */
    const val PERMISSIVE_ENROLLMENT_PROPERTY = "kmpc.org.suppliers.permissive-enrollment"

    /** 未装配供应方时的失败指引（**必须**出现在启动失败信息里）。 */
    const val FAILURE_MESSAGE: String =
        "org-structure 的供应方端口未装配：StaffingValidationPort（供应方 staffing，已交付）/" +
            "EnrollmentPort（供应方 enrollment，属 Phase 3）。" +
            "staffing 缺失说明组合根没装配 `:bounded-contexts:staffing`；" +
            "若确实要在无供应方时运行，请显式设置 " +
            "`$PERMISSIVE_STAFFING_PROPERTY=true` 与/或 `$PERMISSIVE_ENROLLMENT_PROPERTY=true`" +
            "（仅限开发与测试，生产禁止）。"
}
