package com.kmpc.platform.domain.id

/**
 * 聚合主键生成端口。
 *
 * 聚合 id 由应用侧生成（ADR-0005：高频写入表不用 `IDENTITY` 自增主键，无法批处理），
 * 因此"生成 id"是领域层就要有的能力，而不是持久化细节。
 */
fun interface IdGenerator {
    /** 生成一个全局唯一的聚合 id（64 位整数，`bigint` 主键直存）。 */
    fun nextId(): Long
}

/**
 * 雪花 id 生成器（64 位：41 位毫秒时间戳 + 10 位节点 + 12 位序列号）。
 *
 * 蓝图规定"内部主键为雪花 id"（platform-tenant R3、各上下文聚合亦然），
 * 选它的理由不是"分布式唯一"这种泛泛之说，而是本项目的两条具体约束：
 *
 * 1. **id 要能进表名**：租户 id 会变成分表后缀（`t_org_node_<tenantId>`）。
 *    UUID 带连字符、长度也长；雪花 id 是纯十进制数字（`Long`），拼表名天然安全（配合端口处的格式校验）。
 * 2. **要能单机有序**：按 id 排序 ≈ 按创建时间排序，翻页与排查都省一次索引回查。
 *
 * ## 已知局限（必须显式承认）
 *
 * - **时钟回拨直接抛异常**，不做等待或补偿：回拨意味着可能生成重复 id，
 *   而重复的租户 id 会造成两个租户共用一套分表——**数据串租户**，是本项目最严重的故障类型。
 *   宁可拒绝服务，也不冒这个风险。
 * - **序列号耗尽时自旋到下一毫秒**：单节点每毫秒上限 4096 个 id，对当前规模远远够用。
 * - `nodeId` 由部署配置提供；**多实例必须各不相同**，否则同一毫秒内可能撞号。
 * - **位布局曾经写错**（节点号与时间戳字段重叠，相邻毫秒会撞号），2026-09-17 修好；
 *   修复**之前**生成的 id 与之后的 id 在数值上不可比（`按 id 排序 ≈ 按创建时间排序`只在本侧成立）。
 *   影响仅限本机开发库里的演示数据——本项目尚无生产部署，没有需要迁移的存量 id。
 */
class SnowflakeIdGenerator(
    private val nodeId: Long = DEFAULT_NODE_ID,
    private val epochMillis: Long = DEFAULT_EPOCH_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
) : IdGenerator {

    private var lastTimestamp: Long = -1L
    private var sequence: Long = 0L

    init {
        require(nodeId in 0L..MAX_NODE_ID) { "nodeId 必须在 0..$MAX_NODE_ID 之间，实际为 $nodeId" }
    }

    @Synchronized
    override fun nextId(): Long {
        var timestamp = clock()

        if (timestamp < lastTimestamp) {
            throw IllegalStateException(
                "检测到时钟回拨：上次 $lastTimestamp，本次 $timestamp（相差 ${lastTimestamp - timestamp} ms）。" +
                    "拒绝生成 id——回拨期间生成的重复 id 会导致两个租户共用一套分表。请校正系统时间后重启。"
            )
        }

        if (timestamp == lastTimestamp) {
            sequence = (sequence + 1) and MAX_SEQUENCE
            if (sequence == 0L) {
                // 本毫秒序列号用尽，自旋到下一毫秒
                while (timestamp <= lastTimestamp) {
                    timestamp = clock()
                }
            }
        } else {
            sequence = 0L
        }

        lastTimestamp = timestamp

        return (timestamp - epochMillis) shl NODE_SHIFT or (nodeId shl SEQUENCE_BITS) or sequence
    }

    private companion object {
        const val SEQUENCE_BITS = 12
        const val NODE_BITS = 10

        /**
         * 节点号左移位数 = 序列号位数 + 节点号位数 = 22。
         *
         * **这里曾经写错成 `SEQUENCE_BITS`（12）**，于是节点号字段与时间戳字段**重叠**：
         *
         * ```
         * 错误：(ts shl 12) or (nodeId shl 12) or seq = ((ts or nodeId) shl 12) or seq
         *                                                      ↑ 时间戳最低 10 位被节点号"或"掉
         * 正确：(ts shl 22) or (nodeId shl 12) or seq
         * ```
         *
         * 后果不是"id 不好看"，而是**同一个实例在相邻毫秒会生成完全相同的 id**：
         * 两次调用若都是"本毫秒第一个 id"（`seq == 0`），且时间戳在节点号占用的低位上恰好相同
         * （默认 `nodeId = 1` 时即**相邻的偶数毫秒**），则 `(ts or nodeId)` 相等 ⇒ **id 完全相同**。
         *
         * 发现过程（保留下来，因为它说明这类缺陷长什么样）：`org-structure` 的校区日历覆盖用例
         * 在同一事务里连续 `persist` 两行，两次 `nextId()` 相隔仅 244~700 µs、频繁跨毫秒边界，
         * 于是约 1/3 概率撞号，Hibernate 报 `NonUniqueObjectException`（Spring 包装成
         * `EntityExistsException`，读起来像"持久化上下文坏了"）。同一缺陷在真实数据库上也复现过：
         * `identity-access` 的并发定义角色用例报 `Duplicate entry ... for key 't_role_9000601.PRIMARY'`。
         *
         * 修好后由 `SnowflakeIdGeneratorTest` 用**固定时钟**钉住位布局（能反解回 ts/nodeId/seq、
         * 相邻毫秒不撞号、按生成顺序严格递增），不再依赖"跑很多次碰巧不红"。
         */
        const val NODE_SHIFT = SEQUENCE_BITS + NODE_BITS
        const val MAX_SEQUENCE = (1L shl SEQUENCE_BITS) - 1
        const val MAX_NODE_ID = (1L shl NODE_BITS) - 1

        /** 默认节点号；多实例部署必须各自配置。 */
        const val DEFAULT_NODE_ID = 1L

        /**
         * 自定义纪元 2020-01-01T00:00:00Z。
         *
         * 用自定义纪元而不是 Unix 纪元：41 位毫秒只有约 69 年，从 2020 起算可用到 2089，
         * 不会在项目生命周期内溢出。
         */
        const val DEFAULT_EPOCH_MILLIS = 1_577_836_800_000L
    }
}
