package com.kmpc.identityaccess.infrastructure.catalog

import java.sql.Connection

internal fun Connection.hasCatalogTable(tableName: String): Boolean {
    val currentCatalog = catalog ?: return false
    return metaData.getTables(currentCatalog, null, tableName, arrayOf("TABLE")).use { tables ->
        while (tables.next()) {
            if (tables.getString("TABLE_NAME") == tableName) return@use true
        }
        false
    }
}
