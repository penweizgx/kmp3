package com.kmpc.dictionary.infrastructure.autoconfigure

import com.kmpc.contracts.port.ResourceCatalogPort
import com.kmpc.dictionary.application.DictionaryService
import com.kmpc.dictionary.application.DictionarySnapshotCache
import com.kmpc.dictionary.application.PlatformDictionaryStore
import com.kmpc.dictionary.application.TenantDictionaryStore
import com.kmpc.dictionary.infrastructure.cache.InMemoryDictionarySnapshotCache
import com.kmpc.dictionary.infrastructure.persistence.JdbcPlatformDictionaryStore
import com.kmpc.dictionary.infrastructure.persistence.JdbcTenantDictionaryStore
import com.kmpc.dictionary.infrastructure.resource.DictionaryResourceCatalog
import com.kmpc.platform.domain.id.IdGenerator
import com.kmpc.platform.persistence.database.DatabaseIsolationAutoConfiguration
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import tools.jackson.databind.json.JsonMapper
import java.time.Clock

@AutoConfiguration(after = [DatabaseIsolationAutoConfiguration::class])
class DictionaryAutoConfiguration {

    @Bean
    fun dictionaryResourceCatalog(): ResourceCatalogPort = DictionaryResourceCatalog()

    @Bean
    @ConditionalOnMissingBean
    fun dictionarySnapshotCache(): DictionarySnapshotCache = InMemoryDictionarySnapshotCache()

    @Bean
    @ConditionalOnProperty(prefix = "kmpc.persistence.database-isolation", name = ["enabled"], havingValue = "true")
    fun platformDictionaryStore(
        @Qualifier("platformJdbcTemplate") jdbc: JdbcTemplate,
        @Qualifier("platformTransactionManager") txManager: PlatformTransactionManager,
        ids: IdGenerator,
        json: JsonMapper,
        clock: Clock,
    ): PlatformDictionaryStore = JdbcPlatformDictionaryStore(jdbc, txManager, ids, json, clock)

    @Bean
    @ConditionalOnProperty(prefix = "kmpc.persistence.database-isolation", name = ["enabled"], havingValue = "true")
    fun tenantDictionaryStore(
        @Qualifier("tenantJdbcTemplate") jdbc: JdbcTemplate,
        @Qualifier("tenantTransactionManager") txManager: PlatformTransactionManager,
        ids: IdGenerator,
        json: JsonMapper,
        clock: Clock,
    ): TenantDictionaryStore = JdbcTenantDictionaryStore(jdbc, txManager, ids, json, clock)

    @Bean
    @ConditionalOnProperty(prefix = "kmpc.persistence.database-isolation", name = ["enabled"], havingValue = "true")
    fun dictionaryService(
        platformStore: PlatformDictionaryStore,
        tenantStore: TenantDictionaryStore,
        cache: DictionarySnapshotCache,
    ): DictionaryService = DictionaryService(platformStore, tenantStore, cache)
}
