package com.kmpc.dictionary.infrastructure.persistence

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode
import com.kmpc.dictionary.application.PlatformDictionaryStore
import com.kmpc.dictionary.application.TenantDictionaryStore
import com.kmpc.dictionary.domain.DictKind
import com.kmpc.dictionary.domain.DictTypeI18nText
import com.kmpc.dictionary.domain.DictTypeRecord
import com.kmpc.dictionary.domain.PlatformDictItemRecord
import com.kmpc.dictionary.domain.TenantDictItemOverrideRecord
import com.kmpc.dictionary.domain.TenantDictItemSource
import com.kmpc.platform.domain.id.IdGenerator
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant

class JdbcPlatformDictionaryStore(
    private val jdbc: JdbcTemplate,
    txManager: PlatformTransactionManager,
    private val ids: IdGenerator,
    private val json: JsonMapper,
    private val clock: Clock,
) : PlatformDictionaryStore {

    private val tx = TransactionTemplate(txManager)
    private val readTx = TransactionTemplate(txManager).apply { isReadOnly = true }

    override fun listTypes(kind: DictKind?, keyword: String?, enabled: Boolean?): List<DictTypeRecord> =
        readTx.execute {
            val sql = StringBuilder(
                "SELECT id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at FROM p_dict_type WHERE 1=1",
            )
            val args = mutableListOf<Any>()
            if (kind != null) {
                sql.append(" AND kind = ?")
                args += kind.name
            }
            if (enabled != null) {
                sql.append(" AND enabled = ?")
                args += if (enabled) 1 else 0
            }
            if (!keyword.isNullOrBlank()) {
                sql.append(" AND (dict_code LIKE ? OR default_name LIKE ? OR description LIKE ?)")
                val like = "%${keyword.trim()}%"
                args += like
                args += like
                args += like
            }
            sql.append(" ORDER BY kind ASC, dict_code ASC")

            val rows = jdbc.query(sql.toString(), { rs, _ -> mapTypeRow(rs) }, *args.toTypedArray())
            if (rows.isEmpty()) return@execute emptyList()
            val i18nByTypeId = loadTypeI18n(rows.map { it.id })
            rows.map { it.copy(i18n = i18nByTypeId[it.id].orEmpty()) }
        } ?: emptyList()

    override fun findType(dictCode: String): DictTypeRecord? =
        readTx.execute {
            val rows = jdbc.query(
                "SELECT id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at FROM p_dict_type WHERE dict_code = ?",
                { rs, _ -> mapTypeRow(rs) },
                dictCode,
            )
            val row = rows.firstOrNull() ?: return@execute null
            val i18n = loadTypeI18n(listOf(row.id))[row.id].orEmpty()
            row.copy(i18n = i18n)
        }

    override fun countItemsByDictCode(): Map<String, Int> =
        readTx.execute {
            val result = mutableMapOf<String, Int>()
            jdbc.query(
                "SELECT dict_code, COUNT(*) AS cnt FROM p_dict_item GROUP BY dict_code",
            ) { rs ->
                result[rs.getString("dict_code")] = rs.getInt("cnt")
            }
            result
        } ?: emptyMap()

    override fun listItems(dictCode: String): List<PlatformDictItemRecord> =
        readTx.execute {
            val rows = jdbc.query(
                "SELECT id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at " +
                    "FROM p_dict_item WHERE dict_code = ? ORDER BY sort_order ASC, item_code ASC",
                { rs, _ -> mapItemRow(rs) },
                dictCode,
            )
            if (rows.isEmpty()) return@execute emptyList()
            val i18nByItemId = loadItemI18n(rows.map { it.id })
            rows.map { it.copy(i18n = i18nByItemId[it.id].orEmpty()) }
        } ?: emptyList()

    override fun listAllItems(): Map<String, List<PlatformDictItemRecord>> =
        readTx.execute {
            val rows = jdbc.query(
                "SELECT id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at " +
                    "FROM p_dict_item ORDER BY dict_code ASC, sort_order ASC, item_code ASC",
            ) { rs, _ -> mapItemRow(rs) }
            if (rows.isEmpty()) return@execute emptyMap()
            val i18nByItemId = loadItemI18n(rows.map { it.id })
            rows.map { it.copy(i18n = i18nByItemId[it.id].orEmpty()) }.groupBy { it.dictCode }
        } ?: emptyMap()

    override fun findItem(dictCode: String, itemCode: String): PlatformDictItemRecord? =
        readTx.execute {
            val rows = jdbc.query(
                "SELECT id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at " +
                    "FROM p_dict_item WHERE dict_code = ? AND item_code = ?",
                { rs, _ -> mapItemRow(rs) },
                dictCode,
                itemCode,
            )
            val row = rows.firstOrNull() ?: return@execute null
            val i18n = loadItemI18n(listOf(row.id))[row.id].orEmpty()
            row.copy(i18n = i18n)
        }

    override fun createType(
        dictCode: String,
        kind: DictKind,
        defaultName: String,
        description: String?,
        enabled: Boolean,
        i18n: Map<String, DictTypeI18nText>,
    ): DictTypeRecord = checkNotNull(
        tx.execute {
            val id = ids.nextId()
            val now = Instant.now(clock)
            val ts = Timestamp.from(now)
            jdbc.update(
                "INSERT INTO p_dict_type (id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?)",
                id,
                dictCode,
                kind.name,
                defaultName,
                description,
                if (enabled) 1 else 0,
                ts,
                ts,
            )
            replaceTypeI18n(id, i18n)
            DictTypeRecord(id, dictCode, kind, defaultName, description, enabled, 0L, i18n, now, now)
        },
    )

    override fun updateType(
        dictCode: String,
        defaultName: String,
        description: String?,
        enabled: Boolean,
        i18n: Map<String, DictTypeI18nText>,
        expectedVersion: Long?,
    ): DictTypeRecord = checkNotNull(
        tx.execute {
            val current = jdbc.query(
                "SELECT id, dict_code, kind, default_name, description, enabled, version, created_at, updated_at FROM p_dict_type WHERE dict_code = ?",
                { rs, _ -> mapTypeRow(rs) },
                dictCode,
            ).firstOrNull() ?: throw BizException(ErrorCode.DICT_TYPE_NOT_FOUND, "字典类型不存在：$dictCode")

            if (expectedVersion != null && current.version != expectedVersion) {
                throw BizException(ErrorCode.OPTIMISTIC_LOCK_CONFLICT, "字典类型已被其他请求修改，请刷新后重试")
            }
            val now = Instant.now(clock)
            val updatedRows = jdbc.update(
                "UPDATE p_dict_type SET default_name = ?, description = ?, enabled = ?, version = version + 1, updated_at = ? " +
                    "WHERE id = ? AND version = ?",
                defaultName,
                description,
                if (enabled) 1 else 0,
                Timestamp.from(now),
                current.id,
                current.version,
            )
            if (updatedRows == 0) {
                throw BizException(ErrorCode.OPTIMISTIC_LOCK_CONFLICT, "字典类型已被其他请求修改，请刷新后重试")
            }
            replaceTypeI18n(current.id, i18n)
            current.copy(
                defaultName = defaultName,
                description = description,
                enabled = enabled,
                version = current.version + 1,
                i18n = i18n,
                updatedAt = now,
            )
        },
    )

    override fun createItem(
        dictCode: String,
        itemCode: String,
        defaultLabel: String,
        sortOrder: Int,
        tagColor: String?,
        extra: Map<String, Any?>?,
        enabled: Boolean,
        i18n: Map<String, String>,
    ): PlatformDictItemRecord = checkNotNull(
        tx.execute {
            val id = ids.nextId()
            val now = Instant.now(clock)
            val ts = Timestamp.from(now)
            val extraStr = extra?.let { json.writeValueAsString(it) }
            jdbc.update(
                "INSERT INTO p_dict_item (id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?)",
                id,
                dictCode,
                itemCode,
                defaultLabel,
                sortOrder,
                tagColor,
                extraStr,
                if (enabled) 1 else 0,
                ts,
                ts,
            )
            replaceItemI18n(id, i18n)
            PlatformDictItemRecord(id, dictCode, itemCode, defaultLabel, sortOrder, tagColor, extra, enabled, 0L, i18n, now, now)
        },
    )

    override fun updateItem(
        dictCode: String,
        itemCode: String,
        defaultLabel: String,
        sortOrder: Int,
        tagColor: String?,
        extra: Map<String, Any?>?,
        enabled: Boolean,
        i18n: Map<String, String>,
        expectedVersion: Long?,
    ): PlatformDictItemRecord = checkNotNull(
        tx.execute {
            val current = jdbc.query(
                "SELECT id, dict_code, item_code, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at " +
                    "FROM p_dict_item WHERE dict_code = ? AND item_code = ?",
                { rs, _ -> mapItemRow(rs) },
                dictCode,
                itemCode,
            ).firstOrNull() ?: throw BizException(ErrorCode.DICT_ITEM_NOT_FOUND, "字典项不存在：$dictCode/$itemCode")

            if (expectedVersion != null && current.version != expectedVersion) {
                throw BizException(ErrorCode.OPTIMISTIC_LOCK_CONFLICT, "字典项已被其他请求修改，请刷新后重试")
            }
            val now = Instant.now(clock)
            val extraStr = extra?.let { json.writeValueAsString(it) }
            val updatedRows = jdbc.update(
                "UPDATE p_dict_item SET default_label = ?, sort_order = ?, tag_color = ?, extra_json = ?, enabled = ?, version = version + 1, updated_at = ? " +
                    "WHERE id = ? AND version = ?",
                defaultLabel,
                sortOrder,
                tagColor,
                extraStr,
                if (enabled) 1 else 0,
                Timestamp.from(now),
                current.id,
                current.version,
            )
            if (updatedRows == 0) {
                throw BizException(ErrorCode.OPTIMISTIC_LOCK_CONFLICT, "字典项已被其他请求修改，请刷新后重试")
            }
            replaceItemI18n(current.id, i18n)
            current.copy(
                defaultLabel = defaultLabel,
                sortOrder = sortOrder,
                tagColor = tagColor,
                extra = extra,
                enabled = enabled,
                version = current.version + 1,
                i18n = i18n,
                updatedAt = now,
            )
        },
    )

    private fun replaceTypeI18n(dictTypeId: Long, i18n: Map<String, DictTypeI18nText>) {
        jdbc.update("DELETE FROM p_dict_type_i18n WHERE dict_type_id = ?", dictTypeId)
        i18n.forEach { (locale, text) ->
            jdbc.update(
                "INSERT INTO p_dict_type_i18n (id, dict_type_id, locale, name, description) VALUES (?, ?, ?, ?, ?)",
                ids.nextId(),
                dictTypeId,
                locale,
                text.name,
                text.description,
            )
        }
    }

    private fun replaceItemI18n(dictItemId: Long, i18n: Map<String, String>) {
        jdbc.update("DELETE FROM p_dict_item_i18n WHERE dict_item_id = ?", dictItemId)
        i18n.forEach { (locale, label) ->
            jdbc.update(
                "INSERT INTO p_dict_item_i18n (id, dict_item_id, locale, label) VALUES (?, ?, ?, ?)",
                ids.nextId(),
                dictItemId,
                locale,
                label,
            )
        }
    }

    private fun loadTypeI18n(typeIds: List<Long>): Map<Long, Map<String, DictTypeI18nText>> {
        if (typeIds.isEmpty()) return emptyMap()
        val placeholders = typeIds.joinToString(",") { "?" }
        val result = linkedMapOf<Long, LinkedHashMap<String, DictTypeI18nText>>()
        jdbc.query(
            "SELECT dict_type_id, locale, name, description FROM p_dict_type_i18n WHERE dict_type_id IN ($placeholders)",
            { rs ->
                val typeId = rs.getLong("dict_type_id")
                val locale = rs.getString("locale")
                val map = result.getOrPut(typeId) { linkedMapOf() }
                map[locale] = DictTypeI18nText(
                    name = rs.getString("name"),
                    description = rs.getString("description"),
                )
            },
            *typeIds.toTypedArray(),
        )
        return result
    }

    private fun loadItemI18n(itemIds: List<Long>): Map<Long, Map<String, String>> {
        if (itemIds.isEmpty()) return emptyMap()
        val placeholders = itemIds.joinToString(",") { "?" }
        val result = linkedMapOf<Long, LinkedHashMap<String, String>>()
        jdbc.query(
            "SELECT dict_item_id, locale, label FROM p_dict_item_i18n WHERE dict_item_id IN ($placeholders)",
            { rs ->
                val itemId = rs.getLong("dict_item_id")
                val locale = rs.getString("locale")
                val map = result.getOrPut(itemId) { linkedMapOf() }
                map[locale] = rs.getString("label")
            },
            *itemIds.toTypedArray(),
        )
        return result
    }

    private fun mapTypeRow(rs: ResultSet): DictTypeRecord = DictTypeRecord(
        id = rs.getLong("id"),
        dictCode = rs.getString("dict_code"),
        kind = DictKind.valueOf(rs.getString("kind")),
        defaultName = rs.getString("default_name"),
        description = rs.getString("description"),
        enabled = rs.getBoolean("enabled"),
        version = rs.getLong("version"),
        i18n = emptyMap(),
        createdAt = rs.getTimestamp("created_at").toInstant(),
        updatedAt = rs.getTimestamp("updated_at").toInstant(),
    )

    private fun mapItemRow(rs: ResultSet): PlatformDictItemRecord = PlatformDictItemRecord(
        id = rs.getLong("id"),
        dictCode = rs.getString("dict_code"),
        itemCode = rs.getString("item_code"),
        defaultLabel = rs.getString("default_label"),
        sortOrder = rs.getInt("sort_order"),
        tagColor = rs.getString("tag_color"),
        extra = parseExtraJson(json, rs.getString("extra_json")),
        enabled = rs.getBoolean("enabled"),
        version = rs.getLong("version"),
        i18n = emptyMap(),
        createdAt = rs.getTimestamp("created_at").toInstant(),
        updatedAt = rs.getTimestamp("updated_at").toInstant(),
    )
}

class JdbcTenantDictionaryStore(
    private val jdbc: JdbcTemplate,
    txManager: PlatformTransactionManager,
    private val ids: IdGenerator,
    private val json: JsonMapper,
    private val clock: Clock,
) : TenantDictionaryStore {

    private val tx = TransactionTemplate(txManager)
    private val readTx = TransactionTemplate(txManager).apply { isReadOnly = true }

    override fun listAllOverrides(tenantId: Long): Map<String, List<TenantDictItemOverrideRecord>> =
        readTx.execute {
            val rows = jdbc.query(
                "SELECT id, tenant_id, dict_code, item_code, source, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at " +
                    "FROM t_dict_item_override WHERE tenant_id = ? ORDER BY dict_code ASC, item_code ASC",
                { rs, _ -> mapOverrideRow(rs) },
                tenantId,
            )
            if (rows.isEmpty()) return@execute emptyMap()
            val i18nById = loadOverrideI18n(tenantId, rows.map { it.id })
            rows.map { it.copy(i18n = i18nById[it.id].orEmpty()) }.groupBy { it.dictCode }
        } ?: emptyMap()

    override fun listOverrides(tenantId: Long, dictCode: String): List<TenantDictItemOverrideRecord> =
        readTx.execute {
            val rows = jdbc.query(
                "SELECT id, tenant_id, dict_code, item_code, source, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at " +
                    "FROM t_dict_item_override WHERE tenant_id = ? AND dict_code = ? ORDER BY item_code ASC",
                { rs, _ -> mapOverrideRow(rs) },
                tenantId,
                dictCode,
            )
            if (rows.isEmpty()) return@execute emptyList()
            val i18nById = loadOverrideI18n(tenantId, rows.map { it.id })
            rows.map { it.copy(i18n = i18nById[it.id].orEmpty()) }
        } ?: emptyList()

    override fun findOverride(tenantId: Long, dictCode: String, itemCode: String): TenantDictItemOverrideRecord? =
        readTx.execute {
            val rows = jdbc.query(
                "SELECT id, tenant_id, dict_code, item_code, source, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at " +
                    "FROM t_dict_item_override WHERE tenant_id = ? AND dict_code = ? AND item_code = ?",
                { rs, _ -> mapOverrideRow(rs) },
                tenantId,
                dictCode,
                itemCode,
            )
            val row = rows.firstOrNull() ?: return@execute null
            val i18n = loadOverrideI18n(tenantId, listOf(row.id))[row.id].orEmpty()
            row.copy(i18n = i18n)
        }

    override fun upsertOverride(
        tenantId: Long,
        dictCode: String,
        itemCode: String,
        defaultLabel: String?,
        sortOrder: Int?,
        tagColor: String?,
        extra: Map<String, Any?>?,
        enabled: Boolean?,
        i18n: Map<String, String>,
    ): TenantDictItemOverrideRecord = checkNotNull(
        tx.execute {
            val existing = jdbc.query(
                "SELECT id, tenant_id, dict_code, item_code, source, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at " +
                    "FROM t_dict_item_override WHERE tenant_id = ? AND dict_code = ? AND item_code = ?",
                { rs, _ -> mapOverrideRow(rs) },
                tenantId,
                dictCode,
                itemCode,
            ).firstOrNull()
            val now = Instant.now(clock)
            val ts = Timestamp.from(now)
            val extraStr = extra?.let { json.writeValueAsString(it) }
            val enabledVal = enabled?.let { if (it) 1 else 0 }

            if (existing == null) {
                val id = ids.nextId()
                jdbc.update(
                    "INSERT INTO t_dict_item_override (id, tenant_id, dict_code, item_code, source, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?)",
                    id,
                    tenantId,
                    dictCode,
                    itemCode,
                    TenantDictItemSource.OVERRIDE.name,
                    defaultLabel,
                    sortOrder,
                    tagColor,
                    extraStr,
                    enabledVal,
                    ts,
                    ts,
                )
                replaceOverrideI18n(tenantId, id, i18n)
                TenantDictItemOverrideRecord(
                    id,
                    tenantId,
                    dictCode,
                    itemCode,
                    TenantDictItemSource.OVERRIDE,
                    defaultLabel,
                    sortOrder,
                    tagColor,
                    extra,
                    enabled,
                    0L,
                    i18n,
                    now,
                    now,
                )
            } else {
                jdbc.update(
                    "UPDATE t_dict_item_override SET default_label = ?, sort_order = ?, tag_color = ?, extra_json = ?, enabled = ?, version = version + 1, updated_at = ? " +
                        "WHERE id = ? AND tenant_id = ?",
                    defaultLabel,
                    sortOrder,
                    tagColor,
                    extraStr,
                    enabledVal,
                    ts,
                    existing.id,
                    tenantId,
                )
                replaceOverrideI18n(tenantId, existing.id, i18n)
                existing.copy(
                    defaultLabel = defaultLabel,
                    sortOrder = sortOrder,
                    tagColor = tagColor,
                    extra = extra,
                    enabled = enabled,
                    version = existing.version + 1,
                    i18n = i18n,
                    updatedAt = now,
                )
            }
        },
    )

    override fun deleteOverride(tenantId: Long, dictCode: String, itemCode: String): Boolean =
        tx.execute {
            val idsToDelete = jdbc.queryForList(
                "SELECT id FROM t_dict_item_override WHERE tenant_id = ? AND dict_code = ? AND item_code = ? AND source = ?",
                Long::class.java,
                tenantId,
                dictCode,
                itemCode,
                TenantDictItemSource.OVERRIDE.name,
            )
            if (idsToDelete.isEmpty()) return@execute false
            idsToDelete.forEach { oid ->
                jdbc.update("DELETE FROM t_dict_item_override_i18n WHERE tenant_id = ? AND override_id = ?", tenantId, oid)
                jdbc.update("DELETE FROM t_dict_item_override WHERE tenant_id = ? AND id = ?", tenantId, oid)
            }
            true
        } ?: false

    override fun createCustomItem(
        tenantId: Long,
        dictCode: String,
        itemCode: String,
        defaultLabel: String,
        sortOrder: Int,
        tagColor: String?,
        extra: Map<String, Any?>?,
        enabled: Boolean,
        i18n: Map<String, String>,
    ): TenantDictItemOverrideRecord = checkNotNull(
        tx.execute {
            val id = ids.nextId()
            val now = Instant.now(clock)
            val ts = Timestamp.from(now)
            val extraStr = extra?.let { json.writeValueAsString(it) }
            jdbc.update(
                "INSERT INTO t_dict_item_override (id, tenant_id, dict_code, item_code, source, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?)",
                id,
                tenantId,
                dictCode,
                itemCode,
                TenantDictItemSource.CUSTOM.name,
                defaultLabel,
                sortOrder,
                tagColor,
                extraStr,
                if (enabled) 1 else 0,
                ts,
                ts,
            )
            replaceOverrideI18n(tenantId, id, i18n)
            TenantDictItemOverrideRecord(
                id,
                tenantId,
                dictCode,
                itemCode,
                TenantDictItemSource.CUSTOM,
                defaultLabel,
                sortOrder,
                tagColor,
                extra,
                enabled,
                0L,
                i18n,
                now,
                now,
            )
        },
    )

    override fun updateCustomItem(
        tenantId: Long,
        dictCode: String,
        itemCode: String,
        defaultLabel: String,
        sortOrder: Int,
        tagColor: String?,
        extra: Map<String, Any?>?,
        enabled: Boolean,
        i18n: Map<String, String>,
        expectedVersion: Long?,
    ): TenantDictItemOverrideRecord = checkNotNull(
        tx.execute {
            val current = jdbc.query(
                "SELECT id, tenant_id, dict_code, item_code, source, default_label, sort_order, tag_color, extra_json, enabled, version, created_at, updated_at " +
                    "FROM t_dict_item_override WHERE tenant_id = ? AND dict_code = ? AND item_code = ? AND source = ?",
                { rs, _ -> mapOverrideRow(rs) },
                tenantId,
                dictCode,
                itemCode,
                TenantDictItemSource.CUSTOM.name,
            ).firstOrNull() ?: throw BizException(ErrorCode.DICT_ITEM_NOT_FOUND, "租户独有字典项不存在：$dictCode/$itemCode")

            if (expectedVersion != null && current.version != expectedVersion) {
                throw BizException(ErrorCode.OPTIMISTIC_LOCK_CONFLICT, "字典项已被其他请求修改，请刷新后重试")
            }
            val now = Instant.now(clock)
            val extraStr = extra?.let { json.writeValueAsString(it) }
            val updated = jdbc.update(
                "UPDATE t_dict_item_override SET default_label = ?, sort_order = ?, tag_color = ?, extra_json = ?, enabled = ?, version = version + 1, updated_at = ? " +
                    "WHERE id = ? AND tenant_id = ? AND version = ?",
                defaultLabel,
                sortOrder,
                tagColor,
                extraStr,
                if (enabled) 1 else 0,
                Timestamp.from(now),
                current.id,
                tenantId,
                current.version,
            )
            if (updated == 0) {
                throw BizException(ErrorCode.OPTIMISTIC_LOCK_CONFLICT, "字典项已被其他请求修改，请刷新后重试")
            }
            replaceOverrideI18n(tenantId, current.id, i18n)
            current.copy(
                defaultLabel = defaultLabel,
                sortOrder = sortOrder,
                tagColor = tagColor,
                extra = extra,
                enabled = enabled,
                version = current.version + 1,
                i18n = i18n,
                updatedAt = now,
            )
        },
    )

    private fun replaceOverrideI18n(tenantId: Long, overrideId: Long, i18n: Map<String, String>) {
        jdbc.update("DELETE FROM t_dict_item_override_i18n WHERE tenant_id = ? AND override_id = ?", tenantId, overrideId)
        i18n.forEach { (locale, label) ->
            jdbc.update(
                "INSERT INTO t_dict_item_override_i18n (id, tenant_id, override_id, locale, label) VALUES (?, ?, ?, ?, ?)",
                ids.nextId(),
                tenantId,
                overrideId,
                locale,
                label,
            )
        }
    }

    private fun loadOverrideI18n(tenantId: Long, overrideIds: List<Long>): Map<Long, Map<String, String>> {
        if (overrideIds.isEmpty()) return emptyMap()
        val placeholders = overrideIds.joinToString(",") { "?" }
        val result = linkedMapOf<Long, LinkedHashMap<String, String>>()
        val args = Array<Any>(overrideIds.size + 1) { idx ->
            if (idx == 0) tenantId else overrideIds[idx - 1]
        }
        jdbc.query(
            "SELECT override_id, locale, label FROM t_dict_item_override_i18n WHERE tenant_id = ? AND override_id IN ($placeholders)",
            { rs ->
                val oid = rs.getLong("override_id")
                val locale = rs.getString("locale")
                val map = result.getOrPut(oid) { linkedMapOf() }
                map[locale] = rs.getString("label")
            },
            *args,
        )
        return result
    }

    private fun mapOverrideRow(rs: ResultSet): TenantDictItemOverrideRecord {
        val sortObj = rs.getObject("sort_order")
        val enabledObj = rs.getObject("enabled")
        return TenantDictItemOverrideRecord(
            id = rs.getLong("id"),
            tenantId = rs.getLong("tenant_id"),
            dictCode = rs.getString("dict_code"),
            itemCode = rs.getString("item_code"),
            source = TenantDictItemSource.valueOf(rs.getString("source")),
            defaultLabel = rs.getString("default_label"),
            sortOrder = (sortObj as? Number)?.toInt(),
            tagColor = rs.getString("tag_color"),
            extra = parseExtraJson(json, rs.getString("extra_json")),
            enabled = when (enabledObj) {
                null -> null
                is Boolean -> enabledObj
                is Number -> enabledObj.toInt() != 0
                else -> enabledObj.toString() == "1" || enabledObj.toString().equals("true", ignoreCase = true)
            },
            version = rs.getLong("version"),
            i18n = emptyMap(),
            createdAt = rs.getTimestamp("created_at").toInstant(),
            updatedAt = rs.getTimestamp("updated_at").toInstant(),
        )
    }
}

private val MAP_TYPE_REF = object : TypeReference<Map<String, Any?>>() {}

private fun parseExtraJson(json: JsonMapper, raw: String?): Map<String, Any?>? {
    if (raw.isNullOrBlank()) return null
    return json.readValue(raw, MAP_TYPE_REF)
}
