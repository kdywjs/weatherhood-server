with snapshot as (
    select transaction_timestamp() as window_end, recorded.available_since as http_since,
           monitored.available_since as observation_since
    from weather_metrics_epoch recorded cross join weather_metrics_epoch monitored
    where recorded.version = 9 and monitored.version = 11
), windows as materialized (
    select period, window_end - duration as window_start, window_end, http_since, observation_since,
           weather_metrics_missing_minutes(greatest(window_end - duration, observation_since), window_end)
               as missing_intervals,
           exists (select 1 from weather_metrics_loss where stream = 'http'
                   and last_at >= window_end - duration and first_at < window_end) as recorded_loss
    from snapshot
    cross join (values ('24h', interval '24 hours'), ('7d', interval '168 hours')) as periods(period, duration)
), endpoints(endpoint) as (
    values ('/api/v1/weather/today'), ('/api/v1/weather/weekly'), ('/api/v1/weather/timeline')
), event_days as (
    select (r.response_at at time zone 'Asia/Seoul')::date as day, r.endpoint, r.status, count(*) as requests
    from weather_api_response_event r
    where r.response_at >= date_trunc('day', (select min(window_start) from windows), 'Asia/Seoul')
        and r.response_at < date_trunc('day', (select max(window_end) from windows) - interval '1 microsecond',
                                      'Asia/Seoul') + interval '24 hours'
    group by 1, 2, 3
), legacy_writes as (
    select w.period, r.endpoint, sum(r.requests - r.baseline_requests - coalesce(d.requests, 0)) as untimed_requests
    from windows w
    join weather_api_response_count r
        on r.day between (w.window_start at time zone 'Asia/Seoul')::date
                     and ((w.window_end - interval '1 microsecond') at time zone 'Asia/Seoul')::date
    left join event_days d on d.day = r.day and d.endpoint = r.endpoint and d.status = r.status
    where r.requests > r.baseline_requests + coalesce(d.requests, 0)
    group by w.period, r.endpoint
), totals as (
    select w.period, r.endpoint, count(*) as requests, count(*) filter (where r.status = 503) as unavailable
    from windows w
    join weather_api_response_event r on r.response_at >= greatest(w.window_start, w.http_since)
        and r.response_at < w.window_end
    group by w.period, r.endpoint
)
select w.period, w.window_start, w.window_end, e.endpoint, w.http_since, w.observation_since,
       case when w.http_since >= w.window_end then 'UNAVAILABLE'
            when w.missing_intervals > 0 or w.recorded_loss or l.untimed_requests > 0 then 'GAPPED'
            when w.observation_since > w.window_start then 'PARTIAL' else 'FULL' end as http_coverage,
       w.missing_intervals, w.recorded_loss, coalesce(l.untimed_requests, 0)::bigint as untimed_requests_on_overlapping_days,
       coalesce(t.requests, 0) as requests, coalesce(t.unavailable, 0) as unavailable,
       round(100.0 * t.unavailable / nullif(t.requests, 0), 2) as unavailable_pct
from windows w cross join endpoints e
left join totals t on t.period = w.period and t.endpoint = e.endpoint
left join legacy_writes l on l.period = w.period and l.endpoint = e.endpoint
order by w.window_start desc, e.endpoint;
