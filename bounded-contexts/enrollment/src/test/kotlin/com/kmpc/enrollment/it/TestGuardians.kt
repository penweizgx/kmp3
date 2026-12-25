package com.kmpc.enrollment.it

import com.kmpc.enrollment.application.command.NewGuardianContact

/**
 * 建档必带的那位家长联系人的测试夹具（2026-10-15 增量二，`GUARDIAN-PLAN.md` §16）。
 *
 * ## 为什么单开一个文件
 *
 * "新生建档时必须至少录入一个联系人"是**命令前置条件**，于是**所有**建档路径的测试夹具都要
 * 带上它：6 处 `RegisterStudentCmd` 与 10 处原始 `POST /api/enrollment/students` 请求体
 * （见 `GUARDIAN-PLAN.md` §16.3 D22）。把号码与 JSON 片段收敛到一处，改口径时只改一行；
 * 抄十遍则会出现在某个文件里悄悄漂成另一个号，而那种漂移没有任何用例会发现。
 *
 * ## 刻意最小（姓名/关系都不填）
 *
 * 姓名选填（N2），关系选填（N4），所以"必带的那条"完全可以只有电话。
 * 用例里凡是要断言"某个学生有几条联系人"的地方，第一条恒是本夹具；
 * 断言姓名/关系为 `null` 也比断言一个测试造出来的名字更能说明"这两列真的可选"。
 *
 * ⚠️ 跨学生同号是**预期数据**（N3：多胞胎/兄弟姐妹），因此本夹具在所有用例里复用同一个号码
 * 是合法的：唯一性只在 `(studentId, phone)` 上（R4），不同学生之间不冲突。
 */
internal const val TEST_GUARDIAN_PHONE = "13900009001"

/** 建档时必带的那条联系人（收单号默认 [TEST_GUARDIAN_PHONE]）。 */
internal fun testGuardian(
    name: String? = null,
    phone: String = TEST_GUARDIAN_PHONE,
    relation: String? = null,
) = NewGuardianContact(name = name, phone = phone, relation = relation)

/** 命令式建档（`RegisterStudentCmd`）用的 `guardians` 值：恰好一条，满足 R11。 */
internal val testGuardians: List<NewGuardianContact> get() = listOf(testGuardian())

/**
 * 原始 JSON 请求体里内联的 `guardians` 片段（**不带**首尾逗号）。
 *
 * 用法：`"""{"name":"$name",${guardiansJson()},"commandId":"$id"}"""`。
 * 传 `phone = null` 可以得到"故意非法"的变体（例如 `"not-a-phone"`）——需要测非法输入时
 * 请直接写字面量，不要用本函数，免得读的人以为这里有隐藏默认。
 */
internal fun guardiansJson(phone: String = TEST_GUARDIAN_PHONE): String =
    """"guardians":[{"phone":"$phone"}]"""
