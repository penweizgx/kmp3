package com.kmpc.identityaccess.infrastructure.security

import com.kmpc.identityaccess.application.port.VerificationCodeChannelUnavailableException
import com.kmpc.identityaccess.application.port.VerificationCodePort
import org.slf4j.LoggerFactory

/**
 * 验证码通道：**未配置**（默认形态）。
 *
 * ## 为什么默认是"拒绝一切"，而不是"放过一切"
 *
 * 真实短信通道需要运营商凭据，本仓库不提供；此时只有两种默认：
 * - **拒绝一切**（本实现）：注册直接 503 并说明缺什么配置。系统暂时不能用注册，
 *   但**没有任何一条认证路径被悄悄放宽**。
 * - 放过一切（"任意验证码都通过"）：注册看起来能用，实际上任何人在生产上都能
 *   用任意手机号注册账号——这是认证后门，而且它长得像"功能正常"。
 *
 * 因此这里选择前者，并把"本地怎么打开注册"写进启动 WARN 与 RUNBOOK。
 */
class UnavailableVerificationCodePort : VerificationCodePort {

    private val log = LoggerFactory.getLogger(javaClass)

    init {
        log.warn(
            "identity-access 未配置短信验证码通道（kmpc.identity.verification.mode=disabled）：" +
                "注册与短信找回会返回 503 并说明原因。本地开发/联调请显式开启调试通道：" +
                "--kmpc.identity.verification.mode=mock（接受配置的通用码，生产禁止开启）。",
        )
    }

    override fun issue(phone: String): Nothing = throw unavailable()

    override fun verify(phone: String, code: String): Nothing = throw unavailable()

    private fun unavailable() = VerificationCodeChannelUnavailableException(
        "短信验证码通道未配置：请接入真实短信供应商，或在开发/联调环境显式开启调试通道" +
            "（kmpc.identity.verification.mode=mock）。刻意不提供\"任意验证码都通过\"的默认行为——" +
            "那等于让任何人都能注册任意手机号。",
    )
}

/**
 * 验证码通道：**本地调试**（`kmpc.identity.verification.mode=mock`）。
 *
 * 接受一个**配置的通用码**（默认 `000000`），并把它打进日志，于是"用调试通道注册过"
 * 这件事在日志里留痕。构造时打印 WARN，说明当前不是真实通道。
 *
 * 刻意不做"内存里生成随机码再校验"：那会让本地联调必须去看日志抄码，
 * 而它带来的真实感是假的（真实通道的失败模式——运营商限流、模板审核、码过期——一个都没有）。
 * 通用码的取舍是明确的：**它就是一个配置项，写清楚、喊出来、默认关掉**。
 */
class MockVerificationCodePort(
    private val universalCode: String,
) : VerificationCodePort {

    private val log = LoggerFactory.getLogger(javaClass)

    init {
        require(universalCode.isNotBlank()) {
            "kmpc.identity.verification.universal-code 不能为空：调试通道靠它校验验证码"
        }
        log.warn(
            "identity-access 已开启**调试用**验证码通道（kmpc.identity.verification.mode=mock）：" +
                "通用码为「{}」，任何知道它的人都能用任意手机号注册账号。**生产环境禁止开启**。",
            universalCode,
        )
    }

    override fun issue(phone: String) {
        log.info("调试用验证码通道：手机号 {} 的验证码为通用码「{}」（未真实发送短信）", phone, universalCode)
    }

    override fun verify(phone: String, code: String): Boolean {
        val matched = code.trim() == universalCode
        if (matched) {
            log.warn("调试用验证码通道被使用：手机号 {} 用通用码通过了校验", phone)
        }
        return matched
    }
}
