package com.weatherhood.weekly.batch;

import com.weatherhood.today.client.WeatherProvider.Request;
import com.weatherhood.today.client.WeatherProvider.Result;
import com.weatherhood.today.dto.WeatherSource;
import com.weatherhood.today.repository.WeatherStore;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Coordinates mid-range collection leases across request and batch workers. */
@Repository
public class MidRangeStore {
    @Value("${weather.grid.total-daily-limit:270}")
    private int shortLimit = 270;
    private final JdbcClient jdbc;
    private final WeatherStore weather;

    /** Creates the database-backed collection coordinator.
     * @param jdbc SQL client
     * @param weather shared weather and quota store
     */
    public MidRangeStore(JdbcClient jdbc, WeatherStore weather) {
        this.jdbc = jdbc;
        this.weather = weather;
    }

    /** Identifies a leased product and its fencing token.
     * @param request the product and publication
     * @param owner the lease fencing token
     */
    public record Claim(Request request, UUID owner) {
    }

    /** Finds an eligible current product from the supported region mappings.
     * @param release latest available publication time in Korea
     * @param now current Korean time
     * @return a pending product, if one is eligible
     */
    public Optional<Request> findNext(OffsetDateTime release, OffsetDateTime now) {
        return jdbc.sql("""
                select candidate.source,candidate.location from (
                    select distinct 'MID_LAND' as source,mid_land_code as location
                    from weather_region where supported and mid_land_code is not null
                    union
                    select distinct 'MID_TEMP',mid_temperature_code
                    from weather_region where supported and mid_temperature_code is not null
                ) candidate
                join mid_range_product p on p.source=candidate.source
                left join mid_range_job j on j.source=candidate.source and j.location=candidate.location
                    and j.issued=:issued
                where p.available_at <= :now and (j.source is null or
                    (j.outcome <> 'COMPLETE' and j.attempts < 2 and j.next_attempt <= :now
                     and (j.owner is null or j.lease_until <= :now)))
                order by coalesce(j.attempts,0),candidate.source,candidate.location
                """).param("issued", release).param("now", now)
                .query((rs, row) -> new Request(WeatherSource.valueOf(rs.getString(1)), rs.getString(2), release))
                .list().stream().filter(request -> {
                    var next = weather.findNextAttemptTime(request.key());
                    return next == null || !next.isAfter(now);
                }).findFirst();
    }

    /** Claims and reserves one request before the external call.
     * @param request product and publication to fetch
     * @param now Korean reservation time
     * @param batch whether this is a background batch reservation
     * @param totalLimit shared daily KMA limit
     * @param batchLimit aggregate daily batch limit
     * @return a fenced claim when work and quota are available
     */
    @Transactional
    public Optional<Claim> claim(Request request, OffsetDateTime now, boolean batch, int totalLimit, int batchLimit) {
        weather.lockKmaQuota(now.toLocalDate());
        var allowed = jdbc.sql("select available_at <= :now from mid_range_product where source=:source for update")
                .param("now", now).param("source", request.source().name()).query(Boolean.class).single();
        if (!allowed) {
            return Optional.empty();
        }
        jdbc.sql("""
                insert into mid_range_job(source,location,issued) values(:source,:location,:issued)
                on conflict do nothing
                """).param("source", request.source().name()).param("location", request.location())
                .param("issued", request.release()).update();
        var eligible = jdbc.sql("""
                select outcome <> 'COMPLETE' and next_attempt <= :now
                    and (owner is null or lease_until <= :now) and (:batch=false or attempts < 2)
                from mid_range_job where source=:source and location=:location and issued=:issued for update
                """).param("now", now).param("batch", batch).param("source", request.source().name())
                .param("location", request.location()).param("issued", request.release()).query(Boolean.class).single();
        if (!eligible) {
            return Optional.empty();
        }
        boolean reserved = batch
                ? weather.tryReserveKmaBatchCall(now.toLocalDate(), totalLimit, batchLimit, shortLimit, false)
                : weather.tryReserveProviderCall("kma", now.toLocalDate(), totalLimit);
        if (!reserved) {
            return Optional.empty();
        }
        UUID owner = UUID.randomUUID();
        jdbc.sql("""
                update mid_range_job set owner=:owner,lease_until=:lease,attempts=attempts+1,outcome='RUNNING'
                where source=:source and location=:location and issued=:issued
                """).param("owner", owner).param("lease", now.plusMinutes(2))
                .param("source", request.source().name()).param("location", request.location())
                .param("issued", request.release()).update();
        return Optional.of(new Claim(request, owner));
    }

    /** Fences expired workers and commits successful values and status together.
     * @param claim lease to finish
     * @param result validated result, or null on failure
     * @param now Korean completion time
     * @param failure sanitized failure reason, or an empty string
     * @param retrySeconds minimum provider retry delay
     * @param blockProduct whether the failure affects this entire product
     * @return false if the lease no longer belongs to the caller
     */
    @Transactional
    public boolean finish(Claim claim, Result result, OffsetDateTime now, String failure, long retrySeconds,
                          boolean blockProduct) {
        var request = claim.request();
        jdbc.sql("select source from mid_range_product where source=:source for update")
                .param("source", request.source().name()).query(String.class).single();
        var owner = jdbc.sql("""
                select owner from mid_range_job where source=:source and location=:location and issued=:issued
                    and owner=:owner and lease_until > :now for update
                """).param("source", request.source().name()).param("location", request.location())
                .param("issued", request.release()).param("owner", claim.owner()).param("now", now)
                .query(UUID.class).optional();
        if (owner.isEmpty()) {
            return false;
        }
        if (result != null) {
            weather.saveWeatherData(result.values(), now);
        }
        boolean complete = result != null && result.complete();
        var next = complete ? request.release().plusDays(1) : now.plusSeconds(Math.max(1, retrySeconds));
        weather.recordCollectionAttempt(request.key(), now, next, complete);
        String outcome = complete ? "COMPLETE" : failure.isEmpty() ? "PARTIAL" : failure;
        jdbc.sql("""
                update mid_range_job set owner=null,lease_until=null,next_attempt=:next,outcome=:outcome
                where source=:source and location=:location and issued=:issued
                """).param("next", next).param("outcome", outcome).param("source", request.source().name())
                .param("location", request.location()).param("issued", request.release()).update();
        if (failure.equals("AUTHENTICATION")) {
            jdbc.sql("update mid_range_product set available_at='infinity' where source=:source")
                    .param("source", request.source().name()).update();
        } else if (blockProduct) {
            jdbc.sql("update mid_range_product set available_at=greatest(available_at,:next) where source=:source")
                    .param("next", next).param("source", request.source().name()).update();
        }
        return true;
    }
}
