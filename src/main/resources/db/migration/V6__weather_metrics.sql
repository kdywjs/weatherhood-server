create table weather_collection_attempt (
    id bigint generated always as identity primary key,
    provider text not null,
    source text not null,
    location text not null,
    issued timestamptz not null,
    started_at timestamptz not null default clock_timestamp(),
    finished_at timestamptz,
    outcome text check (outcome in ('SUCCESS','PARTIAL','FAILURE')),
    failure_reason text,
    check ((finished_at is null) = (outcome is null))
);
create index weather_attempt_started on weather_collection_attempt(started_at);

create view weather_collection_daily as
select (started_at at time zone 'Asia/Seoul')::date as day, provider, source,
       count(*) as attempts, count(*) filter (where outcome is null) as unfinished,
       count(*) filter (where outcome = 'PARTIAL') as partial,
       count(*) filter (where outcome = 'FAILURE') as failures,
       round(100.0 * count(*) filter (where outcome = 'FAILURE') / nullif(count(outcome),0),2) as failure_pct
from weather_collection_attempt group by 1,2,3;

create table weather_api_response_count (
    day date not null,
    endpoint text not null,
    status integer not null,
    requests bigint not null,
    primary key(day,endpoint,status)
);
create view weather_api_daily as
select day, endpoint, sum(requests) as requests,
       sum(case when status=503 then requests else 0 end) as unavailable,
       round(100.0 * sum(case when status=503 then requests else 0 end) / sum(requests),2) as unavailable_pct
from weather_api_response_count group by day,endpoint;
