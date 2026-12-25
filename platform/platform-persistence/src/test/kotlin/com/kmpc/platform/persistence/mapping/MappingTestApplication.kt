package com.kmpc.platform.persistence.mapping

import org.springframework.boot.autoconfigure.SpringBootApplication

/**
 * 映射探针专用启动类。
 *
 * 组件扫描只覆盖 `com.kmpc.platform.persistence.mapping` 包，
 * 因此反例探针（`noargprobe`、`collectioncheck`）不会污染本上下文。
 */
@SpringBootApplication
open class MappingTestApplication
