package com.kmpc.platform.domain

import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertTrue

class AggregateRootContractTest {

    @Test
    fun `领域契约保持接口形态`() {
        assertTrue(AggregateRoot::class.java.isInterface, "AggregateRoot 必须是接口")
        assertTrue(DomainEvent::class.java.isInterface, "DomainEvent 必须是接口")
        assertTrue(Command::class.java.isInterface, "Command 必须是接口")
        assertTrue(CommandBus::class.java.isInterface, "CommandBus 必须是接口")
        assertTrue(CommandHandler::class.java.isInterface, "CommandHandler 必须是接口")
    }

    @Test
    fun `聚合基类是抽象类且不可直接实例化`() {
        assertTrue(Modifier.isAbstract(BaseAggregateRoot::class.java.modifiers))
    }
}
