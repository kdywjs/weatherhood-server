create table weather_subscription (
    installation char(64) primary key,
    device_token varchar(256) not null,
    environment varchar(12) not null check (environment in ('development','production')),
    region_id varchar(128) not null references weather_region(id),
    morning time,
    evening time,
    changed_at timestamptz not null default now(),
    unique(environment, device_token)
);

create table weather_push_delivery (
    installation char(64) not null references weather_subscription(installation) on delete cascade,
    local_day date not null,
    slot varchar(8) not null,
    primary key (installation, local_day, slot)
);

create table weather_push_test (
    user_id uuid primary key references user_account(id) on delete cascade,
    requested_at timestamptz not null
);
