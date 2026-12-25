package com.kmpc.identityaccess.infrastructure.notification

import com.kmpc.contracts.port.NotificationPort
import com.kmpc.contracts.port.NotificationTemplate
import org.slf4j.LoggerFactory

/**
 * 通知通道：**未配置**（默认形态）。
 *
 * ## 为什么默认是"静默返回 false"，而不是像验证码那样抛异常
 *
 * 验证码端口未配置时**必须抛异常**（注册直接失败）：它是安全边界，
 * 静默放过等于认证后门。通知端口恰好相反——它是**副作用**：
 * 账号已经建好了，短信发不出去不该让整个业务失败，否则管理员重试只会"再建一次"。
 *
 * 因此这里只记 WARN 并返回 `false`，由调用方把 `notified = false` 回报给前端，
 * 提示管理员用其他方式把初始口令告诉员工（或让员工走"忘记密码"）。
 * 对照表见 `NotificationPort` 的 KDoc。
 */
class UnavailableNotificationPort : NotificationPort {

    private val log = LoggerFactory.getLogger(javaClass)

    init {
        log.warn(
            "identity-access 未配置通知通道（kmpc.identity.notification.mode=disabled）：" +
                "代建账号的初始口令不会下发。本地开发/联调请显式开启调试通道：" +
                "--kmpc.identity.notification.mode=mock（只打日志，不真实发送）。",
        )
    }

    override fun sendSms(to: String, template: NotificationTemplate, params: Map<String, String>): Boolean {
        log.warn(
            "通知未下发（通道未配置）：手机号 {}，模板 {}（kmpc.identity.notification.mode=disabled）",
            to,
            template.code,
        )
        return false
    }
}

/**
 * 通知通道：**本地调试**（`kmpc.identity.notification.mode=mock`）。
 *
 * 只把"将要发送的内容"打进日志，不真实调用任何短信服务。构造时打印 WARN 说明它不是真实通道。
 *
 * ## 为什么把参数一起打进日志（含初始口令）
 *
 * 调试通道存在的唯一理由就是"本地联调时能拿到那个口令"。
 * 不打出来，本地就得去翻数据库或改代码；而它本来就是**明文存不进库**的一次性口令
 * （identity 只存哈希）。代价必须写清楚：**这条日志里有明文口令，生产禁止开启本通道**。
 */
class MockNotificationPort : NotificationPort {

    private val log = LoggerFactory.getLogger(javaClass)

    init {
        log.warn(
            "identity-access 已开启**调试用**通知通道（kmpc.identity.notification.mode=mock）：" +
                "短信只写日志、不真实发送，且**日志里会出现明文初始口令**。**生产环境禁止开启**。",
        )
    }

    override fun sendSms(to: String, template: NotificationTemplate, params: Map<String, String>): Boolean {
        val missing = template.requiredParams - params.keys
        if (missing.isNotEmpty()) {
            // 缺参数是**调用方的 bug**（模板契约没被遵守），但它不该让业务失败——
            // 因此记 ERROR 级别的可观测信号，仍然返回 true（"已交给通道"这件事确实发生了）
            log.error(
                "通知模板 {} 缺少必需参数 {}：本次短信内容会不完整（手机号 {}）",
                template.code,
                missing,
                to,
            )
        }
        log.info(
            "调试用通知通道：向 {} 发送模板 {}，参数 {}（未真实发送短信）",
            to,
            template.code,
            params,
        )
        return true
    }
}
