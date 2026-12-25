package com.kmpc.enrollment.infrastructure.resource

import com.kmpc.contracts.port.ResourceCatalogPort
import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.contracts.vo.ResourceType

/**
 * enrollment 上下文的权限资源目录：**声明代码**（前端菜单/按钮与角色模板都从这里取）。
 *
 * ## 台账纪律（本文件的两个集合就是"欠账台账"）
 *
 * `ResourceWiringRulesTest` 会对比"目录里声明的权限码"与"代码里 `@PreAuthorize` 真正用到的
 * 权限码"，并强制：① 每个 `@PreAuthorize` 的码都在某个目录里声明过；② 目录里声明的每个码
 * 要么已经被 `@PreAuthorize` 用到，要么出现在 [PENDING_WIRING] 里**并写明理由**。
 * 于是"声明了却永远没接线"不会悄悄留下——它必须在 [PENDING_WIRING] 的 KDoc 里挂账。
 *
 * ## 按切片交付的端点
 *
 * `enrollment` 模块按切片交付（DEV-PLAN §3）：S1＝学生档案（列表 47 / 建档 48），
 * S2＝入班（49），S3＝调班/移出（50/51），S4＝离校（52，挂 `enroll:student:manage`）
 * 与到期收口（55，挂 `enroll:expire:run`），S5a＝更正（56，挂 `enroll:student:manage`），
 * S5b＝班级名册（53，挂 `enroll:roster:read`）。
 * **权限码在 P0 就一次性定稿**（2026-10-10），因此这里把 5 个码全部声明出来、
 * 把尚未接线的码显式挂账——角色模板/前端摘要引用的是稳定的码，不能随切片上线再改名。
 *
 * 截至 S5b（2026-10-10），**3.1 的 5 个码全部已接线**；2026-10-15 为家长联系人新增
 * `enroll:guardian:read` / `enroll:guardian:manage`：S1 声明时先挂进 [PENDING_WIRING]，
 * S2 交付控制器时接线并清空挂账（见 [PENDING_WIRING] 的 KDoc）。
 */
class EnrollmentResourceCatalog : ResourceCatalogPort {

    override fun allResources(): List<ResourceNode> = ALL

    companion object {

        private const val ROOT = "enrollment"
        private const val STUDENT = "$ROOT.student"

        /** 家长联系人菜单的 code（`enrollment.guardian`），同时是维护按钮的父 code。 */
        private const val GUARDIAN = "$ROOT.guardian"

        /** 一级目录：与"班级与学期""员工"并列的独立业务面。 */
        val ENROLLMENT_ROOT = ResourceNode(
            code = ROOT,
            type = ResourceType.DIRECTORY,
            name = "学籍",
            icon = "id-card",
            sort = 25,
            tier = PermissionTier.TENANT,
        )

        /**
         * 学生档案菜单。
         *
         * 权限码用 `enroll:student:read`（**全校**学生档案的读权），菜单本身即代表"能进这个页面"；
         * `route` / `component` 是前端约定的落点（`kmp-admin-vue` 侧 `apps/web-antdv-next/src/views/enrollment/`），
         * 契约解除后前端可以先按此开工（见 `docs/ddd-modeling-v4/enrollment/DEV-PLAN.md` §7）。
         */
        val STUDENT_LIST = ResourceNode(
            code = STUDENT,
            type = ResourceType.MENU,
            parentCode = ROOT,
            name = "学生档案",
            icon = "user-list",
            route = "/enrollment/students",
            component = "enrollment/StudentList",
            sort = 10,
            permissionCode = "enroll:student:read",
            tier = PermissionTier.TENANT,
        )

        /**
         * `enroll:student:read` 与 `enroll:roster:read` **刻意分成两个码**（Q5 裁决，2026-10-10）。
         *
         * 这是 3.1 唯一真正的越权面：班主任/任课老师需要看**自己班**的名册（53，`roster:read`），
         * 但**不应该**能翻全校任意学生的档案（47，`student:read`）。把两者合成一个码，就等于
         * "给教师开名册"必然顺带"给教师开全校学籍检索"——那是一次静默的越权扩权。
         *
         * ⚠️ 因此 [TEACHER_ROLE_CODES] **故意为空**：本轮（Q5）不改教师最小权限集。
         * 将来把"我班名册"给到教师角色时，只能放 `enroll:roster:read`，绝不能放 `enroll:student:read`。
         */
        val STUDENT_REGISTER = button(
            code = "register",
            name = "学生建档与档案维护",
            permission = "enroll:student:manage",
            sort = 20,
        )

        /**
         * 归属管理（入班/调班/移出，49/50/51）。
         *
         * S2 已给端点 49 挂码；调班（50）/移出（51）在 S3 落地时**沿用本码**，
         * 不再新增权限码（Q5 裁决：5 个码定稿，不按动作细分）。
         */
        val MEMBERSHIP_MANAGE = button(
            code = "membership",
            name = "班级归属管理",
            permission = "enroll:membership:manage",
            sort = 30,
        )

        /** 班级名册查看（53）：S5b 已接线（`ClazzRosterController.roster`）；给教师角色的**只应是这一个**。 */
        val ROSTER_READ = button(
            code = "roster",
            name = "班级名册查看",
            permission = "enroll:roster:read",
            sort = 40,
        )

        /** 归属到期收口（55）：S4 已接线（`ClazzMembershipController.expireDue`）；运维/管理角色专用，不进教师角色。 */
        val EXPIRE_RUN = button(
            code = "expire",
            name = "归属到期收口",
            permission = "enroll:expire:run",
            sort = 50,
        )

        /**
         * 家长联系查询菜单（2026-10-15，端点 61「按联系电话反查学生与家长」）。
         *
         * 权限码 `enroll:guardian:read` 与 `enroll:student:read` **刻意分开**（D13 裁决）：
         * 反查的用途是"凭着家长报出的电话找孩子"，通常发生在招生/前台这类岗位，
         * 而翻全校档案是另一件事；合并会让"能反查"顺带变成"能翻全校档案"——
         * 与 [ROSTER_READ] 的分权理由完全同构（那边也不能顺带给出 `enroll:student:read`）。
         */
        val GUARDIAN_SEARCH = ResourceNode(
            code = GUARDIAN,
            type = ResourceType.MENU,
            parentCode = ROOT,
            name = "家长联系查询",
            icon = "contact-round",
            route = "/enrollment/guardians",
            component = "enrollment/GuardianSearch",
            sort = 20,
            permissionCode = "enroll:guardian:read",
            tier = PermissionTier.TENANT,
        )

        /**
         * 家长联系人维护按钮（2026-10-15，端点 58/59/60：新增 / 更正 / 删除）。
         *
         * 挂在本菜单下而不是学生档案菜单下：学生详情页里的维护入口由前端按**同一枚码**控制
         * （`useEnrollmentAccess.canManageGuardian`），资源树只声明"这枚码存在、归哪个菜单"。
         */
        val GUARDIAN_MANAGE = button(
            code = "manage",
            name = "家长联系人维护",
            permission = "enroll:guardian:manage",
            sort = 10,
            parent = GUARDIAN,
        )

        /** 扁平清单：父子关系由 `parentCode` 表达，`children` 恒为空。 */
        val ADMISSIONS = ResourceNode(
            code = "$ROOT.admissions",
            type = ResourceType.MENU,
            parentCode = ROOT,
            name = "招生登记",
            route = "/enrollment/admissions",
            component = "enrollment/admissions/index",
            sort = 15,
            permissionCode = "enroll:admission:read",
            tier = PermissionTier.TENANT,
        )

        val ADMISSION_MANAGE = ResourceNode(
            code = "$ROOT.admissions.manage",
            type = ResourceType.BUTTON,
            parentCode = "$ROOT.admissions",
            name = "招生登记办理",
            sort = 10,
            permissionCode = "enroll:admission:manage",
            tier = PermissionTier.TENANT,
        )

        val ALL: List<ResourceNode> = listOf(
            ADMISSIONS,
            ADMISSION_MANAGE,
            ENROLLMENT_ROOT,
            STUDENT_LIST,
            STUDENT_REGISTER,
            MEMBERSHIP_MANAGE,
            ROSTER_READ,
            EXPIRE_RUN,
            GUARDIAN_SEARCH,
            GUARDIAN_MANAGE,
        )

        /**
         * 本轮**刻意不给**教师角色任何 enrollment 权限（Q5）：见 [STUDENT_REGISTER] 的说明。
         *
         * 留成空集而不是整个省略，是为了让"教师角色与学籍的关系是什么"这个问题在代码里有
         * 一个可以回答的位置——空集本身就是"这里没有授权"的断言。
         */
        val TEACHER_ROLE_CODES: Set<String> = emptySet()

        /**
         * 已声明但尚未挂 `@PreAuthorize` 的权限码挂账集（由 `ResourceWiringRulesTest` 守卫）。
         * 3.1 五码与家长联系人两码均已全部接线，当前终态为空集。
         * 详述见 `docs/backend/design-notes/enrollment.md` §5.5。
         */
        val PENDING_WIRING: Set<String> = emptySet()

        /**
         * 按钮节点工厂：`BUTTON` 必须挂在某个 `MENU` 下且必须有权限码（`ResourceCatalog` 的校验规则）。
         *
         * 按钮的 code 用短名拼在父节点 code 后面（`enrollment.student.register`）；
         * 权限码与 code **不同**：code 是资源树节点的标识，权限码是鉴权用的授权串，
         * 两者的命名空间刻意不共用（同一个码将来可能挂到别的节点上，反之亦然）。
         *
         * `parent` 默认是学生档案菜单（3.1 的四个按钮），家长联系人的按钮显式传
         * [GUARDIAN]——默认值让既有调用点不必改，同时把"挂错菜单"变成一个显式决定。
         */
        private fun button(
            code: String,
            name: String,
            permission: String,
            sort: Int,
            parent: String = STUDENT,
        ) = ResourceNode(
            code = "$parent.$code",
            type = ResourceType.BUTTON,
            parentCode = parent,
            name = name,
            sort = sort,
            permissionCode = permission,
            tier = PermissionTier.TENANT,
        )
    }
}
