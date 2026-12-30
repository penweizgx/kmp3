package com.kmpc.orgstructure.domain.clazz

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode

/**
 * 班级读写路径统一使用的资源缺失异常（`20002`）。
 *
 * 放在领域包而不是 api 包：它表达的是**领域事实**（"这个班级不在本租户的班级集合里"），
 * 无论从 REST、事件监听还是将来的批处理入口发现它，都是同一件事——放在 api 包会让应用层
 * 与适配器为了报这个错而反向依赖入站协议（与 `NodeNotFoundException` 同一条理由）。
 */
class ClazzNotFoundException(clazzId: Long) :
    BizException(
        ErrorCode.CLAZZ_NOT_FOUND,
        "班级不存在：$clazzId",
        messageKey = "error.clazz_not_found.detail",
        messageArgs = arrayOf(clazzId),
    )

/**
 * 班级引用的学期不存在（`20004`）。
 *
 * `startTermId` / `endTermId` 是班级**唯一的时间锚**（V4 班级不存任何日期），
 * 因此"学期不存在"必须响亮失败：静默跳过会让班级落进一个无法解释的年级。
 */
class ClazzTermNotFoundException(termId: Long) :
    BizException(
        ErrorCode.ACADEMIC_TERM_NOT_FOUND,
        "学期不存在：$termId",
        messageKey = "error.academic_term_not_found.detail",
        messageArgs = arrayOf(termId),
    )

/**
 * 年级不在校区年级域内（`20011`）。
 *
 * 三种触发场景合并成一个码（见 [ErrorCode.CLAZZ_GRADE_LEVEL_OUT_OF_DOMAIN]）：
 * 年级 code 不属于本学段、校区学段未设置、以及给培训机构校区填了年级域里的年级。
 * 消息带上**可执行的原因**，因为前端要把它显示在"年级"这一项旁边。
 */
class ClazzGradeLevelOutOfDomainException(
    val submittedGradeLevel: String?,
    reason: String,
) : BizException(
    ErrorCode.CLAZZ_GRADE_LEVEL_OUT_OF_DOMAIN,
    if (submittedGradeLevel.isNullOrBlank()) {
        "班级年级不合法：$reason"
    } else {
        "班级年级「$submittedGradeLevel」不合法：$reason"
    },
)

/**
 * 班级侧的业务规则拒绝统一 `90001`（与学期侧 `requireTermRule` 同口径）。
 *
 * 依据 README §9 的错误码口径：**参数 / 组合非法与各类守卫拒绝统一 `90001`**
 * （升级制缺起始年级以外的形状错误、`TRAINING` 学段建升级制班、起始学期非升级型、
 * 名称含年级名、容量越界、不可改字段的变更、状态机非法迁移…）。
 *
 * 与 `requireInvariant`（`90008`）的分工：`90001` 是"请求内容 / 组合不合法"，
 * `90008` 留给"这条数据当前状态不满足不变量"这类通用守卫。
 * `20011`（年级域）单独成码，因为它要精确定位到表单上的一项。
 */
internal fun requireClazzRule(condition: Boolean, message: String) {
    if (!condition) throw BizException(ErrorCode.PARAM_INVALID, message)
}
