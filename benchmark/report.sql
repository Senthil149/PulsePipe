-- Outcome of one benchmark run, read from the database.  psql -v tenant=bench-... -f benchmark/report.sql
\pset footer off
\echo '-- status of this run''s events'
SELECT status, count(*) FROM events WHERE tenant_id = :'tenant' GROUP BY 1 ORDER BY 2 DESC;

\echo '-- processing: drain window and throughput (first ingest -> last delivery)'
SELECT count(*) FILTER (WHERE status = 'PROCESSED')                                   AS processed,
       round(extract(epoch FROM max(processed_at) - min(created_at))::numeric, 2)    AS drain_seconds,
       round((count(*) FILTER (WHERE status = 'PROCESSED')
              / nullif(extract(epoch FROM max(processed_at) - min(created_at)), 0))::numeric, 1) AS processed_per_second
  FROM events WHERE tenant_id = :'tenant';

\echo '-- end-to-end latency of processed events, ms (created -> processed, includes queueing and retry waits)'
SELECT round(percentile_cont(0.5)  WITHIN GROUP (ORDER BY d)::numeric) AS p50,
       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY d)::numeric) AS p95,
       round(percentile_cont(0.99) WITHIN GROUP (ORDER BY d)::numeric) AS p99,
       round(max(d)::numeric) AS max
  FROM (SELECT extract(epoch FROM processed_at - created_at) * 1000 AS d
          FROM events WHERE tenant_id = :'tenant' AND status = 'PROCESSED') x;

\echo '-- attempts'
SELECT a.attempt_type, a.outcome, count(*), round(avg(a.duration_ms)) AS avg_ms
  FROM event_attempts a JOIN events e ON e.id = a.event_id
 WHERE e.tenant_id = :'tenant' GROUP BY 1, 2 ORDER BY 1, 2;

\echo '-- attempts per event'
SELECT attempt_count, count(*) FROM events WHERE tenant_id = :'tenant' GROUP BY 1 ORDER BY 1;
