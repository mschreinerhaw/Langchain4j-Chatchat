package com.chatchat.chat.interaction.service;

/** Prevents a new model request from disclosing retained resource-backed conversation content. */
public interface DirectConversationHistoryPolicy {
    boolean hasResourceHistory(String tenant, String user, String conversation);
}
