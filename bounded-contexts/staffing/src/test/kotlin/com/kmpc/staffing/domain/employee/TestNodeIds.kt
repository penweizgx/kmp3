package com.kmpc.staffing.domain.employee

/**
 * 测试夹具：**下级节点 id**（部门 / 班级）的构造器。
 *
 * 规则与生产口径同源：`下级 id = 单位 id × 100000 + 下级序号(5)`（见 [EmployeeNumbering.isSubNodeIdOf] 的 KDoc，
 * 以及 `staffing-schema.sql` 的编号规则说明）。
 *
 * ## 为什么这里要自己算一次，而不是调 org-structure 的 `OrgNodeNumbering.subUnitId`
 *
 * staffing 的测试**刻意不依赖 org-structure**（理由见 `com.kmpc.staffing.it.TestSuppliers` 的 KDoc：
 * 引进来会让本模块的测试连带依赖另一个上下文的实体扫描、DDL 与事件装配，一处无关改动就让这里报红），
 * 而 `bounded-contexts/staffing/build.gradle.kts` 的依赖里也确实没有它。
 * 生产代码里的同一条口径同样只经 [EmployeeNumbering.isSubNodeIdOf] 表达（跨上下文只经端口）。
 *
 * 因此夹具**复述**这条口径，并且用同一份常量 [EmployeeNumbering.SEQUENCE_BASE]（不写死 `100000`）：
 * 口径若变（例如序号段改成 6 位），这里会跟着变，不会与生产口径悄悄漂移。
 * 序号范围也照 [EmployeeNumbering.MAX_SEQUENCE] 守住——免得夹具造出生产必然拒绝的 id。
 */
object TestNodeIds {

    /** 部门/班级 id：`单位 id × SEQUENCE_BASE + 下级序号`。 */
    fun subNodeId(unitId: Long, subSequence: Int): Long {
        require(subSequence in 1..EmployeeNumbering.MAX_SEQUENCE) {
            "下级序号必须在 1~${EmployeeNumbering.MAX_SEQUENCE} 之间（5 位），实际为 $subSequence"
        }
        return unitId * EmployeeNumbering.SEQUENCE_BASE + subSequence
    }
}
