-- psql -v tenant_id=... -v user_id=... -v run_id=... -f scripts/measure-task-reuse.sql
-- Only aggregate counters. Never export arguments, file bodies or user text.
WITH views AS (
  SELECT id, task_id, status FROM runtime_coding_task_view
  WHERE tenant_id = :'tenant_id' AND user_id = :'user_id' AND run_id = :'run_id'
), events AS (
  SELECT v.task_id, e.native_type AS kind, e.event_json::jsonb AS j
  FROM views v JOIN runtime_coding_event_view e ON e.view_id = v.id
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
SELECT :'run_id' AS run_id, requests.*, billing.*, tools.*,
  (pending=0 AND unknown_charges=0 AND missing_usage=0 AND responses=settled_requests
    AND responses>0 AND total_tokens IS NOT DISTINCT FROM settled) AS totals_reconciled
FROM requests CROSS JOIN billing CROSS JOIN tools WHERE EXISTS (SELECT 1 FROM views);
