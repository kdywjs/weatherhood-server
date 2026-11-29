# 날씨 운영 지표 조회

[날씨 데이터 지표 설계](../../weatherhood-specs/specs/weather-data/design.md#날씨-수집과-응답의-운영-지표)의 서버 운영 절차다.
V11 이상이 적용된 PostgreSQL에서 운영자 권한으로 조회한다. 두 SQL은 읽기 전용이며 서버와 공급처 HTTP 요청을 발생시키지 않는다.

## 개발 서버에서 실행

서버 레포 루트에서 실행한다. 기존 Weatherhood Compose의 PostgreSQL 컨테이너를 통해 조회한다.
두 보고서를 하나의 읽기 전용 스냅숏에서 실행하므로 종료 시각이 같다. 출력 시각은 UTC다.

```sh
cat deploy/metrics/weather-supply.sql deploy/metrics/weather-http.sql |
  ssh -o BatchMode=yes mini-pc-server '
    docker compose --project-name weatherhood-dev --project-directory /opt/weatherhood-dev \
      -f /opt/weatherhood-dev/compose.yaml exec -T postgres sh -c '"'"'
      exec psql -X -v ON_ERROR_STOP=1 -P pager=off -U "$POSTGRES_USER" -d "$POSTGRES_DB" \
        -c "begin isolation level repeatable read read only" \
        -c "set local statement_timeout = 10000" \
        -c "set local timezone = UTC" \
        -f - -c "rollback"
    '"'"'
  '
```

DB 조회 도구에서도 각 SQL을 실행할 수 있다. 두 표의 기간 경계를 맞추려면 같은 읽기 전용 트랜잭션을 사용한다.
Actuator의 기존 상태 점검 및 배포 파이프라인은 [개발 서버 배포](dev-deployment.md)를 참조한다.

## 결과 읽기

24시간과 168시간의 시작은 포함하고 종료는 제외한다. `source=ALL`은 공급처 소계다. `*_pct` 단위는 %다.

| 결과 | 건수와 분모 |
| --- | --- |
| 공급 호출 | 시작한 공급 클라이언트 시도 수다. 자격증명 누락처럼 네트워크 전송 전에 실패한 시도도 포함되므로 공급처가 수신한 HTTP 건수와 다를 수 있다. |
| 실패·타임아웃 | 완료된 공급 시도 중 `FAILURE`와 그중 `TIMEOUT`을 각각 센다. `PARTIAL`은 완료 분모에만 포함한다. 미완료와 사용자 요청의 대기 시간 초과는 별도다. 결과는 클라이언트가 반환한 자료 기준이며 이후 캐시 저장 성공 여부는 별도다. |
| 자동 재시도 | 저장 자료가 없는 최초 조회에서 개별 공급 호출 타임아웃으로 예약된 뒤 실제 시작한 시도를 센다. `retry_of_attempt_id`로 원 시도를 연결한다. 재시도 성공률은 V11 판정으로 완료된 재시도(`retry_rate_denominator`) 중 `SUCCESS` 비율이다. 원 시도가 기간 밖이어도 재시도가 기간 내면 포함한다. 일반 조회, 쿼터 등으로 실행이 생략된 예약은 제외한다. |
| today·weekly·timeline 503 | 앱 서버에 기록된 각 GET 경로의 실제 503 / 해당 경로에서 기록된 모든 HTTP 응답이다. 캐시 응답 이후의 수집 실패는 공급 지표에만 반영한다. 프록시에서 발생한 503은 프록시 쪽에서 확인한다. |

| 커버리지 | 의미 |
| --- | --- |
| `FULL` | 계측 도입 이후의 전체 기간에서 생존 표본이 이어지고 확인된 손실이 없다. 분모 0은 이 관측 범위에서 기록된 대상이 0건이다. |
| `PARTIAL` | 기간 시작이 새 계측 도입보다 이르다. 시도 이력은 기존 자료가 있는 만큼 포함한다. |
| `GAPPED` | 생존 표본이 끊겼거나 쓰기 실패가 확인됐다. HTTP는 해당 경로에 일별 기록만 남은 경우도 포함한다. 이 행의 분모와 비율은 관측된 부분의 값이다. |
| `UNAVAILABLE` | 보고서 종료 시각까지 해당 계측이 시작되지 않았다. |

`collection_since`는 공급처·제품의 기존 첫 저장 시도와 V9 적용 시각 중 이른 시각이다.
자동 재시도와 rolling HTTP 이벤트는 V9부터 기록된다. 연속 관측을 검증하는 생존 표본은 V11부터 확보한다.
`observation_since`는 V11 적용 시각이다. 그 이전에 기록한 수치는 포함하되 전체 기간을 검증한 것으로 표시하지 않는다.
새 서버는 15초 간격으로 관측 표본을 남긴다. `missing_intervals`는 관측되지 않은 완료 분과 최근 표본이 45초보다 오래됐는지를 합한 값이다.
감지한 저장 실패는 다음 정상 표본에서 기록한다.
재시작하면 이전 프로세스의 마지막 표본 45초 전부터 새 시작까지를 관측 공백으로 표시한다.
표본 간 짧은 장애는 별도 기록 손실이 확인된 경우에 표시되며, 복구 직후에는 손실 반영에 시차가 있다.
HTTP의 `untimed_requests_on_overlapping_days`는 기간과 겹치는 KST 날짜 중 새 이벤트와 맞지 않는 일별 카운터 증가분이다.
V9 첫날의 V11 이전 잔여 일별 건수는 도입 전후를 가를 수 없어 기준값으로 보존한다. 그날의 과거 공백은 소급 식별할 수 없다.
정확한 응답 시각을 알 수 없으므로 날짜가 겹치는 기간을 `GAPPED`로 표시하고 rolling 분모에는 더하지 않는다.
공급 또는 HTTP 쓰기 손실의 영향 범위는 해당 지표 전체에 보수적으로 표시한다.
분모가 0이면 비율은 `NULL`이다.

HTTP 응답과 공급 시도 기록에는 각각 256건 대기열과 전용 저장 스레드가 있다. SQL 실행 제한 시간은 1초다.
대기열 초과, 쓰기 실패, 상태 확인 불가 시 로그와 관측 손실을 남긴다.
시도 시작과 결과 시각은 대기열에 넣기 전에 고정한다. 계측 SQL 실행이나 대기는 공급 호출·캐시 저장·HTTP 응답에 포함되지 않는다. 최근 이벤트는 대기열 처리만큼 조회에 늦게 나타날 수 있다.

## V6~V8 및 기존 일별 집계

기존 시도 이력은 시작 시각·당시 판정 결과·실패 사유의 rolling 집계에 사용할 수 있다. 자동 재시도는 소급 식별할 수 없다.
V6~V10에서는 기상청 정규화 일부 누락과 대기질 단일 항목 확보가 `SUCCESS`가 될 수 있었다.
개별 원본 값이 저장되지 않았으므로 과거 결과는 당시 판정 건수로만 해석한다.
자동 재시도는 `retry_calls`와 `retry_completed`에 기존 시도도 포함하고, 기존 완료와 성공 건수를
`legacy_retry_completed`, `legacy_retry_successes`로 함께 표시한다. 새 성공률은 `outcome_policy=11`로
저장한 완료 건만 분모로 사용한다.
현재 기상청은 대상 발표에서 지원하는 항목 중 변환 실패가 있고 유효값이 남으면 `PARTIAL`로 기록한다.
에어코리아는 요청 시각 이상의 최신 관측에서 PM10과 PM2.5 모두 유효한 농도 또는 1시간 등급을 확보해야 `SUCCESS`다.
KST 일별 HTTP 집계는 분 단위나 시간 단위 정보가 없으므로 정확한 rolling 통계에 합산하지 않는다.
V9 이후에도 일별 집계는 계속 갱신된다.

```sql
select * from weather_collection_daily order by day desc, provider, source;
select * from weather_api_daily order by day desc, endpoint;
```

개별 시도 진단은 같은 DB에서 `weather_collection_attempt`의 `started_at`, `finished_at`, `outcome`, `failure_reason`을 조회한다.
신규 HTTP 이력에는 완료 시각, 고정 경로, 응답 상태만 저장된다. 계측 데이터를 자동 삭제하는 작업은 현재 구성에 없다.
