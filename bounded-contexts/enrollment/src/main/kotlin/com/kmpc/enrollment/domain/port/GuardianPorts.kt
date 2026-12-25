package com.kmpc.enrollment.domain.port

import com.kmpc.enrollment.domain.guardian.GuardianContact

/**
 * 家长联系人仓储（领域端口，适配器在 `infrastructure/persistence`）。
 *
 * ## 为什么和 [StudentRepository]、[ClazzMembershipRepository] 分开
 *
 * 三个聚合各自回答一个问题（学生是谁 / 谁在哪个班待了多久 / 这个学生的联系人是谁），
 * 各自有独立的并发口径（学生行是归属写入的互斥点，联系人写入的互斥点**同样是学生行**，
 * 见 [lockForUpdate][StudentRepository.lockForUpdate] 的 KDoc）。
 *
 * ## 为什么有 `maxIssuedGuardianSequence` 而不是 `count`
 *
 * 与 [StudentRepository.maxIssuedStudentSequence] 同一口径：发号器要的是"**绝不会撞**的下界"，
 * 而不是"有几条联系人"。行会被逻辑删除、编号会有空洞、库可能从备份恢复（计数器是平台表、
 * 更容易丢），因此口径是 `MAX(联系人 id) 反解出的序号`（含墓碑行），见
 * [com.kmpc.enrollment.infrastructure.sequence.MySqlGuardianContactNumberSequence] 的 KDoc。
 */
interface GuardianContactRepository {

    /**
     * 按 id 取联系人。
     *
     * 不存在、已删除（逻辑删除）、或属于别的租户，**一律返回 `null`**（本仓不区分三者，
     * 见 [com.kmpc.enrollment.domain.guardian.guardianNotFound]）。
     */
    fun findById(contactId: Long): GuardianContact?

    /**
     * **加锁读**联系人行（`SELECT … FOR UPDATE`），用于"确实要写这一行"的路径（EC9/EC10）。
     *
     * ## 加锁顺序：先学生行、后联系人行
     *
     * 与归属写入同一纪律（`ClazzMembershipCommandHandler` 的先例）：先普通读拿到 `studentId`，
     * 锁**学生行**（同一学生的所有联系人写入的串行化点），再加锁重读联系人行。
     *
     * 为什么必须**加锁重读**而不是信第一次的普通读：命令处理的第一步（幂等预留）已经用普通读
     * 建立了 `REPEATABLE READ` 的读视图，普通读可能拿到过期快照；本方法是**当前读**。
     */
    fun findByIdForUpdate(contactId: Long): GuardianContact?

    /**
     * 在某学生下按**精确**电话找**未删除**的联系人（R4 唯一性预检）。
     *
     * 调用方必须已经锁住该学生行，否则并发下两个请求会双双"没查到"。
     * `phone` 传入的应当是 [com.kmpc.enrollment.domain.guardian.GuardianPhone] 归一化后的值。
     */
    fun findActiveByStudentAndPhone(studentId: Long, phone: String): GuardianContact?

    /**
     * 取某学生**全部未删除**的联系人（端点 57 / RM8 的读侧）。
     *
     * 不分页：需求是"一个学生的家长联系人"，单个学生的联系人是个位数；
     * 顺序由适配器固定（**`contactId` 升序**，`GUARDIAN-PLAN.md` §6.2：稳定且与创建顺序一致），
     * 保证同一请求的响应可复现。
     */
    fun findActiveByStudent(studentId: Long): List<GuardianContact>

    /**
     * 按电话**分页**取联系人（端点 61 / RM9 的反查）。
     *
     * 精确匹配（R10：不前缀、不模糊）：`phone` 是检索主键，模糊匹配会让"这一个号码"
     * 变成"一串号码"，而反查的用途恰恰是确认"这个号码对应哪几个学生"。
     * 顺序由适配器固定（**`studentId` 升序**，计划 §6.3；同一号码在每个学生下至多一条，
     * 因此这个顺序天然唯一）——**必须**稳定，否则翻页会重复/漏行。
     */
    fun findPageByPhone(phone: String, offset: Int, size: Int): List<GuardianContact>

    /**
     * 按电话统计未删除的联系人总数（端点 61 分页外壳的 `total`）。
     *
     * 与 [findPageByPhone] 必须是**同一套过滤条件**（`phone` 精确、排除已删除）；
     * 两者不一致会让分页外壳与明细互相矛盾（`total` 说 3 条、翻页只有 2 条）。
     */
    fun countByPhone(phone: String): Long

    /** 本租户**已发放过的最大联系人序号**（含逻辑删除行）；一个都没有时返回 `0`。 */
    fun maxIssuedGuardianSequence(): Int

    /** 落库（插入或更新，由适配器按 id 是否存在区分）；[GuardianContact.removed] 为真时写逻辑删除标记。 */
    fun save(contact: GuardianContact)
}

/**
 * 联系人序号发放（领域端口）。
 *
 * ## 序号与联系人行必须同生共死
 *
 * 实现加入调用方事务（`REQUIRED`，**不是** `REQUIRES_NEW`）：命令回滚时序号一起回滚，
 * 否则会留下"一个从来没有过的联系人占了一个号"。与学生序号、归属序号同取舍
 * （与租户编号 platform-tenant 的独立事务相反）。
 */
fun interface GuardianContactNumberSequencePort {

    /** 发放某租户的下一个联系人序号（1~99999）。 */
    fun nextGuardianContactSequence(tenantId: Long): Int
}
