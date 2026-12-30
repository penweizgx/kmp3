package com.kmpc.identityaccess.application

import com.kmpc.contracts.response.ErrorCode
import com.kmpc.identityaccess.domain.role.ResourceSource

/** 权限资源应用层异常族。 */
sealed class PermissionResourceException(
    errorCode: ErrorCode,
    message: String = errorCode.msg,
    messageKey: String? = null,
    messageArgs: Array<out Any> = emptyArray(),
) : IdentityAccessException(errorCode, message, messageKey = messageKey, messageArgs = messageArgs)

/** 按树节点标识未找到有效权限资源。 */
class PermissionResourceNotFoundException(val code: String) :
    PermissionResourceException(
        ErrorCode.PERMISSION_RESOURCE_NOT_FOUND,
        "权限资源不存在：$code",
        messageKey = "error.permission_resource_not_found.detail",
        messageArgs = arrayOf(code),
    )

/** 树节点标识已存在（含已退役行，避免同键复活造成歧义）。 */
class PermissionResourceCodeAlreadyExistsException(val code: String) :
    PermissionResourceException(
        ErrorCode.PERMISSION_RESOURCE_CODE_ALREADY_EXISTS,
        "权限资源节点标识已存在：$code",
        messageKey = "error.permission_resource_code_already_exists.detail",
        messageArgs = arrayOf(code),
    )

/** 代码目录资源受启动登记器保护，不得由后台 CRUD 修改或删除。 */
class ProtectedPermissionResourceException(val source: ResourceSource) :
    PermissionResourceException(
        ErrorCode.PROTECTED_PERMISSION_RESOURCE,
        "代码目录资源不允许后台修改或删除",
        messageKey = ErrorCode.PROTECTED_PERMISSION_RESOURCE.messageKey,
    )

/** 权限资源仍有活动子节点；必须先删除叶子节点，避免留下父节点缺失的孤儿子树。 */
class PermissionResourceHasChildrenException(val code: String) :
    PermissionResourceException(
        ErrorCode.PERMISSION_RESOURCE_HAS_CHILDREN,
        "权限资源存在子节点，不能直接删除：$code",
        messageKey = "error.permission_resource_has_children.detail",
        messageArgs = arrayOf(code),
    )
