package com.chatchat.chat.interaction.service;

import com.chatchat.chat.interaction.model.InteractionContext;
import com.chatchat.chat.interaction.model.InteractionRequest;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/** Runs a text-only turn in the authenticated user's native OpenCode workspace. */
public interface NativeModelTurnPort {
    record Turn(String answer, Map<String, Object> receipt) {}

    Turn run(InteractionRequest request, InteractionContext context, String model,
             List<Map<String, String>> messages, String purpose, Duration timeout, int outputLimit);
}
