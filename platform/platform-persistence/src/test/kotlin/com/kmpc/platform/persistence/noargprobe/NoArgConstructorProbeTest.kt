package com.kmpc.platform.persistence.noargprobe

import com.kmpc.platform.persistence.mapping.MappingTestBase
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertEquals

/**
 * 无参构造探针：主构造参数**没有默认值**的实体能不能被 Hibernate 正确读回。
 *
 * Kotlin 只在"所有主构造参数都有默认值"时才额外生成无参构造，
 * 因此这类实体要么靠 `plugin.jpa` 补一个无参构造，要么直接不能用。
 * 本用例断言的是**期望行为**（能正确读回），用来验证插件是否真的解决了问题；
 * 若没有插件时不报错却读回默认值，这里会立刻失败——静默错数据比启动失败危险得多。
 */
@SpringBootTest(classes = [NoArgProbeApplication::class])
class NoArgConstructorProbeTest : MappingTestBase() {

    @Test
    fun `主构造参数无默认值的实体能被正确读回`() {
        committed {
            inTenant {
                entityManager.createNativeQuery(
                    "insert into t_map_noarg_probe (id, label) values (1, 'hello')"
                ).executeUpdate()
            }
        }
        clearPersistenceContext()

        val loaded = inTenant { entityManager.find(NoArgProbeEntity::class.java, 1L) }
        assertEquals(1L, loaded.id)
        assertEquals("hello", loaded.label)
    }
}
