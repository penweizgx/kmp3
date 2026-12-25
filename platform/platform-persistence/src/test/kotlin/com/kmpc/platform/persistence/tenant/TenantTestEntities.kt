package com.kmpc.platform.persistence.tenant

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table

/** 集成测试用租户实体：映射逻辑表 `t_probe_finance_bill`，运行时按租户改写为 `t_probe_finance_bill_<tenantId>`。 */
@Entity
@Table(name = "t_probe_finance_bill")
@TenantTable(TenantTableScope.TENANT)
class TestBill() {
    @Id
    @Column(name = "id")
    var id: Long = 0

    @Column(name = "bill_no")
    var billNo: String = ""

    constructor(id: Long, billNo: String) : this() {
        this.id = id
        this.billNo = billNo
    }
}

/** 集成测试用平台实体：映射全局表 `p_probe_account`，不参与租户路由。 */
@Entity
@Table(name = "p_probe_account")
@TenantTable(TenantTableScope.PLATFORM)
class TestAccount() {
    @Id
    @Column(name = "id")
    var id: Long = 0

    @Column(name = "name")
    var name: String = ""

    constructor(id: Long, name: String) : this() {
        this.id = id
        this.name = name
    }
}
