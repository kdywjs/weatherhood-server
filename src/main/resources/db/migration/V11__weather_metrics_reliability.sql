alter table weather_collection_attempt add column outcome_policy smallint;

create table weather_metrics_legacy_collection (
    provider text not null,
    source text not null,
    first_attempt timestamptz not null,
    primary key (provider, source)
);

insert into weather_metrics_legacy_collection(provider, source, first_attempt)
select provider, source, min(started_at)
from weather_collection_attempt
where started_at < (select available_since from weather_metrics_epoch where version = 9)
group by provider, source;

alter table weather_api_response_count
    add column baseline_requests bigint not null default 0;

with epoch as (
    select available_since, (available_since at time zone 'Asia/Seoul')::date as day
    from weather_metrics_epoch where version = 9
), first_day_events as (
    select endpoint, status, count(*) as requests
    from weather_api_response_event cross join epoch
    where response_at >= available_since
        and response_at < date_trunc('day', available_since, 'Asia/Seoul') + interval '24 hours'
    group by endpoint, status
)
update weather_api_response_count r set baseline_requests = greatest(0, r.requests - coalesce((
    select e.requests from first_day_events e where e.endpoint = r.endpoint and e.status = r.status
), 0))
from epoch
where r.day = epoch.day;

update weather_api_response_count
set baseline_requests = requests
where day < (select (available_since at time zone 'Asia/Seoul')::date
             from weather_metrics_epoch where version = 9);

create table weather_metrics_minute (
    minute_at timestamptz primary key,
    seen_at timestamptz not null
);

create table weather_metrics_loss (
    stream text not null check (stream in ('supply', 'http')),
    first_at timestamptz not null,
    last_at timestamptz not null check (last_at >= first_at)
);
create index weather_metrics_loss_end on weather_metrics_loss(stream, last_at);

create function weather_metrics_missing_minutes(window_start timestamptz, window_end timestamptz)
returns bigint language sql stable as $$
    with bounds as (
        select date_trunc('minute', window_start, 'UTC')
                   + case when window_start = date_trunc('minute', window_start, 'UTC')
                          then interval '0 minutes' else interval '1 minute' end as first_minute,
               date_trunc('minute', window_end, 'UTC') as last_minute,
               greatest(window_start, window_end - interval '45 seconds') as freshness_cutoff
    )
    select greatest(0, extract(epoch from (last_minute - first_minute))::bigint / 60
                       - count(*) filter (where m.minute_at >= b.first_minute and m.minute_at < b.last_minute))
           + case when count(*) filter (where m.seen_at >= b.freshness_cutoff) = 0 then 1 else 0 end
    from bounds b
    left join weather_metrics_minute m
        on m.minute_at between least(b.first_minute, date_trunc('minute', b.freshness_cutoff, 'UTC'))
                           and b.last_minute
        and m.seen_at < window_end
    group by b.first_minute, b.last_minute
$$;

insert into weather_metrics_epoch(version) values (11);
