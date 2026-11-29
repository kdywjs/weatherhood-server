with snapshot as (
    select transaction_timestamp() as window_end, recorded.available_since as retry_since,
           monitored.available_since as observation_since
    from weather_metrics_epoch recorded cross join weather_metrics_epoch monitored
    where recorded.version = 9 and monitored.version = 11
), windows as materialized (
    select period, window_end - duration as window_start, window_end, retry_since, observation_since,
           weather_metrics_missing_minutes(greatest(window_end - duration, observation_since), window_end)
               as missing_intervals,
           exists (select 1 from weather_metrics_loss where stream = 'supply'
                   and last_at >= window_end - duration and first_at < window_end) as recorded_loss
    from snapshot
    cross join (values ('24h', interval '24 hours'), ('7d', interval '168 hours')) as periods(period, duration)
), products(provider, source) as (
    values ('kma', 'OBSERVATION'), ('kma', 'ULTRA'), ('kma', 'SHORT'),
           ('kma', 'MID_LAND'), ('kma', 'MID_TEMP'), ('air', 'AIR'), ('kasi', 'SUN')
), dimensions as (
    select provider, source from products
    union all
    select distinct provider, 'ALL' as source from products
), earliest as (
    select provider, coalesce(source, 'ALL') as source, min(first_attempt) as first_attempt
    from weather_metrics_legacy_collection
    group by grouping sets ((provider, source), (provider))
), attempts as (
    select w.period, a.provider, a.source,
           case when a.finished_at < w.window_end then a.outcome end as outcome,
           a.failure_reason, a.retry_of_attempt_id is not null and a.started_at >= w.retry_since as automatic_retry,
           a.outcome_policy is not distinct from 11 as current_policy
    from windows w
    join weather_collection_attempt a on a.started_at >= w.window_start and a.started_at < w.window_end
), totals as (
    select period, provider, coalesce(source, 'ALL') as source,
           count(*) as calls,
           count(outcome) as completed,
           count(*) filter (where outcome = 'PARTIAL') as partial,
           count(*) filter (where outcome = 'FAILURE') as failures,
           count(*) filter (where outcome = 'FAILURE' and failure_reason = 'TIMEOUT') as timeouts,
           count(*) filter (where automatic_retry) as retry_calls,
           count(outcome) filter (where automatic_retry) as retry_completed,
           count(outcome) filter (where automatic_retry and current_policy) as retry_rate_denominator,
           count(*) filter (where automatic_retry and current_policy and outcome = 'SUCCESS') as retry_successes,
           count(*) filter (where automatic_retry and not current_policy and outcome = 'SUCCESS')
               as legacy_retry_successes
    from attempts
    group by grouping sets ((period, provider, source), (period, provider))
), report as (
    select w.*, d.provider, d.source,
           least(e.first_attempt, w.retry_since) as collection_since,
           coalesce(t.calls, 0) as calls, coalesce(t.completed, 0) as completed,
           coalesce(t.partial, 0) as partial, coalesce(t.failures, 0) as failures,
           coalesce(t.timeouts, 0) as timeouts, coalesce(t.retry_calls, 0) as retry_calls,
           coalesce(t.retry_completed, 0) as retry_completed,
           coalesce(t.retry_rate_denominator, 0) as retry_rate_denominator,
           coalesce(t.retry_successes, 0) as retry_successes,
           coalesce(t.legacy_retry_successes, 0) as legacy_retry_successes
    from windows w cross join dimensions d
    left join earliest e on e.provider = d.provider and e.source = d.source
    left join totals t on t.period = w.period and t.provider = d.provider and t.source = d.source
)
select period, window_start, window_end, provider, source,
       collection_since, observation_since,
       case when collection_since >= window_end then 'UNAVAILABLE'
            when missing_intervals > 0 or recorded_loss then 'GAPPED'
            when observation_since > window_start then 'PARTIAL' else 'FULL' end as collection_coverage,
       missing_intervals, recorded_loss,
       calls, completed, partial, calls - completed as unfinished, failures, timeouts,
       round(100.0 * failures / nullif(completed, 0), 2) as failure_pct,
       round(100.0 * timeouts / nullif(completed, 0), 2) as timeout_pct,
       retry_since,
       case when retry_since >= window_end then 'UNAVAILABLE'
            when missing_intervals > 0 or recorded_loss then 'GAPPED'
            when observation_since > window_start then 'PARTIAL' else 'FULL' end as retry_coverage,
       retry_calls, retry_completed, retry_rate_denominator, retry_successes,
       round(100.0 * retry_successes / nullif(retry_rate_denominator, 0), 2) as retry_success_pct,
       retry_completed - retry_rate_denominator as legacy_retry_completed, legacy_retry_successes
from report
order by window_start desc, provider, source;
