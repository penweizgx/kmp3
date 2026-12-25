package com.kmpc.contracts.vo

/**
 * 班级类型（org-structure 聚合不变量，V4 单层模型）。
 *
 * ## 为什么类型在聚合里，而"年级"不是
 *
 * 类型决定**年级怎么来**，因此它是不变量：
 *
 * - [PROMOTION] 升级制：年级由「起始年级 + 学年差」**派生**（`ClazzGradePolicy`），
 *   展示名合成 `${年级名}·${班级名}`（"中班·太阳班"），班级**必须**有起始年级与
 *   起始学期（起始学期必须是升级型学期）。
 * - [NON_PROMOTION] 非升级制：年级只是**静态标签**（"三年级数学提高班"的"三年级"、
 *   少儿美术班可以没有），不参与派生、不参与展示名合成，展示名就是班级名本身。
 *
 * ## 为什么它必须是跨上下文共享枚举
 *
 * 消费方（staffing 任教分配、enrollment 分班、attendance 点名）都要回答"这个班会不会升级"，
 * 才能判断"跨学年的任教/归属是否仍然成立"。把它定义在 org 域内会迫使消费方各自复制一份，
 * 于是 `_contracts/vo` 是它唯一的家——与 [OrgNodeType] 同一套做法。
 */
enum class ClazzType {
    /** 升级制：随学年自动升一级（幼儿园/小学/初中的常规班）。 */
    PROMOTION,

    /** 非升级制：年级是静态标签，不随学年变化（培训机构课程班、提高班）。 */
    NON_PROMOTION
    ;

    /** 是否参与年级派生与展示名合成（只有升级制参与）。 */
    val promotes: Boolean get() = this == PROMOTION

    companion object {
        /** 按存值解析；未知值返回 `null`（不抛异常，便于读侧容错与迁移期兼容）。 */
        fun of(value: String?): ClazzType? =
            entries.firstOrNull { it.name.equals(value?.trim(), ignoreCase = true) }
    }
}
