package com.kmpc.contracts.security

import com.kmpc.contracts.response.BizException
import com.kmpc.contracts.response.ErrorCode

/** 由 HTTP 准入层绑定一次。未带校区头的历史调用保留原契约。 */
object CampusContext {
    private val current = ThreadLocal<Long>()
    fun currentId(): Long? = current.get()
    fun bind(campusId: Long) {
        require(campusId > 0 && currentId() == null)
        current.set(campusId)
    }
    fun clear() = current.remove()

    fun checkTarget(target: Long?) {
        currentId()?.let { if (it != target) throw BizException(ErrorCode.ACCESS_DENIED) }
    }

    fun filter(requested: Long?): Long? {
        if (requested != null) checkTarget(requested)
        return currentId() ?: requested
    }
}
