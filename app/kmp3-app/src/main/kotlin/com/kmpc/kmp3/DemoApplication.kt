package com.kmpc.kmp3

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.persistence.autoconfigure.EntityScan
import org.springframework.boot.runApplication

/** 各模块声明实体，持久化基座按 @TenantTable 将扫描结果分配到平台和租户持久化单元。 */
@SpringBootApplication
@EntityScan("com.kmpc")
class DemoApplication

fun main(args: Array<String>) {
	runApplication<DemoApplication>(*args)
}
