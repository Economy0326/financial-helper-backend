# 업무 DB 전환 승인안 · 2026-12-25

**권장 범위는 기존 데이터를 보존한 V78 → V83 업그레이드와 검토된 공식문서 8판본의 등록이다.** 기존 13판본은 새 후보와 URL·정규화 본문 해시가 겹치지 않으며 공개 또는 AI 근거에 들어오지 않는다. 삭제는 게시의 선행 조건이 아니다. 승인 대상 DB는 로컬 `127.0.0.1:5432/financial_helper`다. 이번에는 읽기 전용 스냅샷을 취득했고, 모든 DDL·DML·제품 기동은 별도 포트와 데이터 디렉터리를 가진 임시 PostgreSQL에서 수행했다.

## 업무 DB 실사 및 보존 대상

| V78의 실제 객체 | 행 수 | 전환 처리 |
|---|---:|---|
| `account`, `account_identity`, `account_session` | 각각 1 | 한 계정에 기본 로그인 식별자 1개, 중복 로그인 키 0건. 식별자와 세션은 비공개 백업에서만 취급 |
| `guest_session`, `oauth_login_state`, `source_reviewer_grant` | 1, 0, 0 | 보존. 실제 관리 권한은 운영자가 지정한 계정으로 별도 확인 |
| `official_source_domain`, `source_registry`, `source_chunk_configuration` | 9, 18, 2 | 허용 도메인·등록 메타데이터·분할 기준 보존 |
| `source_document`, `source_chunk` | 13, 117 | 모두 기존 1판본, Chunk 구성은 structure-first-v2. 원본·정규화·Chunk 해시와 117개 UTF-16 원문 위치 일치 |
| `source_document_usage_review`, `source_text_registration`, `public_document_version`, `managed_official_document` | 각각 0 | 과거 13건에 현재 제품의 권리·게시 이력이 없다. 신규 등록 시 심사·판본을 분리 |
| `document_search_pointer`, `document_search_member`, `document_search_build`, `retired_document_search_index` | 1, 0, 0, 0 | 포인터 행의 활성 ID·manifest는 NULL. 기존 게시 세대 복구에 필요한 외부 인덱스 없음 |
| `document_guidance_session`, `saved_guidance_report` | 각각 0 | 저장·인용 계약 보존. 이 백업에 실사용 저장 안내문 표본 없음 |
| `flyway_schema_history` | 78 | 성공 V1~V78, 파일명·CRC 대조. 이전 이력의 설치 순서·기록 보존 |

PostgreSQL 18.6, UTF8, libc `Korean_Korea.949`, plpgsql 1.0이다. public 스키마의 테이블 22개, 테이블 컬럼 173개(뷰 포함 224개), 인덱스 56개, 뷰 3개, 시퀀스 0개, 함수 2개다. 제약 229개가 모두 검증 상태이며 FK 21개의 고아 참조는 0건이다. 뷰는 `reviewed_document_search_chunk`, `eligible_document_search_chunk`, `buildable_document_search_chunk`다. 권리·수집 기록의 변경을 막는 `prohibit_source_usage_review_mutation()`, `prohibit_source_text_registration_mutation()`도 보존한다. 전체 컬럼·타입·제약식·FK·인덱스 정의와 권한 DDL은 백업 폴더의 `inventory.json`, `schema.sql`에 있다.

V78에는 `guidance_call_budget`이 없다. V80에서 원장과 운영 정책 두 테이블, ID 시퀀스, 슬롯 중복 방지 및 세션 삭제 시 비용 보존 FK를 생성한다. 기존 외부 평가 원장 69회·확인 $0.49923010·미확인 예약 $0.04704500·보수적 $0.54627510은 별도 보존 대상이다. 이번 외부 생성·계수는 모두 0회다.

기존 13판본·117 Chunk의 도메인별 분포는 card.kbcard.com 1/6, counterscam112.go.kr 3/10, fsc.go.kr 3/4, img2.kbcard.com 2/79, kisa.kr 1/2, m.crefia.or.kr 1/14, mapps.kbcard.com 2/2다. 수치는 판본/Chunk 순이다. 원문과 계정 식별자는 공개 집계에서 제외했다.

## 백업과 복원 시험

- 로컬 비공개 백업은 `var/private-db-backups/20261225T055831Z/financial_helper.dump`다. 생성 완료 2026-12-25 14:58:36 KST, 1,567,408바이트, SHA-256 `5280e7918780fe97228122d927497c675fba18e51c9d077e68841436612c2a78`. 백업 사용자와 SYSTEM만 폴더에 접근한다. Git과 Docker 컨텍스트에서 제외했다. 같은 디스크의 백업이므로 장치 고장에 대비한 별도 매체 복사는 확인 과제다.
- 동일한 READ ONLY / REPEATABLE READ 스냅샷에서 custom-format 덤프, 스키마, 각 테이블의 전체 행 지문을 취득했다. 복원은 포트·DB명·데이터 디렉터리를 확인한 뒤 단일 트랜잭션으로 실행했다. 전체 22개 테이블의 행 수·순서 독립 다중집합 지문, FK, 시퀀스, 이력, 스키마·객체 소유권 및 ACL을 대조했다. 지문과 원문, 계정·세션 값은 공개 결과물에 싣지 않는다.
- 원본의 비기본 테이블스페이스·외부 테이블·large object와 명시적 DB ACL은 없었다. 필요한 소유자 역할은 복원 클러스터에서 NOLOGIN으로 재현했다. 덤프에는 클러스터 로그인 비밀번호 및 서버 인증 설정이 없다. 실제 복구 시 서비스 역할·인증·접속 권한과 같은 locale을 별도로 준비해야 한다.
- V78의 삭제된 컬럼 때문에 논리 복원 후 `account`의 내부 컬럼 번호에는 빈자리 차이가 생긴다. 실제 노출 순서와 타입은 일치했다. PostgreSQL 18이 재출력하는 varchar 상수 배열의 text 캐스트 표기만 비교 시 정규화했다. 다른 CHECK·뷰 조건 또는 소유권을 비교에서 제외하지 않았다.
- 빈 DB의 V1~V83과 복원본의 V79~V83을 각각 Flyway migrate/validate했다. DB 소유자 역할로 두 경로의 최종 스키마·소유권·ACL까지 대조했다. 기존 테이블의 기존 컬럼 전부와 V1~V78 이력이 보존됐고 업그레이드 후 FK 22개의 고아는 0건이었다. Migration 83개에서 번호 중복·공백·기적용 체크섬 불일치가 없었다. 두 설치 경로가 통과했으므로 기존 이력 유지가 가장 단순하다.

| 순서 | 적용할 기존 Migration | 운영 확인점 |
|---|---|---|
| 79 | `one_current_guidance_session` | 기존 writer 정지, 진행 턴 종료, 현재 상담 1건의 부분 유일 인덱스. 정리 조건에 해당하는 오래된 상담은 질문·초안을 비운다. 이번 스냅샷 대상은 0건이며 실제 적용 직전 건수가 달라지면 중단 |
| 80 | `guidance_model_budget` | 미종료 후속 선택 대기 해소, NOWAIT 잠금, 새 정책 행 예산·동시성 기본값 0 |
| 81 | `review_linked_pdf_editions` | 첨부 URL·해시 쌍 제약과 기존 권리 뷰 의존성 |
| 82 | `record_syndicated_text_license` | 판본별 본문 이용조건 필드 |
| 83 | `bind_editorial_scope_review` | 그림 제외 검토 본문의 SHA-256 결합 제약 |

## 제거 여부와 제품 사용 경로

| 영역 | 확인 근거 및 판단 |
|---|---|
| Backend·배포 JAR | 정리 전 제품 클래스 262개, 정리 후 260개. V77에서 정리한 Claim·Scenario·기존 상담 Report 및 Chat Completions 클래스는 배포물에서 발견되지 않았다. `SavedGuidanceReports`와 `SavedGuidanceController`는 현재 계정별 안내문 경로다. `ResponsesRequest`, `ResponsesTransport`, `GuidanceSessions`를 보존한다. |
| Entity·Repository | JPA 10개 매핑은 계정·Identity·OAuth 상태·계정/게스트 세션, 허용 도메인·registry·판본·Chunk·구성이다. 나머지 상담·게시·이용권·비용·세대 테이블은 JDBC로 사용한다. Entity 부재를 삭제 근거로 삼을 수 없다. 복원본 제품 기동 시 Hibernate validate와 검색·관리 API로 확인한다. |
| 검색·Python·Docker | `DocumentHybridSearch`, `DocumentSearchCorpus`, `KureRuntimeHttpClient`, Python의 tokenize 및 generation별 build/query, `document_search_member.keywords`와 `document_search_keywords` GIN이 현재 경로다. `source_chunk.keyword_search_vector`와 V13의 `idx_source_chunk_keyword_search_vector_approved`에는 현재 제품 SQL 참조가 없다. 인덱스 한 개의 RESTRICT 삭제와 롤백만 복제 DB에서 확인했다. 제거의 실익은 미측정이므로 전환 DDL은 0개로 제안한다. |
| Frontend | 실제 긴급 도움 페이지와 `/guidance/reports`를 보존한다. 삭제된 `/official-source-review/*`, `/consultation/report` 등은 기존 .next/dev 생성 타입에 남아 있었다. 독립 빌드로 현 소스의 경로를 재생성했다. 기존 사용자 작업 폴더 캐시는 보존했다. `zustand`의 src 직접 import는 없지만 package.json이 기존 수정 중이므로 이번 제거에서 제외했다. |
| 설정·법령 기능 | 배포 예시와 Render의 비활성 기본 플래그를 실제 `GuidanceTurn`·`GuidanceAllowance`가 읽는 `RAG_ENABLED=false`로 정리했다. 중복 prod override를 정리하고 과거 QA가 읽는 기본 `app.ai.enabled`는 유지했다. law 패키지 7개 클래스는 별도 빈·테스트·배포 설정이 있고 현재 상담 서비스의 호출자는 발견되지 않았다. 이전 사용처와 설정 폐기 여부는 별도 판단 대상으로 남긴다. |
| 평가·로컬 파일 | 과거 Chat 전송/계량 및 평가 스크립트, 동결 입력·원장·원본 결과, 학습 주석, 재현용 Docker/데모 스크립트는 보존한다. `var/retrieval-indexes`의 최상위 디렉터리 12개(합계 69,353,097바이트)는 업무 DB 세대와 연결되지 않는다. 다른 시험에서 필요한지 확인 전까지 보존한다. 사용자 백업·Docker 볼륨·빌드 캐시 일괄 삭제 대상은 없다. |

현재 소스·테스트·설정 및 커밋 전 HEAD에서 자기 정의 외 참조가 없는 `AccountSessionCookie`(상수)와 `InputLimitException`(미사용 예외)을 제거했다. 실제 계정 쿠키는 `AccountProperties.cookieName()`을 사용한다. 이름 참조가 적어도 인터페이스를 통해 주입되는 HTTP·HWP 파서, `spring.factories`로 등록되는 `OfficialDemoDatabaseInitializer`, 세션·개인정보 보호 클래스는 유지한다. 영구 삭제를 보류한 자료는 .next/dev 캐시, 기존 백업, 실험 인덱스, 이력 보존 스크립트다.

### 기존 데이터의 삭제 가능성과 저장 안내문 정책

복제 DB의 별도 트랜잭션에서 사용·게시·관리·인용 행이 모두 비어 있는 것을 확인한 뒤, 기존 1판본 13건의 structure-first-v2 Chunk 117건과 판본 13건을 자식부터 삭제했다. 참조 제약을 즉시 검사하고 전체 트랜잭션을 롤백한 뒤 **전체 테이블 행과 메타데이터가 삭제 전과 일치**했다. 후보 8 URL과 기존 registry·판본 URL 교집합은 각각 0건이고, 후보의 정규화 본문 해시와 같은 기존 판본도 0건이다. 업무 전환의 기본 삭제 제안은 **0건**이다. 보관기간·소유권 승인이 나더라도 새 백업에서 권리·상담·인용·회원·세대 참조 및 삭제 대상을 다시 고정해야 한다. registry 18건을 일괄 삭제할 사유는 없다.

`SavedGuidanceReports.read`는 소유자, 과거 게시 판본·Chunk·권리 행과 현재 registry·도메인 상태, STORE·EXCERPT 및 철회·충돌을 확인한다. 단순 후속 판본 게시 후에는 옛 판본 인용을 유지한다. 관리자가 원본을 비활성화하면 보존된 안내문 본문도 조회 제한되고 행은 남는다. 실제 권리 철회 시에도 본문 제공을 중단한다. 현재 정책이 바뀌었다는 이유만으로 과거 기록까지 가리는 것이 필요한지는 운영 판단이다. 출처를 계속 제공할 권리가 있다면 새 판본 게시를 먼저 검토한다. 기존 읽기 조건을 완화하지 않았다. 실데이터 저장 안내문은 0건이므로 이 동작의 근거는 제품 SQL과 별도 합성 판본 회귀다.

## 복원본의 실제 게시 결과

업그레이드한 복원본을 제품 JAR의 Hibernate validate로 기동했다. 정책브리핑의 실제 원문을 관리자 등록 경로에 넣어 8판본·32 Chunk가 활성화됐다. 최종 세대는 `12e9542a-19e0-4243-afac-a8033d169aa9`다. 8판본의 메타데이터와 해시, 32개 UTF-16 구간·본문 해시가 기존 검토 자료와 일치했다. 공개·상담용·검색 가능한 관리자 목록은 각각 정확히 8건이었다. 제목으로 시도한 공개 Hybrid 검색 8/8과 상담용 근거 조회 8/8에서 해당 문서를 찾았다. 중복 등록은 HTTP 409 `DOCUMENT_ALREADY_MANAGED`로 거절됐고 활성 포인터도 유지됐다. 기존 13판본과 보류 4판본의 노출은 0건이었다. KURE·PLAID 재구축과 PostgreSQL 세대별 FTS·GIN·RRF 경로를 사용했다. 이 시험은 검색 정확도나 실모델 답변 품질의 재평가가 아니다. [객체 목록·검증 결과·판본별 해시](database-transition-results.json)

첫 문서 등록 결과 기록부터 최종 검사 결과 기록까지 약 20분 16초였다. 이 시간에는 초기 복원·기동·첫 문서 처리가 포함되지 않는다. 로컬 CPU와 외부 원문 응답에 의존하는 단일 실행이므로 운영 점검 창에는 추가 여유가 필요하다. 실제 배포 자격 증명을 사용한 기동은 별도 승인 단계에 남긴다.

최종 Backend 전체 빌드·회귀에서 298개 중 293개 통과, 조건부 5개 생략, 실패 0건이었다. 생략 범위는 실제 Chrome 데모, 법령망 및 비공개 스냅샷·PDF 전용 시험이다. 별도 Backend lint 태스크는 구성되어 있지 않다. Frontend의 두 테스트 파일(총 6개 테스트), ESLint, 독립 경로의 프로덕션 빌드(22/22)가 통과했다. 이전 사용자 변경이 있는 상태의 작업 트리를 검증했고 그 변경은 커밋에서 제외했다. 새로 만든 격리 PostgreSQL·Docker 테스트 컨테이너와 임시 Frontend 빌드 복사본은 종료·정리했다. 기존 백업·실험 원장·인덱스는 보존했다.

## 실제 적용 승인 범위와 순서

1. 운영자는 대상 DB, V79~83, **삭제 0건**, [후보 8판본](consumer-registration-readiness.md), 원문 재검토 담당자, 점검 시간 및 복구 승인권자를 확인한다. 미승인 자료 4판본·13 Chunk는 제외한다. 등록 권한 지정을 포함하려면 계정·부여 범위도 별도 승인한다.
2. 서비스 쓰기와 스케줄러를 중지하고 진행 상담·후속 선택·등록·빌드가 비었는지 확인한다. Flyway의 NOWAIT 실패는 중단 사유다. 이 시점에 DB/기존 인덱스 포인터·파일·제품 버전을 함께 동결하고 **새 일관 백업과 독립 복원**을 검증한다. 계정·권리·원장·FK·광고된 세대가 감사 시점과 달라졌다면 차이를 심사한다.
3. 같은 locale·소유권·확장 환경에서 Flyway validate와 V79~83을 순서대로 적용한다. 스키마·기존 행·인용·원장과 애플리케이션 기동을 먼저 확인한다. 각 Migration이 커밋되므로 일부만 적용된 상태에서 구버전 writer를 재시작하지 않는다.
4. 일반 사용자 AI와 외부 모델 계수·호출을 끈 채 승인 계정으로 제품 관리자 경로를 사용해 8개를 순차 등록한다. 동결 판본·본문·이용권·현재 상태가 달라지면 해당 문서를 게시하지 않고 범위를 재승인받는다. 제품은 문서별 세대를 게시하므로 일괄 공개 전에는 점검 화면을 유지한다.
5. 관리자·공개·상담용 목록, 최종 세대 ID·manifest·32개 회원과 권리·위치, 문서별 대표 검색 및 상담 근거 선택, 중복 거절, 기존 계정·세션·보고서 접근을 확인한다. 실제 비용과 미확인 원장도 전후 대조한다. 결과가 일치하면 승인한 쓰기와 스케줄러만 재개한다. 실제 OAuth, 서울 03시 실행, 전체 Docker 통합과 별도 승인 실모델 상담은 후속 작업이다.
6. 체크섬·행·권리·인용·세대·중복·비용 불일치 또는 디스크 부족이면 쓰기를 재개하지 않는다. 직전 백업을 **다른 DB/인덱스 경로**에 복원하고 버전·건수·권한·포인터·검색을 확인한 뒤 승인받아 앱 연결을 전환한다. DB 계정과 권한 및 외부 인덱스까지 함께 복구한다. 재개 이후 쓰기가 있었다면 그 변경을 분리·대조한 뒤 복구 범위를 결정한다. 기존 DB 덮어쓰기, 이력 수정, Flyway repair는 절차에 포함하지 않는다.

점검 중에는 상담·문서 갱신 및 등록이 중단된다. 서비스 전체를 정지하면 목록·조회도 중단된다. 제품 등록은 외부 원문 확인과 여러 번의 PLAID 구축을 수행한다. 복원·게시·기능 검증 시간을 포함해 점검 창을 잡고 공개 시각은 검증 결과로 결정한다. 이번 단일 로컬 실행은 운영 중단 시간의 보장치가 아니다.

## 재현

PostgreSQL 18 도구, 동일 locale, 기존 JDK·Python/KURE 캐시가 필요하다. 조회 전용 업무 연결로 `python -X utf8 scripts/local/db_rehearsal.py`를 실행해 생성된 비공개 폴더를 `FH_VERIFIED_BACKUP`으로 지정한다. 부트 JAR 및 테스트 클래스를 준비한 뒤 `python -X utf8 retrieval_runtime/tests/run_document_search.py --restored-audit`와 `--restored-registration`을 각각 실행한다. 전자는 원장·기존 데이터·정리 롤백, 후자는 제품 경로 등록 및 검색을 검증한다. 활성 업무 세대가 존재하면 이 버전의 스크립트는 해당 세대의 파일 검증 절차를 갖출 때까지 복원을 중단한다. 테스트 계정과 검토 권한은 일회용 DB에만 생성된다. 덤프·식별자·비공개 행 지문·원본 DDL은 Git에 올리지 않는다.
