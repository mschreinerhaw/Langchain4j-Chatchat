-- psql -v tenant_id=... -v user_id=... -v run_id=... -f scripts/measure-task-reuse.sql
-- Only aggregate counters. Never export arguments, file bodies or user text.
WITH views AS (
  SELECT id, task_id, status FROM runtime_coding_task_view
  WHERE tenant_id = :'tenant_id' AND user_id = :'user_id' AND run_id = :'run_id'
), events AS (
  SELECT v.task_id, e.sequence, e.native_type AS kind, e.event_json::jsonb AS j
  FROM views v JOIN runtime_coding_event_view e ON e.view_id = v.id
), mounted AS (
  -- A directory hit alone proves nothing. Require an actual snapshot copy of a
  -- different run's sealed artifact with the same owner, byte size and digest.
  SELECT DISTINCT f.task_id, a.id, f.size_bytes
  FROM views v
  JOIN runtime_workspace_file f ON f.task_id=v.task_id AND f.run_id=:'run_id'
  JOIN runtime_workspace_file a ON a.id=split_part(f.source_ref, ':', 2)
    AND a.workspace_id=f.workspace_id AND a.run_id<>f.run_id
    AND a.kind='ARTIFACT' AND a.source_ref LIKE 'coding-node:%'
    AND a.sha256=f.sha256 AND a.size_bytes=f.size_bytes
  WHERE f.kind='DATASET' AND f.source_ref LIKE 'coding-node-input:%'
    AND EXISTS (SELECT 1 FROM runtime_coding_task_view parent
      WHERE parent.tenant_id=:'tenant_id' AND parent.user_id=:'user_id'
        AND parent.run_id=a.run_id AND parent.task_id=a.task_id)
), reuse AS (
  SELECT count(*) AS mounted_prior_files, coalesce(sum(size_bytes),0) AS mounted_prior_bytes,
    (SELECT count(*) FROM events t WHERE t.kind='tool.completed' AND t.j->>'tool'='read'
      AND EXISTS (SELECT 1 FROM events c WHERE c.task_id=t.task_id AND c.sequence<t.sequence
        AND c.kind='model.request.completed' AND c.j->>'executionStage'='COMPACTION'
        AND c.j->>'observedStatus'='SUCCEEDED')) AS reads_after_compaction
  FROM mounted
), requests AS (
  SELECT count(*) AS responses,
    count(*) FILTER (WHERE j->>'observedStatus'='SUCCEEDED') AS successful_responses,
    sum((j#>>'{usage,reasoningTokens}')::bigint) AS reasoning_output_subset,
    count(*) FILTER (WHERE j->>'executionStage' = 'COMPACTION') AS compaction_responses,
    count(*) FILTER (WHERE j->>'executionStage'='COMPACTION' AND j->>'observedStatus'='SUCCEEDED') AS compaction_ok,
    coalesce(sum((j#>>'{usage,totalTokens}')::bigint) FILTER (WHERE j->>'executionStage'='COMPACTION'),0) AS compaction_tokens,
    count(*) FILTER (WHERE j#>>'{usage,totalTokens}' IS NULL) AS missing_usage,
    sum((j#>>'{usage,inputTokens}')::bigint) AS input_tokens,
    sum((j#>>'{usage,outputTokens}')::bigint) AS output_tokens,
    sum((j#>>'{usage,cacheReadTokens}')::bigint) AS cached_input_subset,
    sum((j#>>'{usage,totalTokens}')::bigint) AS total_tokens
  FROM events WHERE kind = 'model.request.completed'
), billing AS (
  SELECT count(*) FILTER (WHERE state='HELD') AS pending,
    count(*) FILTER (WHERE state='UNKNOWN') AS unknown_charges,
    count(*) FILTER (WHERE state='SETTLED') AS settled_requests,
    sum(actual_tokens) FILTER (WHERE state='SETTLED') AS settled
  FROM enterprise_token_charge
  WHERE tenant_id = :'tenant_id' AND user_id = :'user_id' AND run_id = :'run_id'
), tools AS (
  SELECT count(*) FILTER (WHERE kind='tool.failed') AS tool_errors,
    count(*) FILTER (WHERE kind='tool.completed' AND j->>'tool'='runtime_python_execute') AS python_ok,
    count(*) FILTER (WHERE kind='tool.completed' AND j->>'tool'='read') AS reads,
    count(j->>'resultSha256') FILTER (WHERE kind='tool.completed' AND j->>'tool'='read')
      - count(DISTINCT (task_id,j->>'resultSha256')) FILTER (WHERE kind='tool.completed'
        AND j->>'tool'='read' AND j->>'resultSha256' IS NOT NULL) AS repeated_read_results
  FROM events
)
SELECT :'run_id' AS run_id, requests.*, billing.*, tools.*, reuse.*,
  (pending=0 AND unknown_charges=0 AND missing_usage=0 AND responses=settled_requests
    AND responses>0 AND total_tokens IS NOT DISTINCT FROM settled) AS totals_reconciled
FROM requests CROSS JOIN billing CROSS JOIN tools CROSS JOIN reuse WHERE EXISTS (SELECT 1 FROM views);
