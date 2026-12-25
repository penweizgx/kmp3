package com.kmpc.enrollment.domain.guardian

import com.kmpc.platform.domain.BaseAggregateRoot
import com.kmpc.platform.domain.requireInvariant
import java.time.Instant

/**
 * 家长联系人聚合（`t_guardian_contact`，方案 A）：表达某学生的一个联系人事实，`studentId` 软引用无级联。
 * `phone` 为唯一必填业务字段（严格 11 位手机号）；删除为逻辑删除终态，重复删除答 `400 + 50005`。
 * 详述见 `docs/backend/design-notes/enrollment.md` §4.7。
 */
class GuardianContact private constructor(
    val contactId: Long,
    val tenantId: Long,
    val studentId: Long,
    name: String?,
    phone: String,
    relation: String?,
) : BaseAggregateRoot(contactId) {

    /** 姓名（`null` = **未填**，不是"未知"这个取值；一学生下不要求唯一）。 */
    var name: String? = name
        private set

    /** 联系电话（严格 11 位手机号，已去首尾空白）。**必填**，没有可空取值。 */
    var phone: String = phone
        private set

    /** 与孩子的关系（自由文本，`null` = 未填）：爸爸 / 妈妈 / 爷爷 / 外婆 / 继母 …，最长 [MAX_RELATION_LENGTH] 字。 */
    var relation: String? = relation
        private set

    /**
     * 是否已被删除（逻辑删除，**终态**）。
     *
     * 只由 [remove] 置位，且只在本进程内为真——JPA 读不到已删除的行。
     */
    var removed: Boolean = false
        private set

    /**
     * 更正（EC9）：`null` = 不修改，空白 = 未提供，`clearXxx` = 显式清空。
     *
     * ## 三条语义（与 `Student.revise` 同构，逐条写在守卫里）
     *
     * 1. `name` / `relation` 传 `null` **或**只含空白 ⇒ **不修改**（不是清空）；
     * 2. 清空必须显式：`clearName` / `clearRelation` 为 `true`；
     * 3. `clearXxx = true` 与"同时给了非空新值"**互相矛盾** ⇒ 拒绝（不猜调用方想做什么）；
     *    与"给了空白值"**不算矛盾**（空白本来就等于未提供）。
     *
     * `phone` 没有 `clearPhone`：它是必填字段，只能改、不能清空（[GuardianPhone.requireValid]）。
     *
     * ## 至少一项真变化（R9）
     *
     * 三项归一化后与现值逐项比较，**全都没变** ⇒ `400 + 90001`。这不是吹毛求疵：
     * 一次"没有变化"的更正会写一条 `opt_version` 递增的行并发出一个语义为空的事件，
     * 读侧据此更新投影、运维据此排查，都是在追一件没发生的事。
     *
     * @return EE9（带**全量新值**与 `changedFields`，理由见 `GuardianContactRevisedEvt` 的 KDoc）
     */
    fun revise(
        name: String?,
        phone: String?,
        relation: String?,
        clearName: Boolean,
        clearRelation: Boolean,
        revisedAt: Instant,
    ): GuardianContactRevisedEvt {
        requireInvariant(!removed, "家长联系人已删除，不能更正：contactId=$contactId")

        val normalizedName = optionalGuardianText(name, FIELD_NAME_LABEL, MAX_NAME_LENGTH)
        val normalizedRelation = optionalGuardianText(relation, FIELD_RELATION_LABEL, MAX_RELATION_LENGTH)
        requireGuardianRule(
            !(clearName && normalizedName != null),
            "clearName 与新的姓名不能同时给出：要么清空、要么改成一个非空值",
        )
        requireGuardianRule(
            !(clearRelation && normalizedRelation != null),
            "clearRelation 与新的关系不能同时给出：要么清空、要么改成一个非空值",
        )

        val newName = if (clearName) null else normalizedName ?: this.name
        val newRelation = if (clearRelation) null else normalizedRelation ?: this.relation
        // 电话：空白/缺失 = 不修改；给了非空值就必须是合法手机号（没有"清空电话"这条路）。
        val newPhone = phone?.takeIf { it.isNotBlank() }?.let { GuardianPhone.requireValid(it) } ?: this.phone

        // 先把现值取成局部量：`buildList` 的接收者是 MutableList，`this.name` 会解析到列表上
        // （编译器直接报 Unresolved reference），语义上也该比的是"聚合的现值"。
        val currentName = this.name
        val currentPhone = this.phone
        val currentRelation = this.relation
        val changedFields = buildList {
            if (newName != currentName) add(FIELD_NAME)
            if (newPhone != currentPhone) add(FIELD_PHONE)
            if (newRelation != currentRelation) add(FIELD_RELATION)
        }
        requireGuardianRule(
            changedFields.isNotEmpty(),
            "没有检测到任何变化，更正请求未产生修改：contactId=$contactId",
        )

        this.name = newName
        this.phone = newPhone
        this.relation = newRelation

        val event = GuardianContactRevisedEvt(
            contactId = contactId,
            studentId = studentId,
            tenantId = tenantId,
            name = newName,
            phone = newPhone,
            relation = newRelation,
            changedFields = changedFields,
            revisedAt = revisedAt,
        )
        register(event)
        return event
    }

    /**
     * 删除（EC10）：置 [removed] 并发 EE10。
     *
     * ⚠️ 这里的 `requireInvariant` 是**技术兜底**，不是对外口径：正常路径上"删一条已删除的
     * 联系人"在应用层就已经答了 `400 + 50005`（查不到 ⇒ [guardianNotFound]；同事务内重复
     * 调用才会走到这里）。对外**不会**因此多一个错误码。
     */
    fun remove(removedAt: Instant): GuardianContactRemovedEvt {
        requireInvariant(!removed, "家长联系人已删除，不能重复删除：contactId=$contactId")
        removed = true
        val event = GuardianContactRemovedEvt(
            contactId = contactId,
            studentId = studentId,
            tenantId = tenantId,
            phone = phone,
            removedAt = removedAt,
        )
        register(event)
        return event
    }

    companion object {

        /** 姓名长度上限（与 `t_guardian_contact.name` 的 `VARCHAR(50)` 一致）。 */
        const val MAX_NAME_LENGTH = 50

        /** 关系长度上限（与 `t_guardian_contact.relation` 的 `VARCHAR(16)` 一致）。 */
        const val MAX_RELATION_LENGTH = 16

        /** `changedFields` 里的字段名（对外回执与发件箱负载都按这三个常量）。 */
        const val FIELD_NAME = "name"
        const val FIELD_PHONE = "phone"
        const val FIELD_RELATION = "relation"

        private const val FIELD_NAME_LABEL = "姓名"
        private const val FIELD_RELATION_LABEL = "关系"

        /**
         * 新增联系人（EC8）。
         *
         * **本方法不做唯一性检查**：同一学生下是否已有同号码（R4）是**跨行**事实，
         * 需要仓储查询；聚合只守"这一行自己是否合法"。应用层先锁学生行、再预检、再调本方法。
         *
         * @param addedAt 操作时间（由命令处理器给出的 `BusinessClock`/`Clock`，聚合不自己取时间）
         */
        fun create(
            contactId: Long,
            tenantId: Long,
            studentId: Long,
            name: String?,
            phone: String,
            relation: String?,
            addedAt: Instant,
        ): GuardianContact {
            val normalizedName = optionalGuardianText(name, FIELD_NAME_LABEL, MAX_NAME_LENGTH)
            val normalizedPhone = GuardianPhone.requireValid(phone)
            val normalizedRelation = optionalGuardianText(relation, FIELD_RELATION_LABEL, MAX_RELATION_LENGTH)

            val contact = GuardianContact(
                contactId = contactId,
                tenantId = tenantId,
                studentId = studentId,
                name = normalizedName,
                phone = normalizedPhone,
                relation = normalizedRelation,
            )
            contact.register(
                GuardianContactAddedEvt(
                    contactId = contactId,
                    studentId = studentId,
                    tenantId = tenantId,
                    name = normalizedName,
                    phone = normalizedPhone,
                    relation = normalizedRelation,
                    addedAt = addedAt,
                ),
            )
            return contact
        }

        /**
         * 从持久化快照重建（**只允许仓储适配器调用**）。
         *
         * 不做任何守卫：库里已有的行就是事实（例如历史上存过一个 10 位号码的行——那是脏数据，
         * 要能读出来修，重建时复述格式规则只会让历史数据读不出来），因此也**不取** `removed`：
         * JPA 路径看不到已删除的行（[removed] 恒为 `false`）。
         */
        fun rehydrate(
            contactId: Long,
            tenantId: Long,
            studentId: Long,
            name: String?,
            phone: String,
            relation: String?,
            version: Long,
        ): GuardianContact = GuardianContact(
            contactId = contactId,
            tenantId = tenantId,
            studentId = studentId,
            name = name,
            phone = phone,
            relation = relation,
        ).also { it.restorePersistedVersion(version) }
    }
}

/**
 * 可选文本字段的归一化：`trim` 后为空一律当**未填**（`null`）。
 *
 * 这么定是为了让"缺字段（JSON 里没有 / `null`）"与"传了空串/纯空白"在**同一口径**下合并——
 * 前端的空输入框天然会送出 `""`，若把它当成"清空"，`revise` 的 `clearXxx` 就形同虚设。
 *
 * 超长 ⇒ `400 + 90001`（与库列长一致，避免被 MySQL 截断成"看起来成功了"）。
 */
private fun optionalGuardianText(raw: String?, field: String, maxLength: Int): String? {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty()) return null
    requireGuardianRule(
        text.length <= maxLength,
        "$field 最长 $maxLength 字，实际 ${text.length} 字",
    )
    return text
}
