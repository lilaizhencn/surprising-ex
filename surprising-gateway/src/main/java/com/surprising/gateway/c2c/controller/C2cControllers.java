package com.surprising.gateway.c2c.controller;

import com.surprising.gateway.c2c.controller.advice.C2cHttpErrors;
import com.surprising.gateway.c2c.model.C2cModels.C2cAdminRequest;
import com.surprising.gateway.c2c.service.C2cAdminAccessService;
import com.surprising.gateway.c2c.utils.C2cChatCursors;
import com.surprising.trading.api.utils.Guards;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import java.util.function.Function;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

final class C2cControllers {
    record ChatCursor(long after, Long before, long afterEvent) {}

    private C2cControllers() {}

    static void require(boolean condition, String message) {
        Guards.rejectIf(!condition, message);
    }

    static long version(String value, boolean allowZero, String formatMessage) {
        require(value != null && value.matches("0|[1-9][0-9]{0,18}"), formatMessage);
        try {
            long parsed = Long.parseLong(value);
            require(allowZero || parsed != 0, "请提供当前版本");
            return parsed;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("版本超出范围");
        }
    }

    static void requirePage(int limit, int offset, int maxLimit, String message) {
        require(limit >= 1 && limit <= maxLimit && offset >= 0 && offset <= 10000, message);
    }

    static void requireAdminList(
            String status, Long userId, int limit, int offset, List<String> allowed) {
        requirePage(limit, offset, 100, "后台分页参数无效");
        require(status == null || allowed.contains(status), "查询状态无效");
        require(userId == null || userId > 0, "用户编号无效");
    }

    static String requireAdminReason(String value) {
        require(
                value != null && value.trim().length() >= 5 && value.length() <= 1000,
                "请填写至少 5 字、最多 1000 字的管理原因");
        return value.trim();
    }

    static <T extends Enum<T>> T choice(Class<T> type, String value, String message) {
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException | NullPointerException ex) {
            throw new IllegalArgumentException(message);
        }
    }

    static ChatCursor parseChatCursor(
            String after, String before, String afterEvent, int limit, boolean latest) {
        C2cChatController.pageRange(0, null, 0, limit);
        if (latest) {
            require("0".equals(after) && before == null && "0".equals(afterEvent), "最近消息不能混用其他游标");
            return new ChatCursor(0, null, 0);
        }
        long a = C2cChatCursors.parse(after), e = C2cChatCursors.parse(afterEvent);
        Long older = before == null ? null : C2cChatCursors.parse(before);
        C2cChatController.pageRange(a, older, e, limit);
        return new ChatCursor(a, older, e);
    }

    static <T> T audited(
            C2cAdminAccessService access,
            C2cAdminRequestBinding binding,
            String auth,
            HttpServletRequest http,
            byte[] body,
            Function<C2cAdminRequest, T> action) {
        var req = binding.bind(http);
        try {
            return action.apply(req);
        } catch (RuntimeException ex) {
            access.failure(
                    auth,
                    req,
                    body,
                    C2cHttpErrors.status(ex).value(),
                    ex.getClass().getSimpleName());
            throw ex;
        }
    }

    static <T> T readJson(ObjectMapper json, byte[] body, Class<T> type, String nullMessage) {
        try {
            T value = json.readValue(body, type);
            require(value != null, nullMessage);
            return value;
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("后台请求 JSON 格式无效");
        }
    }
}
