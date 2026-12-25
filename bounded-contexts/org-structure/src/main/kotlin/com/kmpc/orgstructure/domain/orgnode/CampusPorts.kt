package com.kmpc.orgstructure.domain.orgnode

import com.kmpc.contracts.vo.SchoolStage

/*
 * 校区（`OrgNode(CAMPUS)`）的读端口与守卫端口。
 *
 * 为什么与 `domain/port/OrgStructureRepositories.kt` 里的端口分开：那一组端口是
 * **组织节点通用**能力（按 id 取节点、取总部、插入/更新），被命令路径与既有 OHS 适配器共用；
 * 这里两个端口只服务校区学段这一条新链路（T5 列表 / T13 学段冻结守卫），
 * 放在同一文件里既能一眼看出"谁在用"，也不需要为了它们去改动被其它消费方共用的端口定义
 * （`AcademicTermPorts.kt` 的划分方式与此相同）。
 *
 * 端口签名用 `SchoolStage`（`_contracts/vo` 的跨上下文常量）而不是字符串：
 * 解析只做一次（写在领域守卫里），下游拿到的一定是合法值。
 */

/**
 * 校区列表读端口（读模型 RM2 `CampusBriefView`，端点 T5）。
 *
 * **只返回 `CAMPUS` 类型**：总部（HQ）与部门不是校区，不该出现在校区下拉里
 * （员工范围属 `staffing`，更不在这里）。
 *
 * `stage` 允许为 `null`：本列引入之前的存量校区确实"学段未设置"，
 * 读侧**原样下发 null，不得用哨兵值填充**（README §5.4/C14 同一口径）——
 * 填一个假学段会让前端按错的年级域渲染年级选择器。
 */
interface CampusListReader {

    /**
     * 校区列表，按 `campusId` 升序。
     *
     * 单租户校区数量很小（个位数），**不分页**（`docs/API.md` §3.3：服务端不分页）。
     *
     * @param keyword 名称 / 全路径模糊匹配；null 或空白 = 不过滤
     * @param stage 学段过滤；null = 不过滤（含 `stage` 为空的存量校区）
     */
    fun list(keyword: String?, stage: SchoolStage?): List<CampusBriefView>
}

/** 校区下拉的一行（RM2）。`fullPath` 对顶层单位就是它自己的名字（保留字段以便将来嵌套展示）。 */
data class CampusBriefView(
    val campusId: Long,
    val name: String,
    val fullPath: String,
    /** 学段；存量校区为 `null`（原样下发，不用哨兵值）。 */
    val stage: SchoolStage?,
)

/** 校区配置读端口（RM4，端点 T15）。 */
interface CampusConfigReader {

    /** 节点不存在返回 null；节点存在但不是校区时抛 `20010`。 */
    fun find(campusId: Long): CampusConfigView?
}

/** 校区配置读模型；`values` 是稀疏的 JSON 原生值映射。 */
data class CampusConfigView(
    val campusId: Long,
    val values: Map<String, Any?>,
)

/**
 * "该校区是否已有班级"端口（T13 学段冻结守卫）。
 *
 * ## 为什么单独一个端口，而不是复用班级侧的读端口
 *
 * 回答这个问题只需要**一个事实**："`t_clazz` 里有没有属于该校区的非删除行"。
 * 复用班级读模型（如 `activeClazzIds`）会答错：那个口径是**未结班**，
 * 而学段冻结要连**已结班的历史班级**一起算（见 [CampusStageFrozenException] 的理由）。
 *
 * 实现用一条打在 `t_clazz` 上的**原生 count 查询**（`campus_id = ? AND opt_deleted = 0`），
 * 不加载班级聚合、不解析学期：v2 与 v4 的班级模型在这三处（表名 / `campus_id` / `opt_deleted`）
 * 完全一致，因此班级模型切换后本实现**依然正确**，不需要跟着改。
 *
 * 声明为 `fun interface`（同 `TenantIdProvider` / `CampusExistenceQueryPort`）：单方法端口在测试与
 * 条件装配里可以直接给 lambda，不必为一行判定写一个实现类。
 */
fun interface CampusClazzExistencePort {

    /** 该校区下是否存在**任何**非删除班级（含已结班的历史班级）。 */
    fun existsAnyClazz(campusId: Long): Boolean
}
