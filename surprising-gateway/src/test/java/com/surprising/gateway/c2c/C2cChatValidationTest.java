package com.surprising.gateway.c2c;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.surprising.gateway.c2c.controller.C2cChatController;
import com.surprising.gateway.c2c.service.C2cAccessService;
import com.surprising.gateway.c2c.service.C2cAttachmentService;
import com.surprising.gateway.c2c.service.C2cConversationService;
import com.surprising.gateway.c2c.service.C2cMessageService;
import java.util.UUID;
import org.junit.jupiter.api.*;

class C2cChatValidationTest {
    private C2cConversationService conversations;
    private C2cMessageService messages;
    private C2cAttachmentService attachments;
    private C2cChatController controller;

    @BeforeEach
    void setup() {
        conversations = mock(C2cConversationService.class);
        messages = mock(C2cMessageService.class);
        attachments = mock(C2cAttachmentService.class);
        var access = mock(C2cAccessService.class);
        when(access.user(any())).thenReturn(C2cHttpFixture.principal(12));
        controller = new C2cChatController(access, conversations, messages, attachments);
    }

    @Test
    void invalidConversationAndPaginationInputsNeverReachTheService() {
        assertThatThrownBy(() ->
                        controller.start("Bearer qa", new C2cChatController.Start(null, null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () -> controller.start("Bearer qa", new C2cChatController.Start(null, 0L)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> controller.list("Bearer qa", "", 51, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() ->
                        controller.page("Bearer qa", UUID.randomUUID(), "1", "2", "0", 20, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() ->
                        controller.page("Bearer qa", UUID.randomUUID(), "1", null, "0", 20, true))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(conversations, messages, attachments);
    }

    @Test
    void invalidMessageAndCursorFormatsAreRejectedAtTheController() {
        UUID id = UUID.randomUUID();
        assertThatThrownBy(() ->
                        controller.send(
                                "Bearer qa", id, new C2cChatController.Send(null, "text", null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() ->
                        controller.send(
                                "Bearer qa",
                                id,
                                new C2cChatController.Send(
                                        UUID.randomUUID(), "bad\u0001text", null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() ->
                        controller.send(
                                "Bearer qa",
                                id,
                                new C2cChatController.Send(UUID.randomUUID(), "  ", null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() ->
                        controller.read("Bearer qa", id, new C2cChatController.Read("1e3", "0")))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(conversations, messages, attachments);
    }

    @Test
    void uploadIdentityFileNamePurposeAndHashAreValidatedBeforeStorageAccess() {
        UUID id = UUID.randomUUID();
        for (var request :
                new C2cChatController.Upload[] {
                    new C2cChatController.Upload(
                            "PAYMENT_QR",
                            null,
                            null,
                            "../bad.png",
                            "image/png",
                            10,
                            "a".repeat(64)),
                    new C2cChatController.Upload(
                            "PAYMENT_QR",
                            null,
                            null,
                            "ok.pdf",
                            "application/pdf",
                            10,
                            "a".repeat(64)),
                    new C2cChatController.Upload(
                            "MESSAGE", null, null, "ok.png", "image/png", 10, "a".repeat(64)),
                    new C2cChatController.Upload(
                            "PAYMENT_QR", null, null, "ok.png", "image/png", 10, "INVALID")
                })
            assertThatThrownBy(() -> controller.presign("Bearer qa", id, request))
                    .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(conversations, messages, attachments);
    }
}
