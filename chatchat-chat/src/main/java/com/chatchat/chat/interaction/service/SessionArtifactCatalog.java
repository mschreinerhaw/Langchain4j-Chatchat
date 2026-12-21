package com.chatchat.chat.interaction.service;

import com.chatchat.chat.interaction.model.InteractionContext;
import com.chatchat.chat.interaction.model.InteractionRequest;
import com.chatchat.chat.skills.model.SkillDefinition;
import java.util.List;

public interface SessionArtifactCatalog {
    int MAX_SELECTION = 3;
    record Item(String ref, String name, long bytes, long createdAt, String sha256Prefix, List<String> inputRefs, int deliveryRank) {
        public Item {
            inputRefs = List.copyOf(inputRefs);
        }
        public Item(String ref, String name, long bytes, long createdAt, String sha256Prefix) {
            this(ref, name, bytes, createdAt, sha256Prefix, List.of(), 0);
        }
        public Item(String ref, String name, long bytes, long createdAt) {
            this(ref, name, bytes, createdAt, "");
        }
    }
    List<Item> list(InteractionRequest request, InteractionContext context, SkillDefinition skill);
    List<String> resolve(InteractionRequest request, InteractionContext context, SkillDefinition skill, List<String> refs);
}
