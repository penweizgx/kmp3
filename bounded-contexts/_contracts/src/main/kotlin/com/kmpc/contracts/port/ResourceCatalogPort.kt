package com.kmpc.contracts.port

import com.kmpc.contracts.vo.ResourceNode

/*
 * ── UI 资源声明端口（各上下文 → identity-access） ────────────────────────────
 *
 * 端口定义在**消费方**（identity 的资源登记器），各上下文在 `infrastructure` 实现
 * （与 `StructureQueryPort` / `RoleCatalogPort` 同一约定）。identity 只认这个接口，
 * 不必在编译期认识每一个上下文——identity 不依赖 org/staffing（依赖方向是反的），
 * 双方都只依赖 `_contracts`（ADR-0006 的依赖纪律）。
 */

/**
 * 资源声明端口（每个限界上下文实现一个，identity-access 的资源登记器消费）。
 *
 * `fun interface`（不是普通接口）：组合根要用一行 lambda 把
 * "全部 `ResourceCatalogPort` 实现的合并"表达出来，而 Kotlin 的 SAM 转换只对
 * `fun interface` 生效。写成普通接口就得再造一个匿名对象类——那是纯粹的样板。
 */
fun interface ResourceCatalogPort {

    /**
     * 全部上下文声明的资源节点（**全量**，不是增量）。
     *
     * 顺序无意义：登记器会按 [ResourceNode.code] 排序后再写库，
     * 让"同一份声明在两次启动里产生同样的 SQL 顺序"（便于比对与排障）。
     */
    fun allResources(): List<ResourceNode>
}
