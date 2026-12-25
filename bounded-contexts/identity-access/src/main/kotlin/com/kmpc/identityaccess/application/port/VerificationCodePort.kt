package com.kmpc.identityaccess.application.port

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode

/**
 * 短信验证码端口（注册 / 后续的短信找回都走它）。
 *
 * ## 为什么是一个端口而不是"直接调短信 SDK"
 *
 * 验证码通道是**外部依赖**（运营商/云短信），它有三种截然不同的运行形态：
 * 真实通道、本地调试通道（通用码）、以及**尚未配置**。把形态收进端口，才能让
 * "未配置"这一种表现得**响亮**（注册直接失败并说明原因），而不是静默地
 * "任何验证码都通过"——后者是典型的认证后门，且上线前不会被发现。
 *
 * ## 通用码（调试用）的口径
 *
 * 调试通道接受一个**配置的通用码**（`kmpc.identity.verification.universal-code`，
 * 默认 `000000`），而不是"任意验证码都通过"。两者的区别很实际：
 * - 通用码：知道它是调试配置、且**能在日志里看到它被使用**（实现会打 WARN）；
 * - 任意码：任何人在生产上随便填 6 位数字就能注册任意手机号。
 *
 * 调试通道默认**关闭**（`kmpc.identity.verification.mode=disabled`），开启时启动打印 WARN。
 */
interface VerificationCodePort {

    /**
     * 发送验证码到该手机号（真实通道调用短信服务；调试通道只记日志）。
     *
     * @throws VerificationCodeChannelUnavailableException 通道未配置
     */
    fun issue(phone: String)

    /**
     * 校验验证码。
     *
     * 返回 `false` 表示"码不对或已过期"，调用方据此拒绝注册；
     * 通道未配置时抛 [VerificationCodeChannelUnavailableException]（**不是**返回 false）——
     * 两者必须可区分：前者是用户输错了，后者是运维没配好，混在一起会让排查方向完全跑偏。
     */
    fun verify(phone: String, code: String): Boolean
}

/**
 * 验证码通道不可用（未配置真实通道、也未显式开启调试通道）。
 *
 * 映射为 HTTP **503**（而不是 400/500）：请求本身没错、服务端也没崩，
 * 缺的是**部署侧的一项配置**，客户端重试不会有帮助。
 */
class VerificationCodeChannelUnavailableException(message: String) :
    BizException(ErrorCode.VERIFICATION_CHANNEL_UNAVAILABLE, message)
