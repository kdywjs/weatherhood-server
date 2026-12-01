-- A single in-flight national chart across replicas. The owner token fences expired workers.
create table short_grid_worker (
    id integer primary key check (id = 1),
    owner uuid,
    available_at timestamptz not null default '-infinity',
    call_date date,
    calls integer not null default 0 check (calls >= 0)
);
insert into short_grid_worker(id) values (1);

create table short_grid_chart (
    issued timestamptz not null,
    target timestamptz not null check (target > issued),
    field varchar(32) not null,
    attempts integer not null,
    next_attempt timestamptz not null,
    mapped integer,
    covered integer,
    outcome varchar(32) not null,
    primary key (issued, target, field)
);
