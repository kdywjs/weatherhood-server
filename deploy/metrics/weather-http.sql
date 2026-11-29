with snapshot as (
    select transaction_timestamp() as window_end, available_since as http_since
    from weather_metrics_epoch where version = 9
), windows as (
    select period, window_end - duration as window_start, window_end, http_since
    from snapshot
    cross join (values ('24h', interval '24 hours'), ('7d', interval '168 hours')) as periods(period, duration)
), endpoints(endpoint) as (
    values ('/api/v1/weather/today'), ('/api/v1/weather/weekly'), ('/api/v1/weather/timeline')
), totals as (
    select w.period, r.endpoint, count(*) as requests, count(*) filter (where r.status = 503) as unavailable
    from windows w
    join weather_api_response_event r on r.response_at >= greatest(w.window_start, w.http_since)
        and r.response_at < w.window_end
    group by w.period, r.endpoint
)
select w.period, w.window_start, w.window_end, e.endpoint, w.http_since,
       case when w.http_since >= w.window_end then 'UNAVAILABLE'
            when w.http_since > w.window_start then 'PARTIAL' else 'FULL' end as http_coverage,
       coalesce(t.requests, 0) as requests, coalesce(t.unavailable, 0) as unavailable,
       round(100.0 * t.unavailable / nullif(t.requests, 0), 2) as unavailable_pct
from windows w cross join endpoints e
left join totals t on t.period = w.period and t.endpoint = e.endpoint
order by w.window_start desc, e.endpoint;
