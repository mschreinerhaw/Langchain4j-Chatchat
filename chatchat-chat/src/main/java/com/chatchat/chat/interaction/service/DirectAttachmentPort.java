package com.chatchat.chat.interaction.service;

import com.chatchat.chat.interaction.model.InteractionRequest;
import java.util.Optional;

/** Authorized bounded text attachments. Other formats stay on the governed file analysis path. */
public interface DirectAttachmentPort {
    record Material(String text, int fileCount, long bytes) {}

    Optional<Material> readText(InteractionRequest request);
}
