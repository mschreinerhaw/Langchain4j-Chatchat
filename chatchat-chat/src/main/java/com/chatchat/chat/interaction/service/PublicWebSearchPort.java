package com.chatchat.chat.interaction.service;

import com.chatchat.chat.interaction.model.InteractionContext;
import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.chat.skills.model.SkillDefinition;
import java.util.Map;

/** Executes a public search through the platform's Agent/model/provider policy. */
public interface PublicWebSearchPort {
    Map<String, Object> search(InteractionRequest request, InteractionContext context, SkillDefinition agent,
                               String publicQuery);
}
