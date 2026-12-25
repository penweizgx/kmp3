package com.kmpc.platform.outbox

import com.kmpc.platform.outbox.codec.JacksonOutboxEventCodec
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.context.annotation.Bean

/**
 * 测试用组合根：包路径位于 `com.kmpc.platform.outbox` 之下，
 * 因此默认实体扫描即可覆盖 `com.kmpc.platform.outbox.jpa` 中的全部实体。
 *
 * `open` 是必需的：`@SpringBootApplication` 默认 `proxyBeanMethods = true`，属于 full 模式配置类，
 * Spring 需要 CGLIB 增强它来拦截 `@Bean` 方法，而 Kotlin 类默认 final。
 * 生产代码里的 app 模块由 `kotlin("plugin.spring")` 自动 open，测试模块没有该插件，故显式声明。
 * （平台模块自身的 `@AutoConfiguration` 不受影响：它固定 `proxyBeanMethods = false`。）
 */
@SpringBootApplication
open class OutboxTestApplication {

    /**
     * 测试事件类型注册：与生产用法一致——上下文只提供 [OutboxEventTypeRegistrar]，
     * 编解码器由 Outbox 基座装配。`open` 与类同理：full 模式配置类的 `@Bean` 方法不得为 final。
     */
    @Bean
    open fun testEventTypeRegistrar(): OutboxEventTypeRegistrar = OutboxEventTypeRegistrar { codec ->
        registerTestEventTypes(codec)
    }
}

/** 注册测试事件类型（各测试若需自建编解码器也复用此清单）。 */
fun registerTestEventTypes(codec: JacksonOutboxEventCodec): JacksonOutboxEventCodec = codec
    .register(ORDER_PLACED_TYPE, OrderPlacedEvt::class)
    .register(TENANT_REGISTERED_TYPE, TenantRegisteredEvt::class)

/** 租户业务事件类型名。 */
const val ORDER_PLACED_TYPE = "test.order.placed"

/** 平台事件类型名。 */
const val TENANT_REGISTERED_TYPE = "test.tenant.registered"
