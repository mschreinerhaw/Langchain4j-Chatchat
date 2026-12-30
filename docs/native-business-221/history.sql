-- Run with a read-only role against an authorized history copy. No raw question, identity or tool arguments.
BEGIN READ ONLY;
WITH historic AS (
  SELECT left(t.task_id,8) AS sample, r.release_version,
         t.request_payload_json::jsonb->'request'->'toolInput'->'__taskWorkflowDefinition' AS task_plan,
         r.artifact_json::jsonb->'skill'->'workflowConfig' AS published,
         t.analysis_deadline_at - t.analysis_started_at AS time_budget
  FROM agent_task_latest t
  CROSS JOIN LATERAL (
    SELECT release_version,artifact_json FROM agent_release r
    WHERE r.agent_id=t.agent_id AND r.published_at<=t.create_time
    ORDER BY r.published_at DESC,r.release_version DESC LIMIT 1
  ) r
  WHERE t.task_id IN ('58e0202a-2a6e-4871-a0a5-20cfc345ae0d','ab9613d9-72c0-4568-8a69-be8fe9212a04')
)
SELECT sample,release_version,task_plan=published AS exact_match,time_budget,
       task_plan->'enabled' AS enabled, step->'step' AS seq,
       step->'required' AS mandatory, step->'confirmation' AS confirmation,
       jsonb_array_length(coalesce(step->'dependsOn','[]'::jsonb)) AS dependency_count
FROM historic CROSS JOIN LATERAL jsonb_array_elements(task_plan->'steps') step
ORDER BY sample, seq;
ROLLBACK;
