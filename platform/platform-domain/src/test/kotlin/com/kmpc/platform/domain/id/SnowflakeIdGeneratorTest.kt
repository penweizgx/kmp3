package com.kmpc.platform.domain.id

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * `SnowflakeIdGenerator` 的**确定性**行为用例：固定时钟、不启动 Spring、不依赖"多跑几次碰巧不红"。
 *
 * ## 为什么这些用例存在（一次真实的随机红灯）
 *
 * `:bounded-contexts:org-structure:test` 连跑 15 次红 5 次（约 1/3）。现场是一条
 * `EntityExistsException: A different object with the same identifier value was already associated with
 * this persistence context`，读起来像"持久化上下文坏了"，实际是**生成器给出了重复 id**：
 * 位布局写成 `(ts shl 12) or (nodeId shl 12) or seq`，等价于 `((ts or nodeId) shl 12) or seq`——
 * 节点号把时间戳最低 10 位"或"掉了，于是**同一实例在相邻毫秒、且两次都是本毫秒第一个 id
 * （`seq == 0`）时返回完全相同的 id**（默认 `nodeId = 1` 时，相邻的偶数毫秒即撞号）。
 *
 * 触发条件很普通：任何"同一个事务里连续生成 ≥2 个 id"的路径。校区日历覆盖一次生成多行、
 * platform-tenant 入驻一次生成"租户 id + 入驻案 id"、identity-access 并发定义角色/注册账号都属此类；
 * 两次 `nextId()` 实测只隔 244~700 µs，频繁跨毫秒边界，所以表现为偶发。
 * 同一缺陷在真实数据库上也复现过：`RoleCommandsIT` 报
 * `Duplicate entry '867463852781568' for key 't_role_9000601.PRIMARY'`。
 *
 * 因此本用例**直接钉住位布局本身**（能反解回 ts/nodeId/seq、相邻毫秒不撞号、按生成顺序严格递增），
 * 而不是通过替身绕开——替身会把真实算法藏起来，这个缺陷正是这样藏了很久的。
 */
class SnowflakeIdGeneratorTest {

    /** 自定义纪元（与生成器默认值一致），用于反解校验。 */
    private val epoch = 1_577_836_800_000L

    @Test
    fun `位布局可反解：id 中的时间戳、节点号、序列号与输入一致`() {
        val millis = 1_700_000_000_000L
        val generator = SnowflakeIdGenerator(nodeId = 37, clock = { millis })

        val first = generator.nextId()
        val second = generator.nextId()

        // 布局：1 位符号位 + 41 位毫秒 + 10 位节点号 + 12 位序列号，解读顺序必须与写入顺序一致
        assertEquals(0L, first shr 63, "符号位不得被置位（id 必须是非负整数）")
        assertEquals(millis - epoch, first shr 22, "高位应为 (时间戳 - 纪元)，即 41 位毫秒字段")
        assertEquals(37L, (first shr 12) and 0x3FF, "中间 10 位应为节点号")
        assertEquals(0L, first and 0xFFF, "本毫秒第一个 id 的序列号应为 0")
        assertEquals(1L, second and 0xFFF, "本毫秒第二个 id 的序列号应为 1")
        assertEquals(first shr 12, second shr 12, "同一毫秒内除序列号外其余位必须完全相同")
    }

    @Test
    fun `相邻毫秒各自生成第一个 id 时不得撞号`() {
        var millis = 1_700_000_000_000L
        val generator = SnowflakeIdGenerator(nodeId = 1, clock = { millis })

        // 位布局重叠时，相邻的偶数毫秒（默认节点号 1 会把时间戳最低位"或"成 1）会返回同一个 id
        val ids = buildList {
            repeat(6) {
                add(generator.nextId())
                millis += 1
            }
        }

        assertEquals(ids.size, ids.distinct().size, "相邻毫秒的 id 必须互不相同，实际得到：$ids")
    }

    @Test
    fun `按生成顺序严格递增`() {
        var millis = 1_700_000_000_000L
        val generator = SnowflakeIdGenerator(nodeId = 1, clock = { millis })

        val ids = buildList {
            repeat(50) {
                // 一半调用落在同一毫秒（走序列号），一半跨到下一毫秒
                if (it % 2 == 1) millis += 1
                add(generator.nextId())
            }
        }

        assertTrue(
            ids.zipWithNext().all { (a, b) -> a < b },
            "id 必须严格递增（否则『按 id 排序 ≈ 按创建时间排序』不成立），实际得到：$ids",
        )
    }

    @Test
    fun `同一实例在同一毫秒内靠序列号区分`() {
        val millis = 1_700_000_000_000L
        val generator = SnowflakeIdGenerator(nodeId = 1, clock = { millis })

        val ids = (1..5).map { generator.nextId() }

        assertEquals(ids.size, ids.distinct().size, "同一毫秒内的 5 次生成必须互不相同（序列号递增）：$ids")
    }

    @Test
    fun `同一毫秒发满 4096 个 id 后跨毫秒继续发号且不与已发出的重复`() {
        var millis = 1_700_000_000_000L
        val generator = SnowflakeIdGenerator(nodeId = 1, clock = { millis })

        // 12 位序列号 = 每毫秒 4096 个：这一批必须互不相同（序列号不能被"或"掉或复用）
        val ids = (1..4096).map { generator.nextId() }
        assertEquals(4096, ids.distinct().size, "同一毫秒内 4096 个 id 必须互不相同")

        millis += 1
        assertTrue(generator.nextId() !in ids.toSet(), "跨毫秒后的第一个 id 不得与已发出的 id 重复")
    }

    @Test
    fun `时钟回拨直接拒绝服务而不是冒险生成重复 id`() {
        var millis = 1_700_000_000_000L
        val generator = SnowflakeIdGenerator(nodeId = 1, clock = { millis })
        generator.nextId()

        millis -= 1

        assertFailsWith<IllegalStateException> {
            generator.nextId()
        }
    }

    @Test
    fun `id 的十进制文本只由数字组成且为正数，可安全拼进分表名`() {
        val generator = SnowflakeIdGenerator(nodeId = 1, clock = { 1_700_000_000_000L })

        val id = generator.nextId()
        // id 已是 `Long`（bigint 主键）：拼表名取的是它的十进制文本，因此这里钉住的是**文本形态**
        // （纯十进制数字、无正负号与科学计数法），而不是"值本身是字符串"
        val text = id.toString()

        assertTrue(
            text.isNotEmpty() && text.all { it in '0'..'9' },
            "id 会拼进表名（`t_org_node_<id>`），十进制文本必须是纯数字：$text",
        )
        assertTrue(id > 0, "id 必须为正数：$id")
    }

    /**
     * 同节点号的多实例会撞号：这是 KDoc 里**文档化的部署约束**，不是位布局能修掉的东西
     * （不同进程各自维护 `lastTimestamp`/`sequence`，同一毫秒都从 `seq = 0` 开始）。
     *
     * 保留这条用例是为了让约束**可执行地**留在仓库里：同一个 JVM 里若起多个 Spring 上下文
     * （测试常见），各上下文会各建一个生成器、节点号都是默认值 ⇒ 必须换成确定性替身
     * （`OrgStructureIntegrationTest` / `OrgStructureApiTest` / `IdentityAccessTestApplication`
     * / `OnboardingIntegrationTest` 都是这么做的）。
     */
    @Test
    fun `同一 JVM 内两个同节点号的生成器在同一毫秒会生成完全相同的 id`() {
        val millis = 1_700_000_000_000L
        val first = SnowflakeIdGenerator(nodeId = 1, clock = { millis })
        val second = SnowflakeIdGenerator(nodeId = 1, clock = { millis })

        assertEquals(
            first.nextId(),
            second.nextId(),
            "同节点号的两个实例在同一毫秒必然撞号 ⇒ 测试必须用确定性替身，生产多实例必须各自配置节点号",
        )
    }
}
