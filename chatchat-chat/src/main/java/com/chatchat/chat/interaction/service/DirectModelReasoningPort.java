package com.chatchat.chat.interaction.service;

import java.util.Map;

/** Provider parameters for the published chat model. */
public interface DirectModelReasoningPort {
    Map<String,Object> options(String model, String requested);
}
