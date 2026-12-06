package com.surprising.gateway.c2c.controller;

import static com.surprising.gateway.c2c.controller.C2cControllers.*;

import com.surprising.gateway.c2c.model.C2cChatViews;
import com.surprising.gateway.c2c.service.*;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/v1/admin/c2c/orders/{order}/chat")
@ConditionalOnProperty(name = "surprising.c2c.enabled", havingValue = "true")
public class C2cAdminChatController {
    private final C2cAdminChatService chat;
    private final ObjectMapper json;
    private final C2cAdminRequestBinding requestBinding;

    public C2cAdminChatController(
            C2cAdminAccessService access,
            C2cAdminChatService chat,
            ObjectMapper json,
            C2cAdminRequestBinding requestBinding) {
        this.chat = chat;
        this.json = json;
        this.requestBinding = requestBinding;
    }

    @GetMapping
    public C2cChatViews.Page history(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable UUID order,
            @RequestParam(defaultValue = "0") String after,
            @RequestParam(required = false) String before,
            @RequestParam(defaultValue = "0") String afterEvent,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "false") boolean latest,
            HttpServletRequest request) {
        var c = parseChatCursor(after, before, afterEvent, limit, latest);
        return latest
                ? chat.latest(auth, requestBinding.bind(request), order, limit)
                : chat.history(
                        auth,
                        requestBinding.bind(request),
                        order,
                        c.after(),
                        c.before(),
                        c.afterEvent(),
                        limit);
    }

    @GetMapping("/requests/{messageRequest}")
    public Map<String, Object> receipt(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable UUID order,
            @PathVariable UUID messageRequest,
            HttpServletRequest request) {
        return chat.receipt(auth, requestBinding.bind(request), order, messageRequest);
    }

    @GetMapping("/attachments/{attachment}")
    public ResponseEntity<byte[]> attachment(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable UUID order,
            @PathVariable UUID attachment,
            HttpServletRequest request) {
        return C2cChatController.file(
                chat.attachment(auth, requestBinding.bind(request), order, attachment));
    }

    @PostMapping
    public C2cChatViews.Message reply(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable UUID order,
            @RequestBody C2cChatController.Send body,
            HttpServletRequest request) {
        byte[] original = json.writeValueAsBytes(body);
        require(body.attachmentId() == null, "客服回复暂只支持文字");
        String text = C2cChatController.messageText(body.text());
        C2cChatController.requireMessage(body.requestId(), text, null);
        return chat.reply(
                auth, requestBinding.bind(request), order, body.requestId(), text, original);
    }
}
