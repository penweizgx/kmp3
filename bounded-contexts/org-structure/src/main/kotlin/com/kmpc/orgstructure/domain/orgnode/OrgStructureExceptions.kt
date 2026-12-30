package com.kmpc.orgstructure.domain.orgnode

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode

/**
 * 节点不存在。
 *
 * 放在领域包而不是 api 包：它表达的是**领域事实**（"这个节点不在组织树里"），
 * 无论从 REST、事件监听还是将来的批处理入口发现它，都是同一件事。
 * 放在 api 包里会让应用层与适配器为了报这个错而反向依赖入站协议。
 *
 * 继承 [BizException] 并带上 [ErrorCode.ORG_NODE_NOT_FOUND]（404）：**对外是什么码、
 * 什么状态码、什么形状**由 `platform-web` 的全局 advice（`ApiExceptionAdvice`）
 * 从异常自带的信息推导，本上下文不再持有映射表（改造前这里只是 `RuntimeException`，
 * 映射散落在本模块自己的 advice 里）。具体文案（带上 nodeId）仍在抛出处给，
 * 便于排查——`msg` 可以更具体，**码不变**。
 */
class NodeNotFoundException(nodeId: Long) :
    BizException(
        ErrorCode.ORG_NODE_NOT_FOUND,
        "组织节点不存在：$nodeId",
        messageKey = "error.org_node_not_found.detail",
        messageArgs = arrayOf(nodeId),
    )

/**
 * 学段**没给**（`20010 CAMPUS_STAGE_REQUIRED`）。
 *
 * "没给"= `null` 或全空白：T12 建校区时缺 `stage`、T13 改学段时缺 `stage`、
 * 以及 T13 的 `campusId` 指向**不是校区**的节点——这三种情况的共同点是
 * **"这个操作需要校区学段语境，而请求里没有可用的学段语境"**，
 * 因此共用一个码（`docs/API.md` 第 1271 行的码表就是这么定义的：
 * "建校区未提供学段，或对非校区节点传了 stage"）。
 *
 * 与 `90001` 的分工是**契约定死的二分**（`docs/API.md` §3.3）：**取值范围**不对属于参数校验（`90001`
 * + `data.fieldErrors`），**根本没给 / 上下文不对**属于这个业务码。见 [InvalidCampusStageException]。
 *
 * 与 [com.kmpc.platform.domain.InvariantViolationException]（`90008`）的区别是**专属码**：
 * 前端据此把错误定位到校区表单的"学段"项，而不是弹一句泛化的"业务规则不满足"。
 */
class CampusStageRequiredException(detail: String? = null) :
    BizException(
        ErrorCode.CAMPUS_STAGE_REQUIRED,
        if (detail.isNullOrBlank()) ErrorCode.CAMPUS_STAGE_REQUIRED.msg else detail,
    )

/**
 * 学段**给了但不合法**（`90001 PARAM_INVALID` + `data.fieldErrors.stage`）。
 *
 * 为什么与"没给"分开：契约把"取值不在枚举内"归到 `90001` 家族（`docs/API.md` §5：
 * `90001` 可以带 `data.fieldErrors`，前端按字段高亮），而"没给"归到 `20010`
 * （"这个操作需要校区学段"）。两者都是 400，但对前端的动作不同：
 * 前者是"这个字段的值要改"，后者是"你还没给我一个校区学段语境"。
 *
 * `fieldErrors` 的形状与 `platform-web` 的 `@Valid` 映射一致（`{"stage": "原因"}`）——
 * 服务层校验与框架校验对前端是**同一个形状**，前端只需一套高亮逻辑。
 */
class InvalidCampusStageException(submittedStage: String?, validValues: String) :
    BizException(
        ErrorCode.PARAM_INVALID,
        "$PARAM_INVALID_MSG：stage ${submittedStage ?: "（空）"} 不是合法取值（可选值：$validValues）",
        mapOf("fieldErrors" to mapOf("stage" to "不是合法取值（可选值：$validValues）")),
    ) {
    private companion object {
        /** 与 `platform-web` 的字段级校验失败同一句话，便于前端把两类 400 并排显示。 */
        const val PARAM_INVALID_MSG = "参数校验失败"
    }
}

/**
 * 目标节点不是校区（T13 改学段）→ `20010`。
 *
 * 用 `20010 CAMPUS_STAGE_REQUIRED` 而不是 `90001`：契约明确写"对非校区节点传了 stage"
 * 属于 `20010` 的含义之一（`docs/API.md` §3.3 第 314 行、端点表 7a 行，
 * 且前端契约摘要 `kmp-admin-vue/docs/API-CONTRACT.md` 已按此写好）。
 * 本类保留独立的异常类型只为**消息更具体**：码一样，`msg` 点明实际类型，
 * 排查时不必再去查那行数据。
 */
class NotACampusException(nodeId: Long, actualType: String) :
    BizException(
        ErrorCode.CAMPUS_STAGE_REQUIRED,
        "目标节点不是校区（CAMPUS）：nodeId=$nodeId 的实际类型是 $actualType（学段只对校区有意义）",
    )

/**
 * 节点类型**给了但不合法**（`90001 PARAM_INVALID` + `data.fieldErrors.type`）。
 *
 * 用于 T17 `GET /api/org/nodes` 的 `type` 查询参数：取值不在可枚举集合内 ⇒ 参数校验失败
 * （`docs/API.md` §3.3 的二分口径：**取值范围**不对属于 `90001` + `data.fieldErrors`）。
 * 形状与 [InvalidCampusStageException] **逐字对齐**（同一句 `PARAM_INVALID_MSG`、
 * 同样的 `{"fieldErrors": {"<参数名>": "…"}}`），前端只需一套字段高亮逻辑。
 *
 * ## 为什么"不可枚举的类型"（`CLAZZ`）也报这个错，而不是返回空列表
 *
 * `OrgNodeType.CLAZZ` 是合法枚举值，但**班级不在 `t_org_node` 表里**（见该枚举的 KDoc）。
 * 接受它并返回 `[]` 会让调用方把"这个端点不回答班级问题"读成"这个租户没有班级"——
 * 一个由**静默省略**造成的错误结论。真话是"这个取值不在本端点的取值域内"，
 * 因此可选值清单里也不含它，让错误在第一次调用时就自我纠正。
 */
class InvalidOrgNodeTypeException(submittedType: String?, validValues: String) :
    BizException(
        ErrorCode.PARAM_INVALID,
        "$PARAM_INVALID_MSG：type ${submittedType ?: "（空）"} 不是合法取值（可选值：$validValues）",
        mapOf("fieldErrors" to mapOf("type" to "不是合法取值（可选值：$validValues）")),
    ) {
    private companion object {
        /** 与 [InvalidCampusStageException] 同一句话，便于前端把两类 400 并排显示。 */
        const val PARAM_INVALID_MSG = "参数校验失败"
    }
}

/**
 * 校区已建立过班级，学段冻结（T13 / README §4.1·A3、D12）。
 *
 * **含已结班的历史班级**：学段决定该校区班级**派生年级**（起始年级 + 学年差）的取数域，
 * 换学段会让历史班级的年级被**重新解释**（六年级的班可能变成"初三"）。
 * 因此判定条件是"这个校区下有没有任何一行非删除班级"，而不是"有没有在读班级"。
 *
 * 用 `90001`：这是"请求与当前数据状态不匹配"，不是参数格式问题。
 * 正确处置是**为新学段新建一个校区**（完全中学拆两个校区同理，C8/D12），而不是改历史校区的学段。
 */
class CampusStageFrozenException(campusId: Long) :
    BizException(
        ErrorCode.PARAM_INVALID,
        "该校区已建立过班级，学段已冻结：campusId=$campusId。" +
            "改学段会重解释这些班级的派生年级，请为新学段新建校区",
    )

/** 写入了未在 [CampusConfigRegistry] 登记的键。 */
class UnknownCampusConfigKeyException(key: String) :
    BizException(
        ErrorCode.PARAM_INVALID,
        "参数校验失败：未登记的校区配置键：$key",
        fieldErrors(key, "未登记的校区配置键"),
    )

/**
 * 试图通过通用配置接口写保留键。
 *
 * 当前唯一保留键是 `stage`：它必须走 T13，否则会绕过“有班级即冻结”的守卫。
 */
class ReservedCampusConfigKeyException(key: String) :
    BizException(
        ErrorCode.PARAM_INVALID,
        "参数校验失败：校区配置键 $key 为保留键，不能通过通用配置接口修改",
        fieldErrors(key, "保留键必须走专用接口修改"),
    )

/** 配置值的类型、范围、长度或候选取值不合法。 */
class InvalidCampusConfigValueException(key: String, detail: String) :
    BizException(
        ErrorCode.PARAM_INVALID,
        "参数校验失败：$key $detail",
        fieldErrors(key, detail),
    )

/** 试图清空注册表声明为必填的配置键。 */
class RequiredCampusConfigKeyException(key: String) :
    BizException(
        ErrorCode.PARAM_INVALID,
        "参数校验失败：校区配置键 $key 为必填项，不能清空",
        fieldErrors(key, "必填项不能清空"),
    )

private fun fieldErrors(key: String, detail: String): Map<String, Any> =
    mapOf("fieldErrors" to mapOf(key to detail))
