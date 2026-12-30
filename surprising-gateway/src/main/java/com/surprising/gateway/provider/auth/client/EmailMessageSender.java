package com.surprising.gateway.provider.auth.client;

public interface EmailMessageSender {
    void send(String recipient, String subject, String text);

    default void sendHtml(String recipient, String subject, String html, String text) {
        send(recipient, subject, text);
    }
}
