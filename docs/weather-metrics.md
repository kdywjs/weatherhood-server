# 날씨 운영 지표 조회

[날씨 데이터 지표 설계](../../weatherhood-specs/specs/weather-data/design.md#날씨-수집과-응답의-운영-지표)의 서버 운영 절차다.
V9 이상이 적용된 PostgreSQL에서 운영자 권한으로 조회한다. 두 SQL은 읽기 전용이며 서버와 공급처 HTTP 요청을 발생시키지 않는다.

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
| 자동 재시도 | 저장 자료가 없는 최초 조회에서 개별 공급 호출 타임아웃으로 예약된 뒤 실제 시작한 시도를 센다. `retry_of_attempt_id`로 원 시도를 연결한다. 재시도 성공률은 `SUCCESS / 완료된 자동 재시도`다. 원 시도가 기간 밖이어도 재시도가 기간 내면 포함한다. 일반 조회, 쿼터 등으로 실행이 생략된 예약은 제외한다. |
| today·weekly·timeline 503 | 앱 서버에 기록된 각 GET 경로의 실제 503 / 해당 경로에서 기록된 모든 HTTP 응답이다. 캐시 응답 이후의 수집 실패는 공급 지표에만 반영한다. 프록시에서 발생한 503은 프록시 쪽에서 확인한다. |

`FULL`은 계측 시작 기준으로 전체 기간을 조회할 수 있음을 뜻하고, `PARTIAL`은 기간 일부, `UNAVAILABLE`은 관측 시작 이전임을 뜻한다.
공급처·제품의 `collection_since`는 V9 적용 시각과 해당 차원의 첫 저장 시도 중 이른 시각을 표시한다.
자동 재시도와 정확한 HTTP 집계는 V9 시각부터 시작하며, 배포 과정에서 V9가 적용된 뒤 기존 바이너리가 실행된 시간도 실제 관측에서 빠질 수 있다.
커버리지는 기록 가능 범위다. DB 쓰기 실패, 프로세스 중단, 이전 바이너리 롤백, 기록 전 연결 중단 등의 공백은 자동 탐지하지 않는다.
집계되지 않은 응답은 서버의 `Weather API response count unavailable` 또는 `Weather API response status unknown` 로그를 확인한다.
0건과 비율 0%는 다르다. 분모가 0이면 `NULL`이며, `PARTIAL`에서 건수 0은 기록된 부분의 건수다.

## V6~V8 및 기존 일별 집계

기존 시도 이력은 시작 시각·결과·실패 사유의 rolling 집계에 사용할 수 있다. 자동 재시도는 소급 식별할 수 없다.
KST 일별 HTTP 집계는 분 단위나 시간 단위 정보가 없으므로 정확한 rolling 통계에 합산하지 않는다.
V9 이후에도 일별 집계는 계속 갱신된다.

```sql
select * from weather_collection_daily order by day desc, provider, source;
select * from weather_api_daily order by day desc, endpoint;
```

개별 시도 진단은 같은 DB에서 `weather_collection_attempt`의 `started_at`, `finished_at`, `outcome`, `failure_reason`을 조회한다.
신규 HTTP 이력에는 완료 시각, 고정 경로, 응답 상태만 저장된다. 계측 데이터를 자동 삭제하는 작업은 현재 구성에 없다.
