package com.kmpc.platform.persistence.mapping

import com.kmpc.platform.persistence.tenant.TenantTable
import com.kmpc.platform.persistence.tenant.TenantTableScope
import jakarta.persistence.AttributeOverride
import jakarta.persistence.AttributeOverrides
import jakarta.persistence.Column
import jakarta.persistence.Embeddable
import jakarta.persistence.Embedded
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table

/**
 * 值对象：`@Embeddable` 的不可变 data class。
 *
 * data class 用于**值对象**是安全的（按值比较、不进入实体集合做身份标识），
 * 与"实体不要用 data class"的规则并不冲突。构造参数带默认值 → 有参/无参构造都能用。
 */
@Embeddable
data class MoneyAmount(
    @Column(name = "amount_cent", nullable = false)
    var cent: Long = 0,
    @Column(name = "currency", length = 3, nullable = false)
    var currency: String = "CNY",
) {
    fun plus(other: MoneyAmount): MoneyAmount {
        require(currency == other.currency) { "币种不一致不能相加：$currency vs ${other.currency}" }
        return MoneyAmount(cent + other.cent, currency)
    }
}

/**
 * 值对象嵌入：`@Embedded` + `@AttributeOverride` 覆盖列名。
 *
 * 同一值对象在一个实体上出现两次时，必须逐列覆盖列名，否则两张属性映射撞同一列。
 * 可空嵌入（[discount]）验证了 JPA 的语义：**整组列都为 null 时读回 null**，
 * 只要有一列非 null，其余 null 列会被填成 Java 默认值（0 / null），这是最容易埋雷的地方。
 */
@Entity
@Table(name = "t_map_invoice")
@TenantTable(TenantTableScope.TENANT)
class InvoiceEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id", nullable = false)
    var id: Long? = null

    @Embedded
    @AttributeOverrides(
        AttributeOverride(name = "cent", column = Column(name = "total_cent", nullable = false)),
        AttributeOverride(name = "currency", column = Column(name = "total_currency", length = 3, nullable = false)),
    )
    var total: MoneyAmount = MoneyAmount()

    @Embedded
    @AttributeOverrides(
        AttributeOverride(name = "cent", column = Column(name = "discount_cent")),
        AttributeOverride(name = "currency", column = Column(name = "discount_currency", length = 3)),
    )
    var discount: MoneyAmount? = null
}