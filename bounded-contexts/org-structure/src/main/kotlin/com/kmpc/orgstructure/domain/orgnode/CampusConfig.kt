package com.kmpc.orgstructure.domain.orgnode

import com.kmpc.contracts.vo.SchoolStage
import java.math.BigDecimal

/**
 * 校区扩展配置的注册表与领域值对象。
 *
 * `stage` 是唯一保留键：它虽然存放在 `config_json` 中，但在聚合里仍是强类型
 * [OrgNode.stage]，不能经通用配置接口修改。
 */
enum class CampusConfigType { TEXT, INT, BOOL, SELECT }

/** SELECT 配置项的候选项。 */
data class CampusConfigOption(
    val value: String,
    val label: String,
)

/** 一个校区配置项的声明。范围字段按类型解释，未使用的字段保持 null / 空集合。 */
data class CampusConfigKey(
    val key: String,
    val type: CampusConfigType,
    val required: Boolean,
    val label: String,
    val options: List<CampusConfigOption> = emptyList(),
    val min: Int? = null,
    val max: Int? = null,
    val maxLength: Int? = null,
    val reserved: Boolean = false,
)

/** 领域层的配置值；`SELECT` 与 `TEXT` 共用 [Text]。 */
sealed interface CampusConfigValue {
    data class Text(val value: String) : CampusConfigValue
    data class IntValue(val value: Int) : CampusConfigValue
    data class BooleanValue(val value: Boolean) : CampusConfigValue

    /** 转成 JSON / 读模型可承载的原生值。 */
    fun toRaw(): Any = when (this) {
        is Text -> value
        is IntValue -> value
        is BooleanValue -> value
    }
}

/**
 * 配置注册表：新增配置项只改这里，必须经过同一套校验才能进入聚合。
 *
 * [parseRaw] 供入站适配器使用；[validate] 供聚合对已强类型化的值再做一次守卫。
 * `null` 的语义是“清空”，不是“无此键”。
 */
object CampusConfigRegistry {
    const val STAGE_KEY = "stage"
    const val PARENT_STUDENT_PROFILE_ENABLED_KEY = "parentStudentProfileEnabled"
    const val PARENT_ATTENDANCE_ENABLED_KEY = "parentAttendanceEnabled"
    const val PARENT_BILLING_ENABLED_KEY = "parentBillingEnabled"

    val KEYS: List<CampusConfigKey> = listOf(
        CampusConfigKey(
            key = STAGE_KEY,
            type = CampusConfigType.SELECT,
            required = true,
            label = "学段",
            options = SchoolStage.entries.map { CampusConfigOption(it.name, it.displayName()) },
            reserved = true,
        ),
        CampusConfigKey("capacity", CampusConfigType.INT, required = false, label = "容量", min = 0, max = 100_000),
        CampusConfigKey("logoUrl", CampusConfigType.TEXT, required = false, label = "校徽", maxLength = 500),
        CampusConfigKey("contactName", CampusConfigType.TEXT, required = false, label = "联系人", maxLength = 64),
        CampusConfigKey("contactPhone", CampusConfigType.TEXT, required = false, label = "联系电话", maxLength = 32),
        CampusConfigKey(
            "licenseNo",
            CampusConfigType.TEXT,
            required = false,
            label = "许可证 / 统一社会信用代码",
            maxLength = 64,
        ),
        CampusConfigKey(
            PARENT_STUDENT_PROFILE_ENABLED_KEY,
            CampusConfigType.BOOL,
            required = false,
            label = "家长查看学生档案",
        ),
        CampusConfigKey(
            PARENT_ATTENDANCE_ENABLED_KEY,
            CampusConfigType.BOOL,
            required = false,
            label = "家长查看考勤状况",
        ),
        CampusConfigKey(
            PARENT_BILLING_ENABLED_KEY,
            CampusConfigType.BOOL,
            required = false,
            label = "家长查看财务状态",
        ),
    )

    val BY_KEY: Map<String, CampusConfigKey> = KEYS.associateBy { it.key }

    fun require(key: String): CampusConfigKey = BY_KEY[key] ?: throw UnknownCampusConfigKeyException(key)

    /**
     * 校验一个来自 JSON / 表单的原始值，并转成领域值。
     *
     * 未知键、保留键、类型或范围错误统一抛 `90001`。数值只接受可精确表示的整数；
     * `3.0` 可接受，`3.5` 不会被静默截断。
     */
    fun parseRaw(key: String, raw: Any?): CampusConfigValue? {
        val definition = require(key)
        if (definition.reserved) throw ReservedCampusConfigKeyException(key)
        if (raw == null) return clearValue(definition)

        val parsed = when (definition.type) {
            CampusConfigType.TEXT -> (raw as? String)?.let(CampusConfigValue::Text)
            CampusConfigType.INT -> parseInteger(raw)?.let(CampusConfigValue::IntValue)
            CampusConfigType.BOOL -> (raw as? Boolean)?.let(CampusConfigValue::BooleanValue)
            CampusConfigType.SELECT -> (raw as? String)?.let(CampusConfigValue::Text)
        } ?: throw InvalidCampusConfigValueException(key, "值的类型与 ${definition.type} 不匹配")

        validate(definition, parsed)
        return parsed
    }

    /** 校验聚合内的强类型配置值。`null` 仅允许用于清空非必填键。 */
    fun validate(key: String, value: CampusConfigValue?) {
        val definition = require(key)
        if (definition.reserved) throw ReservedCampusConfigKeyException(key)
        if (value == null) {
            clearValue(definition)
            return
        }
        validate(definition, value)
    }

    private fun clearValue(definition: CampusConfigKey): CampusConfigValue? {
        if (definition.required) throw RequiredCampusConfigKeyException(definition.key)
        return null
    }

    private fun validate(definition: CampusConfigKey, value: CampusConfigValue) {
        when (definition.type) {
            CampusConfigType.TEXT -> {
                val text = value as? CampusConfigValue.Text
                    ?: throw InvalidCampusConfigValueException(definition.key, "值的类型与 TEXT 不匹配")
                val maxLength = definition.maxLength
                if (maxLength != null && text.value.length > maxLength) {
                    throw InvalidCampusConfigValueException(
                        definition.key,
                        "长度不能超过 $maxLength 个字符（当前 ${text.value.length}）",
                    )
                }
            }

            CampusConfigType.INT -> {
                val number = value as? CampusConfigValue.IntValue
                    ?: throw InvalidCampusConfigValueException(definition.key, "值的类型与 INT 不匹配")
                if (definition.min != null && number.value < definition.min) {
                    throw InvalidCampusConfigValueException(definition.key, "不能小于 ${definition.min}")
                }
                if (definition.max != null && number.value > definition.max) {
                    throw InvalidCampusConfigValueException(definition.key, "不能大于 ${definition.max}")
                }
            }

            CampusConfigType.BOOL -> if (value !is CampusConfigValue.BooleanValue) {
                throw InvalidCampusConfigValueException(definition.key, "值的类型与 BOOL 不匹配")
            }

            CampusConfigType.SELECT -> {
                val text = value as? CampusConfigValue.Text
                    ?: throw InvalidCampusConfigValueException(definition.key, "值的类型与 SELECT 不匹配")
                if (definition.options.none { it.value == text.value }) {
                    throw InvalidCampusConfigValueException(
                        definition.key,
                        "不是合法候选值（可选值：${definition.options.joinToString(" / ") { it.value }}）",
                    )
                }
            }
        }
    }

    private fun parseInteger(raw: Any): Int? {
        if (raw !is Number) return null
        val decimal = try {
            BigDecimal(raw.toString())
        } catch (_: NumberFormatException) {
            return null
        }
        return try {
            decimal.intValueExact()
        } catch (_: ArithmeticException) {
            null
        }
    }

    private fun SchoolStage.displayName(): String = when (this) {
        SchoolStage.KINDERGARTEN -> "幼儿园"
        SchoolStage.PRIMARY -> "小学"
        SchoolStage.JUNIOR -> "初中"
        SchoolStage.SENIOR -> "高中"
        SchoolStage.TRAINING -> "培训机构"
    }
}
