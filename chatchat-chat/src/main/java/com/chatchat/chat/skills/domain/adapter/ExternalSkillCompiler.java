package com.chatchat.chat.skills.domain.adapter;

import com.chatchat.common.kernel.KernelDataScope;

/** Compiles untrusted, format-neutral material into the platform-owned runtime contract. */
public interface ExternalSkillCompiler {
    RuntimeSkillIr compile(KernelDataScope scope, AdaptedExternalSkill skill);
}
