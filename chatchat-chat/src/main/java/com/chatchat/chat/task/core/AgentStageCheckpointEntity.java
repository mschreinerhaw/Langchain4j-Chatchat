package com.chatchat.chat.task.core;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@Entity
@Table(name = "agent_stage_checkpoint")
class AgentStageCheckpointEntity {
    @Id
    @Column(length = 192)
    private String id;

    @Column(nullable = false, length = 40)
    private String status;

    @Column(length = 250)
    private String resultType;

    @Column(length = org.hibernate.Length.LONG32)
    private String resultJson;

    @Column(length = 1200)
    private String presentation;
}
