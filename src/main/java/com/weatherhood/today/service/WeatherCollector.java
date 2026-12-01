package com.weatherhood.today.service;

import static com.weatherhood.today.service.WeatherSchedule.KST;

import com.weatherhood.today.client.WeatherProvider;
import com.weatherhood.today.client.WeatherProvider.Request;
import com.weatherhood.today.client.WeatherProvider.Result;
import com.weatherhood.today.dto.WeatherDatum;
import com.weatherhood.today.dto.WeatherSource;
import com.weatherhood.today.entity.WeatherRegion;
import com.weatherhood.today.exception.WeatherCollectionException;
import com.weatherhood.today.exception.WeatherProviderException;
import com.weatherhood.today.repository.WeatherStore;
import com.weatherhood.today.service.WeatherCollectionMetrics.Attempt;
import com.weatherhood.weekly.batch.MidRangeStore;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 요청이 발생했을 때 필요한 공급 자료를 수집하고 저장하는 서비스.
 *
 * <p>동일 자료의 진행 중 요청을 이 애플리케이션 인스턴스 안에서 공유한다.
 * 전체 수집 대기 예산은 5초이며 공급 자료별 호출 시간을 확보할 수 없으면 새로운 호출을 시작하지 않는다.
 * 공급처 실패는 부분 수집으로 처리하지만 내부 저장 실패는 업무 오류와 구분한다.
 */
@Service
public class WeatherCollector {
    private static final int RETRY_DELAY_SECONDS = 7;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private enum CollectionMode {
        COLD, REFRESH, RETRY, BATCH
    }

    private final ConcurrentMap<Request, Long> pendingRetries = new ConcurrentHashMap<>();
    private final Set<String> backgroundJobs = ConcurrentHashMap.newKeySet();

    /**
     * 같은 조회의 백그라운드 작업을 진행 중 한 번만 실행한다.
     *
     * @param key 조회 종류·위치·대상일 식별자
     * @param refresh 요청으로 시작하는 갱신
     */
    public void refreshInBackground(String key, Runnable refresh) {
        if (backgroundJobs.add(key)) {
            executor.execute(() -> {
                try {
                    refresh.run();
                } finally {
                    backgroundJobs.remove(key);
                }
            });
        }
    }

    /**
     * 예약된 재시도의 응답 대기 시간을 계산한다.
     *
     * @param locations 해당 조회의 공급 위치들
     * @return 예약된 재시도의 수집 시간까지 포함한 권장 재조회 지연
     */
    public Long retryAfterSeconds(Set<String> locations) {
        long now = System.nanoTime();
        return pendingRetries.entrySet().stream()
                .filter(entry -> locations.contains(entry.getKey().location()))
                .map(entry -> Math.max(1L, Math.ceilDiv(entry.getValue() - now, TimeUnit.SECONDS.toNanos(1))))
                .min(Long::compare).orElse(null);
    }

    private final WeatherRequestPlanner requestPlanner = new WeatherRequestPlanner();
    private final WeatherStore weatherStore;
    private final WeatherProvider provider;
    private final WeatherCollectionMetrics metrics;
    private final int kmaDailyLimit;
    private final int airDailyLimit;
    private final int kasiDailyLimit;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final ConcurrentMap<String, CompletableFuture<List<WeatherDatum>>> inFlightRequests =
            new ConcurrentHashMap<>();
    private final Map<String, Semaphore> providerPermits = Map.of("kma", new Semaphore(4, true), "air",
            new Semaphore(4, true), "kasi", new Semaphore(4, true));
    private final ConcurrentMap<String, Instant> providerBlockedUntil = new ConcurrentHashMap<>();
    private MidRangeStore midRangeStore;
    @Value("${weather.mid.batch-limit:500}")
    private int midBatchLimit = 500;

    @Autowired
    void setMidRangeStore(MidRangeStore midRangeStore) {
        this.midRangeStore = midRangeStore;
    }

    /**
     * 의존 객체와 외부 설정을 받아 WeatherCollector를 구성한다.
     *
     * @param weatherStore   날씨 및 수집 상태 저장소
     * @param provider       외부 날씨 공급처 클라이언트
     * @param metrics        비동기 공급 계측 기록기
     * @param kmaDailyLimit  기상청 일일 호출 상한
     * @param airDailyLimit  에어코리아 일일 호출 상한
     * @param kasiDailyLimit 한국천문연구원 일일 호출 상한
     */
    public WeatherCollector(WeatherStore weatherStore, WeatherProvider provider, WeatherCollectionMetrics metrics,
                            @Value("${weather.kma-daily-limit:1000}") int kmaDailyLimit,
                            @Value("${weather.air-daily-limit:500}") int airDailyLimit,
                            @Value("${weather.kasi-daily-limit:10000}") int kasiDailyLimit) {
        if (kmaDailyLimit < 1 || airDailyLimit < 1 || kasiDailyLimit < 1) {
            throw new IllegalArgumentException("Provider daily limits must be positive");
        }
        this.weatherStore = weatherStore;
        this.provider = provider;
        this.metrics = metrics;
        this.kmaDailyLimit = kmaDailyLimit;
        this.airDailyLimit = airDailyLimit;
        this.kasiDailyLimit = kasiDailyLimit;
    }

    /**
     * 요청과 같은 기상청 동시성 한도에서 대기 중인 요청에 양보하며 배치 한 건을 처리한다.
     * @param batch 격자 한 면의 선점·호출·저장 작업
     */
    public void runGridBatchIfAvailable(Runnable batch) {
        var permits = providerPermits.get("kma");
        if (permits.hasQueuedThreads() || !permits.tryAcquire()) {
            return;
        }
        try {
            batch.run();
        } finally {
            permits.release();
        }
    }

    @PreDestroy
    void close() {
        timer.shutdownNow();
        executor.shutdownNow();
    }

    /**
     * 갱신 대상 자료를 수집하여 저장하고 이번 호출에서 확보한 값을 반환한다.
     *
     * @param region   조회 지역과 공급 위치 매핑
     * @param date     요청 진입 시 고정한 한국 날짜
     * @param now      갱신 여부 판단에 사용할 한국 시각
     * @param existing 이미 저장한 자료; 과거 관측의 누락 판단에 사용
     * @return 이번 수집에서 확보한 값, 실패하거나 대기 상한에 도달하면 부분 목록 또는 빈 목록
     * @throws WeatherCollectionException 비동기 수집 작업에서 내부 실패가 발생한 경우
     */
    public List<WeatherDatum> collectRequiredWeatherData(WeatherRegion region, LocalDate date, OffsetDateTime now,
                                                         List<WeatherDatum> existing) {
        return collectToday(region, date, now, existing, true);
    }

    List<WeatherDatum> collectToday(WeatherRegion region, LocalDate date, OffsetDateTime now,
                                    List<WeatherDatum> existing, boolean cold) {
        return collectRequests(requestPlanner.planRequests(region, date, now, existing), now, cold);
    }

    /**
     * 주간 단기의 최신·전날 마지막 발표와 매핑된 중기 제품을 같은 대기 예산으로 수집한다.
     * @param cold 저장 예보가 없는 첫 조회 여부
     * @param grid 기상청 격자
     * @param landCode 공식 중기 육상 권역. 미매핑이면 null
     * @param temperatureCode 공식 중기 기온 지점. 미매핑이면 null
     * @param now 한국 조회 시각
     */
    public void refreshWeeklyForecast(String grid, String landCode, String temperatureCode, OffsetDateTime now,
                                      boolean cold) {
        var latest = WeatherSchedule.resolveLatestReleaseTime(WeatherSource.SHORT, now);
        var baseline = now.toLocalDate().atStartOfDay(KST).minusHours(1).toOffsetDateTime();
        var requests = new ArrayList<>(Stream.of(latest, baseline).distinct()
                .map(release -> new Request(WeatherSource.SHORT, grid, release)).toList());
        if (landCode != null) {
            var release = WeatherSchedule.resolveLatestReleaseTime(WeatherSource.MID_LAND, now);
            requests.add(new Request(WeatherSource.MID_LAND, landCode, release));
        }
        if (temperatureCode != null) {
            var release = WeatherSchedule.resolveLatestReleaseTime(WeatherSource.MID_TEMP, now);
            requests.add(new Request(WeatherSource.MID_TEMP, temperatureCode, release));
        }
        collectRequests(requests, now, cold);
    }

    /** Collects one background mid-range product with the same provider permit as interactive requests.
     * @param request product, location, and publication
     * @param now Korean time at the start of the collection
     */
    public void collectMidRangeBatch(Request request, OffsetDateTime now) {
        fetchRequiredWeatherData(request, now, System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
                CollectionMode.BATCH, null);
    }

    /** 요청한 미래 날짜를 위해 현재 발표된 예보를 갱신한다.
     * @param cold 저장 예보가 없는 첫 조회 여부
     * @param grid 기상 격자
     * @param now 요청 시각
     */
    public void refreshTimelineForecast(String grid, OffsetDateTime now, boolean cold) {
        var requests = Stream.of(WeatherSource.SHORT, WeatherSource.ULTRA)
                .map(source -> new Request(source, grid, WeatherSchedule.resolveLatestReleaseTime(source, now)))
                .toList();
        collectRequests(requests, now, cold);
    }

    /** 날짜별 일출·일몰을 기존 발표 단위 재시도 정책에 따라 조회한다.
     * @param location 대표 좌표
     * @param start 대상 날짜의 자정
     * @param now 요청 시각
     */
    public void refreshTimelineSun(String location, OffsetDateTime start, OffsetDateTime now) {
        refreshTimelineSun(location, start, now, System.nanoTime() + TimeUnit.SECONDS.toNanos(5));
    }

    void refreshTimelineSun(String location, OffsetDateTime start, OffsetDateTime now, long deadline) {
        collectRequests(List.of(new Request(WeatherSource.SUN, location, start)), now, false, deadline);
    }

    private List<WeatherDatum> collectRequests(List<Request> requests, OffsetDateTime now, boolean cold) {
        return collectRequests(requests, now, cold, System.nanoTime() + TimeUnit.SECONDS.toNanos(5));
    }

    private List<WeatherDatum> collectRequests(List<Request> requests, OffsetDateTime now, boolean cold,
                                               long deadline) {
        Queue<Request> jobs = new ConcurrentLinkedQueue<>(requests);
        List<WeatherDatum> acquired = new CopyOnWriteArrayList<>();
        List<Future<?>> workers = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            workers.add(executor.submit(() -> {
                Request job;
                while (!Thread.currentThread().isInterrupted()
                        && deadline - System.nanoTime() >= TimeUnit.SECONDS.toNanos(2) && (job = jobs.poll()) != null) {
                    acquired.addAll(fetchRequiredWeatherData(job, now, deadline,
                            cold ? CollectionMode.COLD : CollectionMode.REFRESH, null));
                }
            }));
        }
        awaitWorkers(workers, deadline);
        workers.forEach(worker -> worker.cancel(true));
        return List.copyOf(acquired);
    }

    private List<WeatherDatum> fetchRequiredWeatherData(Request request, OffsetDateTime now, long deadline,
                                                       CollectionMode mode, Attempt retryOfAttempt) {
        if (mode != CollectionMode.RETRY && pendingRetries.containsKey(request)) {
            return List.of();
        }
        if (isProviderBlocked(request, now)) {
            return List.of();
        }
        OffsetDateTime next = weatherStore.findNextAttemptTime(request.key());
        if (next != null && next.isAfter(now)) {
            return List.of();
        }
        CompletableFuture<List<WeatherDatum>> currentFlight = new CompletableFuture<>();
        var existingFlight = inFlightRequests.putIfAbsent(request.key(), currentFlight);
        if (existingFlight != null) {
            return awaitExistingRequest(existingFlight, deadline);
        }
        Semaphore semaphore = providerPermits.get(request.provider());
        long startedAt = System.nanoTime();
        boolean permit = false;
        Attempt attempt = null;
        MidRangeStore.Claim midClaim = null;
        try {
            long wait = deadline - System.nanoTime() - TimeUnit.SECONDS.toNanos(request.timeoutSeconds());
            if (wait < 0) {
                return List.of();
            }
            permit = semaphore.tryAcquire(wait, TimeUnit.NANOSECONDS);
            if (!permit || Thread.currentThread().isInterrupted()) {
                return List.of();
            }
            if (isProviderBlocked(request, now)) {
                return List.of();
            }
            next = weatherStore.findNextAttemptTime(request.key());
            if (next != null && next.isAfter(now)) {
                return List.of();
            }
            if (request.source().isMidRange()) {
                var reservedAt = now.plusNanos(System.nanoTime() - startedAt);
                var claim = midRangeStore.claim(request, reservedAt, mode == CollectionMode.BATCH, kmaDailyLimit,
                        midBatchLimit);
                if (claim.isEmpty()) {
                    return List.of();
                }
                midClaim = claim.get();
            } else if (!weatherStore.tryReserveProviderCall(request.provider(), now.toLocalDate(),
                    switch (request.source()) {
                        case AIR -> airDailyLimit;
                        case SUN -> kasiDailyLimit;
                        default -> kmaDailyLimit;
                    })) {
                markProviderBlocked(request.provider(), now.toLocalDate().plusDays(1).atStartOfDay(KST).toInstant());
                return List.of();
            }
            attempt = mode == CollectionMode.BATCH ? null
                    : metrics.start(request, mode == CollectionMode.RETRY, retryOfAttempt);
            return fetchAndStore(request, now, currentFlight, attempt, midClaim, startedAt);
        } catch (WeatherProviderException exception) {
            long maxRetry = OffsetDateTime.parse("9999-12-31T00:00:00+09:00").toEpochSecond() - now.toEpochSecond();
            long retrySeconds = Math.min(maxRetry, Math.max(300, exception.retryAfterSeconds()));
            OffsetDateTime retry = now.plusSeconds(retrySeconds);
            if (exception.isProviderWide()) {
                var until = exception.isAuthenticationFailure() ? Instant.MAX : retry.toInstant();
                markProviderBlocked(request.failureScope(), until);
            }
            if (midClaim != null) {
                var failedAt = now.plusNanos(System.nanoTime() - startedAt).truncatedTo(ChronoUnit.MICROS);
                boolean quickRetry = mode == CollectionMode.COLD && !exception.isProviderWide()
                        && exception.reason() == WeatherProviderException.Reason.TIMEOUT;
                midRangeStore.finish(midClaim, null, failedAt, exception.reason().name(),
                        quickRetry ? RETRY_DELAY_SECONDS : retrySeconds, exception.isProviderWide());
                if (quickRetry) {
                    scheduleTimeoutRetry(request, failedAt, attempt);
                }
            } else if (mode == CollectionMode.COLD && !exception.isProviderWide()
                    && exception.reason() == WeatherProviderException.Reason.TIMEOUT) {
                var failedAt = now.plusNanos(System.nanoTime() - startedAt);
                scheduleTimeoutRetry(request, failedAt, attempt);
            } else {
                weatherStore.recordCollectionAttempt(request.key(), now, retry, false);
            }
            currentFlight.complete(List.of());
            return List.of();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return List.of();
        } catch (RuntimeException exception) {
            currentFlight.completeExceptionally(exception);
            throw exception;
        } finally {
            if (permit) {
                semaphore.release();
            }
            currentFlight.complete(List.of());
            inFlightRequests.remove(request.key(), currentFlight);
        }
    }

    private void markProviderBlocked(String scope, Instant until) {
        providerBlockedUntil.merge(scope, until, (previous, current) -> previous.isAfter(current) ? previous : current);
    }

    private boolean isProviderBlocked(Request request, OffsetDateTime now) {
        var at = now.toInstant();
        return providerBlockedUntil.getOrDefault(request.provider(), Instant.MIN).isAfter(at)
                || providerBlockedUntil.getOrDefault(request.failureScope(), Instant.MIN).isAfter(at);
    }

    private void scheduleTimeoutRetry(Request request, OffsetDateTime failedAt, Attempt original) {
        var due = failedAt.plusSeconds(RETRY_DELAY_SECONDS).truncatedTo(ChronoUnit.MICROS);
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(RETRY_DELAY_SECONDS + request.timeoutSeconds() + 1);
        if (pendingRetries.putIfAbsent(request, until) != null) {
            return;
        }
        try {
            weatherStore.recordCollectionAttempt(request.key(), failedAt, due, false);
            timer.schedule(() -> executor.execute(() -> {
                try {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    fetchRequiredWeatherData(request, due, deadline, CollectionMode.RETRY, original);
                } finally {
                    pendingRetries.remove(request);
                }
            }), RETRY_DELAY_SECONDS, TimeUnit.SECONDS);
        } catch (RuntimeException exception) {
            pendingRetries.remove(request);
            throw exception;
        }
    }

    private void awaitWorkers(List<Future<?>> workers, long deadline) {
        for (Future<?> worker : workers) {
            try {
                long left = deadline - System.nanoTime();
                if (left > 0) {
                    worker.get(left, TimeUnit.NANOSECONDS);
                }
            } catch (TimeoutException exception) {
                break;
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                break;
            } catch (ExecutionException exception) {
                throw new WeatherCollectionException(exception.getCause());
            }
        }
    }

    private OffsetDateTime calculateNextAttemptTime(Request request, OffsetDateTime now, Result result) {
        if (request.source() == WeatherSource.SUN && result.complete()) {
            return request.release().plusDays(1);
        }
        OffsetDateTime retry = now.plusMinutes(5);
        if (result.complete()) {
            boolean historical = request.release()
                    .isBefore(WeatherSchedule.resolveLatestReleaseTime(request.source(), now));
            // 과거 자료도 부분 결측이 남으면 다시 수집할 수 있어야 한다.
            // 완전한 과거 슬롯은 요청 계획에서 제외하므로 매 요청마다 재조회하지 않는다.
            retry = historical ? now.plusMinutes(5) : WeatherSchedule.calculateNextCheckTime(request.source(), now);
            if (!historical && (request.source() == WeatherSource.OBSERVATION
                    || request.source() == WeatherSource.ULTRA) && retry.isAfter(now.plusMinutes(10))) {
                retry = now.plusMinutes(10);
            }
        }
        return retry;
    }

    private List<WeatherDatum> awaitExistingRequest(CompletableFuture<List<WeatherDatum>> existingFlight,
                                                    long deadline) {
        try {
            return existingFlight.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return List.of();
        } catch (TimeoutException | CancellationException exception) {
            return List.of();
        } catch (ExecutionException exception) {
            throw new WeatherCollectionException(exception.getCause());
        }
    }

    private List<WeatherDatum> fetchAndStore(Request request, OffsetDateTime now,
                                             CompletableFuture<List<WeatherDatum>> currentFlight, Attempt attempt,
                                             MidRangeStore.Claim midClaim, long startedAt) {
        Result result;
        try {
            result = provider.fetchWeatherData(request);
        } catch (WeatherProviderException exception) {
            finishMetrics(attempt, "FAILURE", exception.reason().name());
            throw exception;
        } catch (RuntimeException exception) {
            finishMetrics(attempt, "FAILURE", "INTERNAL_ERROR");
            throw exception;
        }
        if (result.values().isEmpty()) {
            finishMetrics(attempt, "FAILURE", "NO_DATA");
        } else {
            finishMetrics(attempt, result.complete() ? "SUCCESS" : "PARTIAL", null);
        }
        OffsetDateTime collected = midClaim == null ? OffsetDateTime.now(KST)
                : now.plusNanos(System.nanoTime() - startedAt);
        if (midClaim != null) {
            if (!midRangeStore.finish(midClaim, result, collected, "", 300, false)) {
                return List.of();
            }
        } else {
            weatherStore.saveWeatherData(result.values(), collected);
            OffsetDateTime retry = calculateNextAttemptTime(request, now, result);
            weatherStore.recordCollectionAttempt(request.key(), now, retry, result.complete());
        }
        currentFlight.complete(result.values());
        return result.values();
    }

    private void finishMetrics(Attempt attempt, String outcome, String reason) {
        if (attempt != null) {
            metrics.finish(attempt, outcome, reason);
        }
    }
}
