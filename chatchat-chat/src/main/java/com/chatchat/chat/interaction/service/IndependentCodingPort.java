package com.chatchat.chat.interaction.service;

import com.chatchat.chat.interaction.model.InteractionContext;
import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.chat.interaction.model.InteractionResponse;
import com.chatchat.chat.skills.model.SkillDefinition;

/** Standalone local execution as requested by the current turn. */
public interface IndependentCodingPort {
    InteractionResponse execute(InteractionRequest request, InteractionContext context, SkillDefinition skill);
}
