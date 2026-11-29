-- The seed stores province, municipality and locality in a single name.
-- Only split a joined city/district in the municipality position.
alter table weather_region
    add column short_name text generated always as (split_part(name, ' ', -1)) stored,
    add column display_address text generated always as (
        regexp_replace(
            regexp_replace(name, '^([^ ]+도 |세종특별자치시 (?=세종특별자치시 ))', ''),
            '^([^ ]+시)([^ ]+구) ', '\1 \2 '
        )
    ) stored;
