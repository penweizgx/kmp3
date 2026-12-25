package com.kmpc.billing.api

import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Import

@AutoConfiguration
@Import(BillingController::class)
@ConditionalOnProperty(prefix = "kmpc.persistence.database-isolation", name = ["enabled"], havingValue = "true")
class BillingApiAutoConfiguration
