package com.kmpc.identityaccess.infrastructure.catalog

import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.core.Ordered

internal object IdentityStartupOrder {
    const val RESOURCE_CATALOG = 0
    const val ROLE_TEMPLATES = 10
    const val ROLE_MIGRATION = 20
}

/** 登记任务在迁移之前执行，不依赖 Bean 的创建或声明顺序。 */
internal class IdentityCatalogRegistrationRunner(
    private val phase: Int,
    private val register: () -> Unit,
) : ApplicationRunner, Ordered {
    override fun getOrder(): Int = phase

    override fun run(args: ApplicationArguments) = register()
}
