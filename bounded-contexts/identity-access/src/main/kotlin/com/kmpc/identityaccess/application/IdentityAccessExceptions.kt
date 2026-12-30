package com.kmpc.identityaccess.application

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode

/**
 * 应用层异常族（**都带错误码**，见 [BizException]）。
 *
 * 刻意**不用**领域异常（`InvariantViolationException`）承担这些语义：它们描述的是
 * "与外部世界的关系"（手机号已被占用、凭据不匹配、租户不可用），而不是聚合内部不变量。
 *
 * 2026-09-18 起本族继承 [BizException]：错误码（[ErrorCode]）、HTTP 状态码与默认文案
 * 都由错误码目录统一决定，本文件只保留"这个异常携带哪些字段"与"更具体的文案"。
 * 原本散落在此的状态码映射表（401/403/409/503）已删除——那是全局 advice 的职责，
 * 放在这里就会再次出现"同一件事两处映射不一致"。
 */
sealed class IdentityAccessException(
    errorCode: ErrorCode,
    message: String = errorCode.msg,
    cause: Throwable? = null,
    messageKey: String? = null,
    messageArgs: Array<out Any> = emptyArray(),
) : BizException(errorCode, message, cause = cause, messageKey = messageKey, messageArgs = messageArgs)

/**
 * 手机号已被注册（R1）。
 *
 * 两个来源共用本异常：处理器的预检查（友好路径）与 `p_account.phone` 唯一索引冲突
 * （并发兜底路径）——对调用方而言它们是同一件事，因此必须是同一个异常类型，
 * 否则"并发注册"会以裸的数据库约束异常暴露给用户。
 */
class PhoneAlreadyRegisteredException(val phone: String, cause: Throwable? = null) :
    IdentityAccessException(
        ErrorCode.PHONE_ALREADY_REGISTERED,
        "该手机号已注册：$phone",
        cause,
        messageKey = "error.phone_already_registered.detail",
        messageArgs = arrayOf(phone),
    )

/**
 * 认证失败（账号不存在或口令不匹配）。
 *
 * **两种原因刻意合并成一条消息**：区分"手机号不存在"和"口令错误"会把登录端点变成
 * 手机号枚举接口（R1 的"手机号全局唯一=登录名"让这个信息本身就有价值）。
 */
class AuthenticationFailedException : IdentityAccessException(ErrorCode.AUTHENTICATION_FAILED)

/** 账号已禁用（R4：新认证拒绝）。 */
/**
 * 账号被禁用。与"口令错""账号不存在"**共用同一个业务码** [ErrorCode.AUTHENTICATION_FAILED]：
 * 状态码归类收口后 `401` 只保留"没有可用凭据"这一件事，认证的**具体**原因由业务码 + 文案承担；
 * 而且三者文案一致本身就是**防手机号枚举**的要求（否则能靠提示区分"账号存在但被禁用"）。
 */
class AccountDisabledException(val accountId: Long) :
    IdentityAccessException(ErrorCode.AUTHENTICATION_FAILED)

/**
 * 短信验证码不正确或已过期。
 *
 * 与"通道未配置"（`VerificationCodeChannelUnavailableException`）**必须分开**：
 * 前者是用户输错了（400，重试即可），后者是运维没配好（503，重试无用）。
 * 混在一起会让排查方向完全跑偏——曾经这类"看起来像用户错误"的配置问题，
 * 最后都是在翻运维配置而不是翻用户操作。
 */
class InvalidVerificationCodeException(val phone: String) :
    IdentityAccessException(
        ErrorCode.VERIFICATION_CODE_INVALID,
        "短信验证码不正确或已过期",
        messageKey = ErrorCode.VERIFICATION_CODE_INVALID.messageKey,
    )

/** 账号不存在（受保护端点里出现时表示令牌指向一个已被删除的账号）。 */
class AccountNotFoundException(val accountId: Long) :
    IdentityAccessException(
        ErrorCode.ACCOUNT_NOT_FOUND,
        "账号不存在：$accountId",
        messageKey = "error.account_not_found.detail",
        messageArgs = arrayOf(accountId),
    )

/** 角色不存在（按 code 查找失败）。 */
/**
 * 角色不存在。
 *
 * [roleRef] 是"用哪个入口找的"：按 id 找就是 id，按 code 找就是 code——
 * 两种入口都抛本异常，报错里带上调用方实际用的那个引用才好排查。
 */
class RoleNotFoundException(val roleRef: String) :
    IdentityAccessException(
        ErrorCode.ROLE_NOT_FOUND,
        "角色不存在：$roleRef",
        messageKey = "error.role_not_found.detail",
        messageArgs = arrayOf(roleRef),
    )

/** 角色 code 在该租户内已存在（蓝图 C9：Define 校验「角色code已存在」）。 */
class RoleCodeAlreadyExistsException(val code: String) :
    IdentityAccessException(
        ErrorCode.ROLE_CODE_ALREADY_EXISTS,
        "角色 code 已存在：$code",
        messageKey = "error.role_code_already_exists.detail",
        messageArgs = arrayOf(code),
    )

/**
 * 角色模板不存在（2026-10-03，S2：采用/恢复默认/定制守卫都要读模板行）。
 *
 * ## 为什么它与「角色不存在」必须是两个码
 *
 * 两者的处置完全不同：角色不存在是**用户选错了对象**（刷新列表即可），
 * 而模板不存在是**平台侧数据/登记出了问题**（`p_role_template` 被误删、
 * 启动登记失败、库还没建）——用户无从修复，要看服务端日志与登记器输出。
 * 合并成一个码会让"模板登记失败"伪装成"角色配置错误"，把排查方向带偏。
 *
 * [templateRef] 是"用哪个入口找的"：通常是 `templateCode`；恢复默认时可能是
 * "代码（角色 xxx 引用的模板不存在）"这样带上下文的描述。
 */
class RoleTemplateNotFoundException(val templateRef: String) :
    IdentityAccessException(
        ErrorCode.ROLE_TEMPLATE_NOT_FOUND,
        "角色模板不存在：$templateRef",
        messageKey = "error.role_template_not_found.detail",
        messageArgs = arrayOf(templateRef),
    )

/**
 * 角色模板**标识**已被占用（2026-11-04，PC1 定义入口）。
 *
 * 与 [RoleCodeAlreadyExistsException] **刻意分开**：后者是"采用时写进角色 `code` 的值"
 * 被某个模板占用（跨层引用键冲突），前者是模板标识 `tpl.*` 本身已存在。两个键不同、
 * 修复动作也不同（换标识 vs 换角色 `code`）。
 *
 * 查重必须**含退役模板**：退役模板仍可能被存量租户角色引用（`TM-5` 不撤权），
 * 标识被复用会让"同一个标识在不同时间指向两个角色"这件事在事件流里不可分辨。
 */
class RoleTemplateCodeAlreadyExistsException(val templateCode: String) :
    IdentityAccessException(
        ErrorCode.ROLE_TEMPLATE_CODE_ALREADY_EXISTS,
        "角色模板标识已存在：$templateCode",
        messageKey = "error.role_template_code_already_exists.detail",
        messageArgs = arrayOf(templateCode),
    )

/** 越权操作（如禁用自身）。 */
class OperationNotPermittedException(message: String) :
    IdentityAccessException(ErrorCode.OPERATION_NOT_PERMITTED, message)
