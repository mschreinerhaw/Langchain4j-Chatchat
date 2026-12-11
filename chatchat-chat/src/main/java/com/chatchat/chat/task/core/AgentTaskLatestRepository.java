package com.chatchat.chat.task.core;

import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Page;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Lock;
import jakarta.persistence.LockModeType;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface AgentTaskLatestRepository extends JpaRepository<AgentTaskLatestEntity, String> {
    @Query("""
        select t from AgentTaskLatestEntity t where t.tenantId = :tenant
        and t.userId in :owners and (:session = '' or t.sessionId = :session)
        and (:status = '' or upper(t.status) = upper(:status))
        and (:keyword = '' or lower(t.question) like lower(concat('%', :keyword, '%'))
            or lower(t.taskId) like lower(concat('%', :keyword, '%')))
        order by t.createTime desc
        """)
    Page<AgentTaskLatestEntity> searchOwned(@Param("tenant") String tenant, @Param("owners") java.util.Set<String> owners,
        @Param("session") String session, @Param("keyword") String keyword, @Param("status") String status, Pageable pageable);

    @Query("""
        select t from AgentTaskLatestEntity t
        where t.tenantId = :tenant and t.userId in :owners
          and t.canonicalState in :states
        order by t.updateTime desc, t.taskId desc
        """)
    List<AgentTaskLatestEntity> findActiveOwned(@Param("tenant") String tenant, @Param("owners") java.util.Set<String> owners,
        @Param("states") List<String> states, Pageable pageable);

    Optional<AgentTaskLatestEntity> findByTenantIdAndIdempotencyKey(String tenantId, String idempotencyKey);

    Optional<AgentTaskLatestEntity> findByExecutionAttemptId(String executionAttemptId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from AgentTaskLatestEntity t where t.taskId = :taskId")
    Optional<AgentTaskLatestEntity> findByTaskIdForUpdate(@Param("taskId") String taskId);

    @Query("""
        select t from AgentTaskLatestEntity t
        where t.status in ('PENDING', 'RETRY_WAIT')
          and (t.availableAt is null or t.availableAt <= :now)
          and (t.claimToken is null or t.leaseExpiresAt < :now)
          and (t.requiredWorkerVersion is null or t.requiredWorkerVersion = '' or t.requiredWorkerVersion = :workerVersion)
        order by t.priority desc, t.createTime asc
        """)
    List<AgentTaskLatestEntity> findDispatchCandidates(
        @Param("now") Instant now,
        @Param("workerVersion") String workerVersion,
        Pageable pageable);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("""
        update AgentTaskLatestEntity t
        set t.status = 'CLAIMED', t.claimWorkerId = :workerId, t.claimToken = :claimToken,
            t.heartbeatAt = :now, t.leaseExpiresAt = :leaseExpiresAt,
            t.analysisStartedAt = coalesce(t.analysisStartedAt, :now),
            t.analysisDeadlineAt = coalesce(t.analysisDeadlineAt, :analysisDeadlineAt),
            t.attemptCount = coalesce(t.attemptCount, 0) + 1, t.updateTime = :now,
            t.revision = t.revision + 1
        where t.taskId = :taskId
          and t.status in ('PENDING', 'RETRY_WAIT')
          and (t.availableAt is null or t.availableAt <= :now)
          and (t.claimToken is null or t.leaseExpiresAt < :now)
        """)
    int claimTask(@Param("taskId") String taskId,
                  @Param("workerId") String workerId,
                  @Param("claimToken") String claimToken,
                  @Param("now") Instant now,
                  @Param("leaseExpiresAt") Instant leaseExpiresAt,
                  @Param("analysisDeadlineAt") Instant analysisDeadlineAt);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("""
        update AgentTaskLatestEntity t
        set t.heartbeatAt = :now, t.leaseExpiresAt = :leaseExpiresAt, t.updateTime = :now,
            t.revision = t.revision + 1
        where t.taskId = :taskId and t.claimToken = :claimToken
          and t.status in ('CLAIMED', 'RUNNING', 'WAIT_MODEL', 'WAIT_TOOL')
        """)
    int heartbeatClaim(@Param("taskId") String taskId,
                       @Param("claimToken") String claimToken,
                       @Param("now") Instant now,
                       @Param("leaseExpiresAt") Instant leaseExpiresAt);

    @Modifying
    @Transactional
    @Query("""
        update AgentTaskLatestEntity t
        set t.status = 'RUNNING', t.canonicalState = 'EXECUTING',
            t.updateTime = :now, t.revision = t.revision + 1
        where t.taskId = :taskId and t.executionAttemptId = :attemptId and t.status = 'WAIT_MODEL'
        """)
    int markRuntimeExecuting(@Param("taskId") String taskId, @Param("attemptId") String attemptId,
                             @Param("now") Instant now);

    @Query("""
        select count(t) from AgentTaskLatestEntity t
        where t.tenantId = :tenantId
          and t.claimToken is not null
          and t.leaseExpiresAt is not null
          and t.leaseExpiresAt >= :now
        """)
    long countValidClaims(@Param("tenantId") String tenantId, @Param("now") Instant now);

    @Query("""
        select t from AgentTaskLatestEntity t
        where t.leaseExpiresAt < :now
          and t.claimToken is not null
        order by t.leaseExpiresAt asc
        """)
    List<AgentTaskLatestEntity> findExpiredClaims(@Param("now") Instant now, Pageable pageable);

    @Query("""
        select t from AgentTaskLatestEntity t
        where t.status in ('CLAIMED', 'RUNNING', 'WAIT_MODEL', 'WAIT_TOOL')
          and t.claimToken is null
        order by t.updateTime asc
        """)
    List<AgentTaskLatestEntity> findOrphanedActiveTasks(Pageable pageable);

    /**
     * Finds the all by order by create time desc.
     *
     * @param pageable the pageable value
     * @return the matching all by order by create time desc
     */
    List<AgentTaskLatestEntity> findAllByOrderByCreateTimeDesc(Pageable pageable);

    /**
     * Finds the by tenant id order by create time desc.
     *
     * @param tenantId the tenant id value
     * @param pageable the pageable value
     * @return the matching by tenant id order by create time desc
     */
    List<AgentTaskLatestEntity> findByTenantIdOrderByCreateTimeDesc(String tenantId, Pageable pageable);

    /**
     * Finds the by tenant id and session id order by create time desc.
     *
     * @param tenantId the tenant id value
     * @param sessionId the session id value
     * @param pageable the pageable value
     * @return the matching by tenant id and session id order by create time desc
     */
    List<AgentTaskLatestEntity> findByTenantIdAndSessionIdOrderByCreateTimeDesc(String tenantId, String sessionId, Pageable pageable);

    @Query("""
        select t from AgentTaskLatestEntity t
        where t.tenantId = :tenantId
          and (:status = '' or upper(t.status) = upper(:status))
          and (:keyword = ''
            or lower(t.taskId) like lower(concat('%', :keyword, '%'))
            or lower(coalesce(t.question, '')) like lower(concat('%', :keyword, '%'))
            or lower(coalesce(t.agentId, '')) like lower(concat('%', :keyword, '%'))
            or lower(coalesce(t.sessionId, '')) like lower(concat('%', :keyword, '%')))
        order by t.createTime desc
        """)
    Page<AgentTaskLatestEntity> searchPage(
        @Param("tenantId") String tenantId,
        @Param("keyword") String keyword,
        @Param("status") String status,
        Pageable pageable
    );

    /**
     * Finds low-score tasks with explicit user feedback.
     *
     * @param tenantId the tenant id value
     * @param pageable the pageable value
     * @return the matching low-score feedback tasks
     */
    @Query("""
        select t from AgentTaskLatestEntity t
        where t.tenantId = :tenantId
          and t.feedbackTime is not null
          and (t.feedbackUseful = false or t.feedbackAdopted = false or t.feedbackResolved = false)
        order by t.feedbackTime desc
        """)
    List<AgentTaskLatestEntity> findLowScoreFeedbackTasks(@Param("tenantId") String tenantId, Pageable pageable);

    /**
     * Finds the by status in order by create time asc.
     *
     * @param statuses the statuses value
     * @return the matching by status in order by create time asc
     */
    List<AgentTaskLatestEntity> findByStatusInOrderByCreateTimeAsc(List<String> statuses);

    /**
     * Finds the by tenant id and status in order by create time asc.
     *
     * @param tenantId the tenant id value
     * @param statuses the statuses value
     * @return the matching by tenant id and status in order by create time asc
     */
    List<AgentTaskLatestEntity> findByTenantIdAndStatusInOrderByCreateTimeAsc(String tenantId, List<String> statuses);

    /**
     * Performs the count by status in operation.
     *
     * @param statuses the statuses value
     * @return the operation result
     */
    long countByStatusIn(List<String> statuses);

    /**
     * Performs the count by tenant id and status in operation.
     *
     * @param tenantId the tenant id value
     * @param statuses the statuses value
     * @return the operation result
     */
    long countByTenantIdAndStatusIn(String tenantId, List<String> statuses);

    /**
     * Finds the by update time before and status in.
     *
     * @param updateTime the update time value
     * @param statuses the statuses value
     * @return the matching by update time before and status in
     */
    List<AgentTaskLatestEntity> findByUpdateTimeBeforeAndStatusIn(Instant updateTime, List<String> statuses);

    /**
     * Performs the count all by status operation.
     *
     * @return the operation result
     */
    @Query("select t.status as status, count(t) as total from AgentTaskLatestEntity t group by t.status")
    List<StatusCount> countAllByStatus();

    /**
     * Performs the count by tenant id group by status operation.
     *
     * @param tenantId the tenant id value
     * @return the operation result
     */
    @Query("select t.status as status, count(t) as total from AgentTaskLatestEntity t where t.tenantId = :tenantId group by t.status")
    List<StatusCount> countByTenantIdGroupByStatus(@Param("tenantId") String tenantId);

    /**
     * Summarizes product-discovery feedback for one tenant.
     *
     * @param tenantId the tenant id value
     * @return the operation result
     */
    @Query("""
        select count(t) as totalTasks,
               sum(case when t.status = 'SUCCESS' then 1 else 0 end) as successTasks,
               sum(case when t.status = 'FAILED' then 1 else 0 end) as failedTasks,
               sum(case when t.status = 'CANCELLED' then 1 else 0 end) as cancelledTasks,
               sum(case when t.feedbackTime is not null then 1 else 0 end) as feedbackTasks,
               sum(case when t.feedbackUseful = true then 1 else 0 end) as usefulTasks,
               sum(case when t.feedbackAdopted = true then 1 else 0 end) as adoptedTasks,
               sum(case when t.feedbackResolved = true then 1 else 0 end) as resolvedTasks
        from AgentTaskLatestEntity t
        where t.tenantId = :tenantId
        """)
    DiscoveryAggregate summarizeDiscoveryByTenant(@Param("tenantId") String tenantId);

    /**
     * Summarizes product-discovery feedback grouped by Agent.
     *
     * @param tenantId the tenant id value
     * @param pageable the pageable value
     * @return the grouped Agent metrics
     */
    @Query("""
        select coalesce(t.agentId, 'default-agent') as agentId,
               count(t) as totalTasks,
               sum(case when t.status = 'SUCCESS' then 1 else 0 end) as successTasks,
               sum(case when t.status = 'FAILED' then 1 else 0 end) as failedTasks,
               sum(case when t.feedbackTime is not null then 1 else 0 end) as feedbackTasks,
               sum(case when t.feedbackUseful = true then 1 else 0 end) as usefulTasks,
               sum(case when t.feedbackAdopted = true then 1 else 0 end) as adoptedTasks,
               sum(case when t.feedbackResolved = true then 1 else 0 end) as resolvedTasks
        from AgentTaskLatestEntity t
        where t.tenantId = :tenantId
        group by coalesce(t.agentId, 'default-agent')
        order by count(t) desc
        """)
    List<AgentDiscoveryAggregate> summarizeDiscoveryByAgent(@Param("tenantId") String tenantId, Pageable pageable);

    /**
     * Counts feedback reason categories for one tenant.
     *
     * @param tenantId the tenant id value
     * @return the reason category counts
     */
    @Query("""
        select t.feedbackReasonCategory as reasonCategory, count(t) as total
        from AgentTaskLatestEntity t
        where t.tenantId = :tenantId
          and t.feedbackReasonCategory is not null
        group by t.feedbackReasonCategory
        order by count(t) desc
        """)
    List<ReasonCategoryCount> countFeedbackReasonsByTenant(@Param("tenantId") String tenantId);

    /**
     * Performs the count distinct tenants operation.
     *
     * @return the operation result
     */
    @Query("select count(distinct t.tenantId) from AgentTaskLatestEntity t")
    long countDistinctTenants();

    /**
     * Performs the count top tenants operation.
     *
     * @param pageable the pageable value
     * @return the operation result
     */
    @Query("select t.tenantId as tenantId, count(t) as total from AgentTaskLatestEntity t group by t.tenantId order by count(t) desc")
    List<TenantCount> countTopTenants(Pageable pageable);

    interface StatusCount {

        /**
         * Returns the status.
         *
         * @return the status
         */
        String getStatus();

        /**
         * Returns the total.
         *
         * @return the total
         */
        long getTotal();
    }

    interface TenantCount {

        /**
         * Returns the tenant id.
         *
         * @return the tenant id
         */
        String getTenantId();

        /**
         * Returns the total.
         *
         * @return the total
         */
        long getTotal();
    }

    interface DiscoveryAggregate {

        Long getTotalTasks();

        Long getSuccessTasks();

        Long getFailedTasks();

        Long getCancelledTasks();

        Long getFeedbackTasks();

        Long getUsefulTasks();

        Long getAdoptedTasks();

        Long getResolvedTasks();
    }

    interface AgentDiscoveryAggregate {

        String getAgentId();

        Long getTotalTasks();

        Long getSuccessTasks();

        Long getFailedTasks();

        Long getFeedbackTasks();

        Long getUsefulTasks();

        Long getAdoptedTasks();

        Long getResolvedTasks();
    }

    interface ReasonCategoryCount {

        String getReasonCategory();

        long getTotal();
    }
}
