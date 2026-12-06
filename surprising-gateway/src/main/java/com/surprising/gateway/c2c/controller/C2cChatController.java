package com.surprising.gateway.c2c.controller;

import static com.surprising.gateway.c2c.controller.C2cControllers.*;

import com.surprising.gateway.c2c.model.*;
import com.surprising.gateway.c2c.model.C2cModels.*;
import com.surprising.gateway.c2c.service.*;
import com.surprising.gateway.c2c.utils.C2cChatCursors;
import com.surprising.trading.api.utils.Guards;
import java.io.IOException;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1/c2c")
@ConditionalOnProperty(name = "surprising.c2c.enabled", havingValue = "true")
public class C2cChatController {
    public record Start(UUID orderId, Long targetUserId) {}

    public record Send(UUID requestId, String text, UUID attachmentId) {}

    public record Read(String messageId, String eventId) {}

    public record Upload(
            String purpose,
            UUID orderId,
            UUID conversationId,
            String name,
            String contentType,
            int byteCount,
            String sha256) {}

    private final C2cAccessService access;
    private final C2cConversationService conversations;
    private final C2cMessageService messages;
    private final C2cAttachmentService attachments;

    public C2cChatController(
            C2cAccessService access,
            C2cConversationService conversations,
            C2cMessageService messages,
            C2cAttachmentService attachments) {
        this.access = access;
        this.conversations = conversations;
        this.messages = messages;
        this.attachments = attachments;
    }

    @PostMapping("/conversations")
    public Map<String, Object> start(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestBody Start req) {
        var user = access.user(auth);
        require(
                (req.orderId() == null) != (req.targetUserId() == null)
                        && (req.targetUserId() == null || req.targetUserId() > 0),
                "请选择订单或咨询对象");
        return conversations.start(user.userId(), req.orderId(), req.targetUserId());
    }

    @GetMapping("/conversations")
    public Map<String, Object> list(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @RequestParam(defaultValue = "") String search,
            @RequestParam(defaultValue = "30") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        var user = access.user(auth);
        requirePage(limit, offset, 50, "会话查询条件无效");
        require(search != null && search.length() <= 80, "会话查询条件无效");
        return conversations.list(user.userId(), search, limit, offset);
    }

    @GetMapping("/conversations/{id}/messages")
    public C2cChatViews.Page page(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable UUID id,
            @RequestParam(defaultValue = "0") String after,
            @RequestParam(required = false) String before,
            @RequestParam(defaultValue = "0") String afterEvent,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "false") boolean latest) {
        var user = access.user(auth);
        var c = parseChatCursor(after, before, afterEvent, limit, latest);
        return latest
                ? messages.latest(user.userId(), id, limit)
                : messages.page(user.userId(), id, c.after(), c.before(), c.afterEvent(), limit);
    }

    @PostMapping("/conversations/{id}/messages")
    public C2cChatViews.Message send(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable UUID id,
            @RequestBody Send req) {
        var user = access.user(auth);
        String text = messageText(req.text());
        requireMessage(req.requestId(), text, req.attachmentId());
        return messages.send(user.userId(), id, req.requestId(), text, req.attachmentId());
    }

    @GetMapping("/conversations/{id}/requests/{request}")
    public Map<String, Object> receipt(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable UUID id,
            @PathVariable UUID request) {
        return messages.receipt(access.user(auth).userId(), id, request);
    }

    @PostMapping("/conversations/{id}/read")
    public Map<String, Object> read(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable UUID id,
            @RequestBody Read req) {
        return messages.markRead(
                access.user(auth).userId(),
                id,
                C2cChatCursors.parse(req.messageId()),
                C2cChatCursors.parse(req.eventId()));
    }

    @PostMapping(value = "/attachments/{id}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> upload(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable UUID id,
            @RequestParam String purpose,
            @RequestParam(required = false) UUID orderId,
            @RequestParam(required = false) UUID conversationId,
            @RequestParam MultipartFile file)
            throws IOException {
        var user = access.user(auth);
        require(file.getSize() <= 10485760, "请选择 10MB 以内的文件");
        byte[] bytes = file.getBytes();
        String name = fileName(file.getOriginalFilename());
        uploadMetadata(id, purpose, orderId, conversationId, file.getContentType(), bytes.length);
        return attachments.upload(
                user.userId(),
                id,
                purpose,
                orderId,
                conversationId,
                name,
                file.getContentType(),
                bytes);
    }

    @GetMapping("/attachments/{id}")
    public Map<String, Object> attachment(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable UUID id) {
        return attachments.own(access.user(auth).userId(), id);
    }

    @PostMapping("/attachments/{id}/presigned-put")
    public Map<String, Object> presign(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable UUID id,
            @RequestBody Upload req) {
        var user = access.user(auth);
        String name = fileName(req.name());
        uploadMetadata(
                id,
                req.purpose(),
                req.orderId(),
                req.conversationId(),
                req.contentType(),
                req.byteCount());
        require(req.sha256() != null && req.sha256().matches("[a-f0-9]{64}"), "文件内容摘要无效");
        return attachments.presign(
                user.userId(),
                id,
                req.purpose(),
                req.orderId(),
                req.conversationId(),
                name,
                req.contentType(),
                req.byteCount(),
                req.sha256());
    }

    @PostMapping("/attachments/{id}/confirm")
    public Map<String, Object> confirm(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable UUID id) {
        return attachments.confirm(access.user(auth).userId(), id);
    }

    @GetMapping("/attachments/{id}/content")
    public ResponseEntity<byte[]> content(
            @RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable UUID id,
            @RequestParam(required = false) UUID orderId) {
        return file(attachments.download(access.user(auth).userId(), id, orderId));
    }

    public static String messageText(String raw) {
        String text = raw == null ? "" : raw.replace("\r\n", "\n").strip();
        require(
                text.length() <= 4000
                        && text.codePoints()
                                .noneMatch(
                                        c -> Character.isISOControl(c) && c != '\n' && c != '\t'),
                "消息内容无效或超过 4000 字");
        return text;
    }

    public static void requireMessage(UUID request, String text, UUID attachment) {
        require(request != null && (!text.isBlank() || attachment != null), "请输入消息或选择附件");
    }

    public static void pageRange(long after, Long before, long event, int limit) {
        require(
                after >= 0
                        && event >= 0
                        && (before == null || (before >= 1 && after == 0))
                        && limit >= 1
                        && limit <= 50,
                "消息查询条件无效");
    }

    private static String fileName(String name) {
        require(
                Guards.hasText(name)
                        && name.length() <= 160
                        && name.indexOf('/') < 0
                        && name.indexOf('\\') < 0
                        && name.codePoints().noneMatch(Character::isISOControl),
                "文件名无效");
        return name.trim();
    }

    private static void uploadMetadata(
            UUID id, String purpose, UUID order, UUID conversation, String mime, int bytes) {
        require(
                id != null
                        && purpose != null
                        && Set.of("PAYMENT_QR", "PROOF", "MESSAGE").contains(purpose)
                        && mime != null
                        && Set.of("image/jpeg", "image/png", "application/pdf").contains(mime)
                        && !("PAYMENT_QR".equals(purpose) && "application/pdf".equals(mime))
                        && bytes >= 8
                        && bytes <= 10485760,
                "文件格式、大小或用途无效");
        require(
                !"PAYMENT_QR".equals(purpose) || (order == null && conversation == null),
                "收款码不能绑定其他用途");
        require(!"PROOF".equals(purpose) || (order != null && conversation == null), "付款凭证必须绑定订单");
        require(!"MESSAGE".equals(purpose) || conversation != null, "消息附件必须绑定会话");
    }

    public static ResponseEntity<byte[]> file(C2cAttachmentContent content) {
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "sandbox; default-src 'none'")
                .header(
                        "Content-Disposition",
                        (content.mime().startsWith("image/") ? "inline" : "attachment")
                                + "; filename=\""
                                + content.filename()
                                + "\"")
                .contentType(MediaType.parseMediaType(content.mime()))
                .body(content.bytes());
    }
}
