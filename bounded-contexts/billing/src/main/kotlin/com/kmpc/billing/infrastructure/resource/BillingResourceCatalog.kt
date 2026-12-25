package com.kmpc.billing.infrastructure.resource

import com.kmpc.contracts.port.ResourceCatalogPort
import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.contracts.vo.ResourceType

class BillingResourceCatalog : ResourceCatalogPort {
    override fun allResources(): List<ResourceNode> = listOf(
        ResourceNode(code = "billing", type = ResourceType.DIRECTORY, name = "学生收费", sort = 40),
        ResourceNode(
            code = "billing.campus", type = ResourceType.MENU, parentCode = "billing", name = "校区收费",
            route = "/billing/processing", component = "billing/Processing", visible = false,
            permissionCode = "billing:campus:read",
        ),
        action("settings.write", "配置收费项目和规则", "billing:settings:write"),
        action("plan.write", "维护学生收费方案", "billing:plan:write"),
        action("charge.write", "办理收费和预收", "billing:charge:write"),
        action("charge.adjust", "调整当次收费金额", "billing:charge:adjust"),
        action("refund.write", "办理退款", "billing:refund:write"),
        action("fund.transfer", "办理预收和普通收费结转", "billing:fund:transfer"),
        action("deposit.retain", "申请预收留存", "billing:deposit:retain"),
        action("deposit.approve", "审批预收留存", "billing:deposit:approve"),
        action("month.write", "处理月度费用", "billing:month:write"),
        action("month.reconcile", "核对月度差额", "billing:month:reconcile"),
        action("clearance.write", "办理离校清算", "billing:clearance:write"),
        action("record.read", "查询收费流水", "billing:record:read"),
        action("record.export", "导出收费流水", "billing:record:export"),
        action("status.read", "查看学生缴费状态", "billing:status:read"),
    )

    private fun action(code: String, name: String, permission: String): ResourceNode =
        ResourceNode(
            code = "billing.campus.$code", type = ResourceType.BUTTON, parentCode = "billing.campus",
            name = name, permissionCode = permission,
        )
}
