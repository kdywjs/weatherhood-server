create table kma_batch_quota (
    request_date date primary key,
    batch_calls integer not null default 0 check (batch_calls >= 0),
    short_calls integer not null default 0 check (short_calls >= 0 and short_calls <= batch_calls)
);

-- Preserve today's pre-migration grid reservations when the worker is already active.
insert into kma_batch_quota(request_date, batch_calls, short_calls)
select call_date, calls, calls from short_grid_worker where call_date is not null and calls > 0;

create table mid_range_job (
    source varchar(16) not null check (source in ('MID_LAND', 'MID_TEMP')),
    location varchar(16) not null,
    issued timestamptz not null,
    owner uuid,
    lease_until timestamptz,
    attempts integer not null default 0,
    next_attempt timestamptz not null default '-infinity',
    outcome varchar(32) not null default 'PENDING',
    primary key (source, location, issued)
);

create table mid_range_product (
    source varchar(16) primary key,
    available_at timestamptz not null default '-infinity'
);
insert into mid_range_product(source) values ('MID_LAND'), ('MID_TEMP');
