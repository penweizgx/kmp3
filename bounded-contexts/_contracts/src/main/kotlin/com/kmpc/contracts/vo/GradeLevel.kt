package com.kmpc.contracts.vo

/**
 * 年级常量（不落库，前后端同口径）；[code] 为唯一键，[ordinal] 仅在同学段内用于升级步进。
 * 各学段序号范围（含高中 4~6）与选型理由见 `docs/backend/design-notes/contracts.md` §4.5。
 */
data class GradeLevel(
    /** 稳定编码，落库与 API 传输都用它（`clazz.start_grade_level` / `grade_level`）。 */
    val code: String,
    /** 学段年级域内的绝对序号，用于升级步进（见类注释里的高中 4~6 口径）。 */
    val ordinal: Int,
    /** 展示名；同一 `code` 的展示名将来可能调整（如"高一"↔"4 年级"），**不落库**。 */
    val displayName: String,
) {
    companion object {
        // 幼儿园：托班→大班
        val K1 = GradeLevel(code = "K1", ordinal = 1, displayName = "托班")
        val K2 = GradeLevel(code = "K2", ordinal = 2, displayName = "小班")
        val K3 = GradeLevel(code = "K3", ordinal = 3, displayName = "中班")
        val K4 = GradeLevel(code = "K4", ordinal = 4, displayName = "大班")

        // 小学：一年级→六年级
        val P1 = GradeLevel(code = "P1", ordinal = 1, displayName = "一年级")
        val P2 = GradeLevel(code = "P2", ordinal = 2, displayName = "二年级")
        val P3 = GradeLevel(code = "P3", ordinal = 3, displayName = "三年级")
        val P4 = GradeLevel(code = "P4", ordinal = 4, displayName = "四年级")
        val P5 = GradeLevel(code = "P5", ordinal = 5, displayName = "五年级")
        val P6 = GradeLevel(code = "P6", ordinal = 6, displayName = "六年级")

        // 初中：初一→初三
        val J1 = GradeLevel(code = "J1", ordinal = 1, displayName = "初一")
        val J2 = GradeLevel(code = "J2", ordinal = 2, displayName = "初二")
        val J3 = GradeLevel(code = "J3", ordinal = 3, displayName = "初三")

        // 高中：序号与中学六年制对齐（4~6）
        val S4 = GradeLevel(code = "S4", ordinal = 4, displayName = "高一")
        val S5 = GradeLevel(code = "S5", ordinal = 5, displayName = "高二")
        val S6 = GradeLevel(code = "S6", ordinal = 6, displayName = "高三")

        /** 全部年级；`SchoolStage` 的年级域从这里取子集。 */
        val all: List<GradeLevel> = listOf(K1, K2, K3, K4, P1, P2, P3, P4, P5, P6, J1, J2, J3, S4, S5, S6)

        /**
         * 按 `code` 反查年级；大小写不敏感、忽略首尾空白（入参来自 HTTP，宽容解析）。
         *
         * 未知 `code` 返回 `null`——由调用方决定是"报 20011 越界"还是"非升级制自由文本"，
         * 常量本身不替业务做判断。
         */
        fun of(code: String): GradeLevel? {
            val normalized = code.trim()
            return all.firstOrNull { it.code.equals(normalized, ignoreCase = true) }
        }
    }
}
