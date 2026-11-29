alter table weather_collection_attempt
    add column retry_of_attempt_id bigint unique references weather_collection_attempt(id);

create table weather_api_response_event (
    response_at timestamptz not null,
    endpoint text not null,
    status integer not null check (status between 100 and 599)
);
create index weather_api_response_event_time on weather_api_response_event(response_at);

create table weather_metrics_epoch (
    version integer primary key,
    available_since timestamptz not null default clock_timestamp()
);
insert into weather_metrics_epoch(version) values (9);
