package com.emall.mini.auth;

import com.emall.api.ApiException;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

public final class MemberContext {

    public static final String ATTR = "miniMemberId";

    private MemberContext() {
    }

    public static long id() {
        Long id = optional();
        if (id == null) {
            throw new ApiException(401, "请先登录");
        }
        return id;
    }

    public static Long optional() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (attributes == null) {
            return null;
        }
        Object value = attributes.getAttribute(ATTR, RequestAttributes.SCOPE_REQUEST);
        return value instanceof Long id ? id : null;
    }
}
