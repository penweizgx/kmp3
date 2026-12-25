package com.kmpc.identityaccess.api

import com.kmpc.contracts.response.ApiResponse
import com.kmpc.contracts.vo.PermissionTier
import com.kmpc.contracts.vo.ResourceNode
import com.kmpc.contracts.vo.ResourceType
import com.kmpc.identityaccess.application.permissionresource.PermissionResourceHandlers
import com.kmpc.identityaccess.application.permissionresource.PermissionResourceUpsertCmd
import com.kmpc.identityaccess.domain.role.PermissionResource
import com.kmpc.identityaccess.domain.role.ResourceSource
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

/**
 * 权限资源 CRUD 端点。
 *
 * ## 现阶段的授权口径
 *
 * 只要求登录令牌，暂不挂权限码（`@PreAuthorize`）。这样前端可以先接入页面联调；
 * 后续开放运营使用时再补 `identity:resource:*` 一类权限码，不需要改变 URL 与请求契约。
 *
 * ## 与只读资源树端点的分工
 *
 * `GET /api/identity/resources` 面向“角色配置树”，返回嵌套 [ResourceNode]；
 * 本控制器面向“资源维护”，提供扁平 CRUD。两者读同一张 `p_resource`，
 * 因此 CRUD 成功后下一次角色配置/菜单请求立即能看到新树。
 */
@RestController
@RequestMapping("/api/permission-resources")
class PermissionResourceController(
    private val handlers: PermissionResourceHandlers,
) {

    @GetMapping
    fun list(): ApiResponse<List<PermissionResourceResponse>> =
        ApiResponse.ok(handlers.list().map { PermissionResourceResponse.of(it) })

    @GetMapping("/{code}")
    fun findBy(@PathVariable code: String): ApiResponse<PermissionResourceResponse> =
        ApiResponse.ok(PermissionResourceResponse.of(handlers.findBy(code)))

    @PostMapping
    fun create(@RequestBody request: PermissionResourceUpsertRequest): ApiResponse<PermissionResourceResponse> =
        ApiResponse.ok(
            PermissionResourceResponse.of(
                handlers.create(PermissionResourceUpsertCmd(request.toNode())),
            ),
        )

    @PostMapping("/{code}/update")
    fun update(
        @PathVariable code: String,
        @RequestBody request: PermissionResourceUpsertRequest,
    ): ApiResponse<PermissionResourceResponse> =
        ApiResponse.ok(
            PermissionResourceResponse.of(
                handlers.update(code, PermissionResourceUpsertCmd(request.toNode(code))),
            ),
        )

    @PostMapping("/{code}/delete")
    fun delete(@PathVariable code: String): ApiResponse<PermissionResourceResponse> =
        ApiResponse.ok(PermissionResourceResponse.of(handlers.delete(code)))
}

/** 权限资源创建/更新请求。更新路径携带节点标识，因此请求体不重复传 code。 */
data class PermissionResourceUpsertRequest(
    val code: String? = null,
    val type: ResourceType? = null,
    val parentCode: String? = null,
    val name: String? = null,
    val icon: String? = null,
    val route: String? = null,
    val component: String? = null,
    val visible: Boolean = true,
    val sort: Int = 0,
    val permissionCode: String? = null,
    val tier: PermissionTier = PermissionTier.TENANT,
) {
    fun toNode(code: String = requireNotNull(this.code) { "权限资源节点标识不能为空" }): ResourceNode =
        ResourceNode(
            code = code,
            type = requireNotNull(type) { "权限资源类型不能为空" },
            parentCode = parentCode,
            name = requireNotNull(name) { "权限资源名称不能为空" },
            icon = icon,
            route = route,
            component = component,
            visible = visible,
            sort = sort,
            permissionCode = permissionCode,
            tier = tier,
        )
}

/** 权限资源响应：资源树字段 + 维护来源与时间。 */
data class PermissionResourceResponse(
    val source: ResourceSource,
    val registeredAt: Instant,
    val resource: ResourceNode,
) {
    companion object {
        fun of(resource: PermissionResource): PermissionResourceResponse = PermissionResourceResponse(
            source = resource.source,
            registeredAt = resource.registeredAt,
            resource = resource.node,
        )
    }
}
