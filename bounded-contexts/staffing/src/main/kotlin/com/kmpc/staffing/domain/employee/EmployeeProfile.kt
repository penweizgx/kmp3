package com.kmpc.staffing.domain.employee

import com.kmpc.platform.domain.requireInvariant

/**
 * 员工性别。
 *
 * 用**枚举**而不是自由文本：性别是有限的取值集合，存字符串会让 `男`/`M`/`MALE` 同时进库，
 * 而任何按性别做的统计都要写三个条件。
 *
 * [UNKNOWN] 而不是 null：`null` 在 Kotlin 里表达"没填"，但性别是个**可选字段**，
 * 业务上"未填写"与"未知"是同一件事，多一层可空只会让调用方到处写 `?:`。
 * （注意：字段本身仍可为 null——存量数据与"建档时先不填"都要能表达，
 * 见 [EmployeeProfile.gender]。）
 */
enum class Gender(
    /** 中文展示名。 */
    val displayName: String,
) {
    /** 男。 */
    MALE("男"),

    /** 女。 */
    FEMALE("女"),

    /** 未知 / 未填写。 */
    UNKNOWN("未知"),
}

/**
 * 员工档案值对象（聚合内整体替换语义，集中执行校验）。
 * `name`/`phone`/`onboardedAt` 必填；手机号规则本地复述（不直接依赖 identity）。详见 `docs/backend/design-notes/staffing.md`。
 */
data class EmployeeProfile(
    /** 姓名。 */
    val name: String,
    /** 手机号（**已归一化**：纯 11 位数字）。 */
    val phone: String,
    /** 性别；null 表示未填写。 */
    val gender: Gender? = null,
    /** 身份证号；null 表示未填写。**明文存**，展示时脱敏。 */
    val idCardNo: String? = null,
    /** 居住地址。 */
    val address: String? = null,
    /** 入职时间（业务语义的时间，与 `opt_created_at` 无关）。 */
    val onboardedAt: java.time.Instant,
) {

    init {
        val normalizedName = name.trim()
        requireInvariant(normalizedName.isNotEmpty(), "员工姓名不能为空")
        requireInvariant(
            normalizedName.length <= MAX_NAME_LENGTH,
            "员工姓名不得超过 $MAX_NAME_LENGTH 个字符",
        )

        requireInvariant(phone.isNotEmpty(), "员工手机号不能为空")
        requireInvariant(
            PHONE_PATTERN.matches(phone),
            "员工手机号格式不正确（应为 11 位中国大陆号码）：$phone",
        )

        idCardNo?.let { raw ->
            val normalized = raw.trim()
            requireInvariant(normalized.isNotEmpty(), "身份证号不能是空白字符串（不填就传 null）")
            requireInvariant(
                normalized.length <= MAX_ID_CARD_LENGTH,
                "身份证号不得超过 $MAX_ID_CARD_LENGTH 个字符",
            )
        }

        address?.let { raw ->
            requireInvariant(
                raw.trim().length <= MAX_ADDRESS_LENGTH,
                "居住地址不得超过 $MAX_ADDRESS_LENGTH 个字符",
            )
        }
    }

    /** 归一化后的姓名（去首尾空白）。 */
    val normalizedName: String get() = name.trim()

    companion object {

        /** 姓名长度上限（与 `t_employee.employee_name` 的列宽一致）。 */
        const val MAX_NAME_LENGTH = 50

        /** 身份证号长度上限（与 `t_employee.id_card_no` 的列宽一致）。 */
        const val MAX_ID_CARD_LENGTH = 32

        /** 居住地址长度上限（与 `t_employee.address` 的列宽一致）。 */
        const val MAX_ADDRESS_LENGTH = 200

        /**
         * 中国大陆手机号：11 位，1 开头，第二位 3~9。
         *
         * 与 identity 的 `PhoneNumber.PATTERN` **逐字一致**（口径：收紧到号段白名单会把
         * 虚拟运营商号段挡在外面，放宽到"任意数字"就失去了校验的意义）。
         * 两边各有单测钉住；改一处必须改另一处。
         */
        private val PHONE_PATTERN = Regex("^1[3-9]\\d{9}$")

        /**
         * 归一化手机号（去空格/连字符）。
         *
         * 与 identity 的 `PhoneNumber.of` 同一手法：用户输入的格式差异不应产生
         * "两个看起来一样的手机号"（那会让租户内唯一性判定失效）。
         */
        fun normalizePhone(raw: String): String =
            raw.filterNot { it == ' ' || it == '-' || it == '\t' }
    }
}
