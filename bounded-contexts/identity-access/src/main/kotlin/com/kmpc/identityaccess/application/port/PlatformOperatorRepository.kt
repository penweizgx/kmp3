package com.kmpc.identityaccess.application.port

import com.kmpc.identityaccess.domain.platform.PlatformOperator

/**
 * 平台授权仓储端口（`p_platform_operator`，**平台级**表：无租户后缀）。
 *
 * ## 只有读，没有写（刻意的）
 *
 * 授权与撤销由**运维的 SQL** 完成（`docs/RUNBOOK.md` 的"登记/撤销平台管理员"），
 * 本端口只提供"这个账号是不是平台管理员"这一个查询。
 *
 * 不提供写路径的理由是**权限自举**：平台管理员是整个系统里权限最大的身份，
 * 任何"授予平台管理员"的接口本身都需要一个更强的身份来把关——而那个身份不存在，
 * 于是只能退化成"任何已登录账号都能把自己变成平台管理员"。宁可让授予这一步
 * 显式地留在运维手上（可审计、可复核），也不在代码里开一条无人把关的提权路径。
 *
 * ## 为什么按账号查而不是按 id 查
 *
 * 调用方（登录、每请求鉴权）永远只有**账号 id**（来自令牌），没有也不需要知道这一行的
 * 代理主键。因此端口的入参就是 `accountId`，让"代理主键"留在基础设施里。
 */
interface PlatformOperatorRepository {

    /**
     * 某账号的**全部生效授权**（`enabled = 1`），按角色 code 排序；没有授权返回空清单。
     *
     * 返回清单而不是单个对象：`(account_id, role_code)` 是唯一键，同一个账号将来可以有
     * 多个平台角色（今天只有一个）。返回空清单是**正常状态**（绝大多数账号都是这样），
     * 刻意不抛异常——它在每请求路径上被调用，用异常表达会让日志里全是"错误"。
     */
    fun findEnabledByAccountId(accountId: Long): List<PlatformOperator>
}
