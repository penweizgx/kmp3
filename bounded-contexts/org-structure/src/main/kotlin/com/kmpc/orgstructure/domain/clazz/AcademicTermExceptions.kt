package com.kmpc.orgstructure.domain.clazz

import com.kmpc.contracts.response.ErrorCode
import com.kmpc.contracts.response.BizException

/** 学期读写路径统一使用的资源缺失异常。 */
class AcademicTermNotFoundException(termId: Long) :
    BizException(
        ErrorCode.ACADEMIC_TERM_NOT_FOUND,
        "学期不存在：$termId",
        messageKey = "error.academic_term_not_found.detail",
        messageArgs = arrayOf(termId),
    )

