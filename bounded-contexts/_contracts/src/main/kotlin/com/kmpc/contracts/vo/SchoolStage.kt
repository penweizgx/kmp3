package com.kmpc.contracts.vo

/**
 * 校区学段：一个校区"办的是哪一档学校"，**决定该校区所有班级可用的年级域**。
 *
 * ## 一个校区一个学段（本阶段口径）
 *
 * 完全中学（初中+高中）在本阶段按**两个校区**建（历史包袱最重的那类学校也确实这么管），
 * 因此 `stage` 是校区上的**单值**属性而不是多值集合；相应地"校区学段建错"的处置是
 * **为新学段新建一个校区**，而不是改历史校区的学段——否则历史班级的派生年级会被重解释
 * （见修改校区学段端点只在**该校区尚无班级**时允许）。
 *
 * ## 与年级域的关系
 *
 * [grades] 就是该学段的年级域：升级制班级的起始年级必须落在其中，升级派生也在其中步进。
 * `TRAINING` 没有年级域（培训机构不分年级），因此**培训机构校区不得创建升级制班级**——
 * 没有年级域就没有升级轴，这条不是限制而是模型自洽的要求。
 *
 * ## 落库与传输
 *
 * 枚举名即落库值（`t_org_node.config_json` 的保留键 `stage`，扁平 JSON 对象），也是 API 传输值；
 * 不用中文名做存储值，避免将来改展示文案变成数据迁移。
 * （旧列 `t_org_node.school_stage` 自 2026-10-02 起**停止读写**，保留一个发布周期用于回滚。）
 */
enum class SchoolStage(
    /** 该学段的年级域；`TRAINING` 为空集合。 */
    val grades: List<GradeLevel>,
) {
    /** 幼儿园：托班~大班。 */
    KINDERGARTEN(grades = listOf(GradeLevel.K1, GradeLevel.K2, GradeLevel.K3, GradeLevel.K4)),

    /** 小学：一年级~六年级。 */
    PRIMARY(grades = listOf(GradeLevel.P1, GradeLevel.P2, GradeLevel.P3, GradeLevel.P4, GradeLevel.P5, GradeLevel.P6)),

    /** 初中：初一~初三。 */
    JUNIOR(grades = listOf(GradeLevel.J1, GradeLevel.J2, GradeLevel.J3)),

    /** 高中：高一~高三（`ordinal` 4~6，与中学六年制对齐，见 [GradeLevel]）。 */
    SENIOR(grades = listOf(GradeLevel.S4, GradeLevel.S5, GradeLevel.S6)),

    /**
     * 培训机构：**无年级域**。
     *
     * 非升级制班级的 `gradeLevel` 在此为**自由文本**（如"成人班""三年级"），可空，
     * 字段长度按普通文本校验即可；升级制班级在本学段直接拒绝（`90001`）。
     */
    TRAINING(grades = emptyList()),
    ;

    /** 是否有年级域；`false` 时该校区不得创建升级制班级。 */
    val hasGradeDomain: Boolean get() = grades.isNotEmpty()

    /**
     * 按 `ordinal` 在本学段年级域内取年级；越界返回 `null`。
     *
     * 升级派生用它：目标序号落在域外即"已越界"（读侧给 `graduationWarning`、提示应结班），
     * **不抛异常**——历史班级跨过学段边界是正常业务事实，读侧要能表达它。
     */
    fun gradeByOrdinal(ordinal: Int): GradeLevel? = grades.firstOrNull { it.ordinal == ordinal }

    /** 按 `code` 在本学段年级域内取年级；`code` 不属于本学段（或不存在）时返回 `null`。 */
    fun gradeOf(code: String): GradeLevel? {
        val level = GradeLevel.of(code) ?: return null
        return grades.firstOrNull { it.code == level.code }
    }

    companion object {
        /**
         * 按落库/传输值解析学段；大小写不敏感、忽略首尾空白。
         *
         * 未知值返回 `null`，由调用方决定报什么错（新建校区时 `stage` 必填且必须合法）。
         */
        fun of(value: String): SchoolStage? {
            val normalized = value.trim()
            return entries.firstOrNull { it.name.equals(normalized, ignoreCase = true) }
        }
    }
}
