-- Read-only inventory for test fixtures. Name suffixes classify historical shapes only.
-- Exports no user text, identifiers, tool names, parameters or results.
BEGIN READ ONLY;
WITH history AS (
  SELECT task_id, request_payload_json::jsonb #> '{request,toolInput,__taskWorkflowDefinition,steps}' AS steps
  FROM agent_task_latest WHERE create_time >= now() - interval '30 days'
), nodes AS (
  SELECT task_id, entry->>'tool' AS tool, entry->'dependsOn' AS deps,
         coalesce(entry->>'required','true')='false' AS optional,
         row_number() OVER (PARTITION BY task_id ORDER BY (entry->>'step')::integer, ord) AS pos
  FROM history CROSS JOIN LATERAL jsonb_array_elements(
    CASE WHEN jsonb_typeof(steps)='array' THEN steps ELSE '[]'::jsonb END
  ) WITH ORDINALITY AS step(entry,ord)
), roles AS (
  SELECT *, CASE WHEN optional THEN 'optional' || coalesce(nullif(count(*) FILTER (WHERE optional)
             OVER (PARTITION BY task_id ORDER BY pos),1)::text,'')
         WHEN tool ~ '_template_query$' THEN 'provider'
         WHEN tool ~ '_execute$' THEN 'executor'
         WHEN tool ~ '_query$' THEN 'directory'
         ELSE 'other' END AS role
  FROM nodes
), shapes AS (
  SELECT task_id, string_agg(role, '+' ORDER BY pos) AS ordered,
         coalesce((SELECT string_agg(dst.pos::text || '>' || coalesce(src.pos::text,'missing'), '+' ORDER BY dst.pos, src.pos)
          FROM nodes dst CROSS JOIN LATERAL jsonb_array_elements_text(
            CASE WHEN jsonb_typeof(dst.deps)='array' THEN dst.deps ELSE '[]'::jsonb END) AS link(name)
          LEFT JOIN nodes src ON src.task_id=dst.task_id AND src.tool=link.name
          WHERE dst.task_id=r.task_id),'-') AS edges
  FROM roles r GROUP BY task_id HAVING bool_or(tool ~ '_template_query$')
)
SELECT count(*) AS occurrences, ordered, edges FROM shapes GROUP BY ordered,edges ORDER BY 1 DESC;
ROLLBACK;
