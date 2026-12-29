# 공식문서 게시 후 V83 백업과 복구

## 복원 기준점

2026-12-29 15:30:46 KST에 로컬 PostgreSQL 18.6의 `financial_helper` 백업을 완료했다. 원본은 `127.0.0.1:5432`, 백업 디렉터리는 Backend 기준 `var/private-db-backups/20261229T063041Z`이다. C: 디스크 장애 시 원본과 두 세대의 백업을 함께 잃을 수 있다. 이전 V78 백업도 같은 위치의 별도 실행 디렉터리에 보관한다.

| 항목 | 백업·복원 확인값 |
|---|---|
| DB 덤프 | 1,654,584 bytes, SHA-256 `e20f58503aca2dbe56640c2e08438925920f1d6692b9f12b47d4a3fafd31e73d` |
| 활성 PLAID 세대 | `84d167f5-fcdc-4bc8-afc0-eb56a015dc6e`, 구성원 32개, 파일 21개, 6,081,246 bytes. 파일별 크기와 SHA-256은 비공개 `receipt.json`에 보관 |
| 업무 구조 | 24개 테이블 전체 행 지문·건수, V1~V83 이력·체크섬, 컬럼·제약·시퀀스·인덱스·함수·뷰·소유자·ACL 대조. FK 22개, 고아 참조 0건 |
| 문서 | 전체 21판본·149 Chunk. 게시 8·32, 비공개 보존 13·117. 게시·권리 검토·등록·관리 행 각각 8개 |
| 계정과 비용 | 계정 1, OAuth 연결 1, 관리자 권한 1, 계정 세션 2, 비용 정책 1. 업무 DB의 상담·저장 안내문·모델 호출 원장은 각각 0행. 이전 실험 비용은 별도 평가 원장에 보관 |

업무 DB 연결은 읽기 전용으로 제한했다. 동일한 REPEATABLE READ 스냅샷을 덤프·DDL·전체 테이블 지문 조회에 공유했다. 해당 시점의 활성 세대 UUID와 manifest·구성원 ID를 확인하고, 원본과 복사본의 파일 목록·크기·해시가 복사 전후 일치한 뒤에만 영수증을 썼다. 게시된 세대 파일은 불변이며 당시 유지보수 서버의 자동 갱신은 꺼져 있었다. 서비스 중단 없이 백업 후 업무 DB 지문을 다시 대조했다. 비공개 파일과 세션 정보는 Git과 Docker 빌드 컨텍스트 밖에 둔다.

## 직접 재현한 복구 절차

Windows의 Backend 루트에서 실행한다. PostgreSQL 18 도구, JDK 21, Python 3.13의 기존 KURE 런타임과 로컬 모델 캐시가 필요하다. 업무 DB 인증 정보는 기존 로컬 환경 설정에서 제공한다. 검색 복원 시험은 별도 포트·임의 DB명·새 데이터 디렉터리를 확인한 후 진행한다. DB 사용자 비밀번호는 백업에 포함되지 않으며 소유자와 권한은 복제본에서 NOLOGIN 역할로 복원한다.

시험에 사용한 캐시는 `nlpai-lab/KURE-v2` 리비전 `3431f86d399d666083890dbb882aced6708873bc`다. 모델 다운로드 없이 오프라인으로 실행했다. DB·세대 백업에 모델 가중치, OS·Python 설치 환경 또는 OAuth 자격 증명은 들어 있지 않다. 디스크를 새 장치로 교체할 때에는 이들 복구 조건도 충족해야 한다.

```powershell
python -X utf8 scripts/local/db_rehearsal.py
$env:FH_VERIFIED_BACKUP = (Resolve-Path 'var/private-db-backups/20261229T063041Z').Path
python -X utf8 scripts/local/db_rehearsal.py --compare-published-source
.\gradlew.bat testClasses bootJar --offline
python -X utf8 retrieval_runtime/tests/run_document_search.py --restored-published
```

새 백업을 검사할 때는 위 예시의 날짜를 새 실행이 출력한 폴더명으로 바꾼다. 영수증·덤프·DDL·지문·인덱스 파일을 함께 보관한다. 이번에 기존 V78 덤프 3개와 V83 덤프 1개의 SHA-256을 각각 원래 영수증과 다시 대조했다. 조회 시점 이후 정상 운영으로 행이 달라졌다면 비교 명령은 차이를 보고하고 중단한다. 복구 근거와 적용 대상이 별도로 승인돼야 실제 업무 DB 복원 작업에 들어갈 수 있다.

독립 PostgreSQL에서 단일 트랜잭션 복원 후 전체 행 지문을 비교했다. 권한 없는 계정의 관리 API는 403이었으며 격리용 관리자만 관리 목록을 조회했다. 관리·공개·상담 목록은 선정한 8개 URL과 일치했다. 각 제목으로 공개 HTTP 검색과 상담 근거 조회 8/8, 32개 Chunk의 본문 해시·인용 위치·권리 검사 32/32를 확인했다. 공통 게시 집합에 보존 문서 및 보류 문서는 없었다.

격리 KURE를 종료하고 복원된 세대 디렉터리를 시험 디렉터리 안에서 이동한 뒤 기동했다. 캐시 없는 검색은 차단됐다. 복제본의 제품 검색 서비스에서 권한을 확인하고 기존 판본과 Chunk로 새 세대를 구축한 뒤 KURE를 다시 시작했다. 새 세대에서 같은 검색 8/8과 인용 32/32를 확인했다. 검색 순위가 완전히 같다는 검증은 수행하지 않았다.

## 실행 환경과 정리 범위

Backend 및 CPU KURE Dockerfile, Render 준비 설정과 관리형 PostgreSQL 18 정의가 있다. Backend는 readiness 경로로 준비 여부를 표시하고 내부 KURE 주소로 접속한다. KURE 영속 디스크 `/var/lib/kure`는 모델 캐시와 세대 디렉터리에 쓰인다. Frontend는 별도의 Next 앱이다. 현재 두 제품 저장소에는 네 서비스를 함께 기동하는 Compose 정의가 없다. 로컬 프로세스 통합과 Docker 이미지 실행은 별도로 판정한다.

기존 정리 후 제품 Java에서 과거 Claim·Scenario·Chat 전송 경로의 복귀는 발견되지 않았다. 현재 `SavedGuidanceReports`, 문서별 권리·판본·GIN, 과거 재현 도구와 동결 자료를 보존한다. 법령 모듈과 과거 인덱스 파일 등 사용 여부가 불확실한 항목은 [기존 감사 결과](database-transition-plan.md)에 따른다. 사용자 변경 중인 의존성 파일도 보존했다.

예전 Frontend 검토 사본 5개의 내부 `.next` 빌드 캐시만 삭제했다. Git 미추적·ignore, 실행 중인 Node 참조, 생성 표식과 링크 여부를 확인했다. 삭제량은 3,640개 파일, 338,621,150 bytes다. 각 검토 사본의 소스, patch, 현재 실행 중인 UI, DB 백업·활성 인덱스는 보존했다.

## 통합 시험과 운영 가이드 근거

| 확인 경로 | 이번에 확인한 범위 |
|---|---|
| Backend JAR | Java 21 빌드, B83 한 파일과 V1~V83 총 83개, Responses 전송·Hybrid 검색·저장 안내문·문서 관리 클래스 포함. 덤프·백업 파일 0개 |
| Python | 26/26 통과. 과거 guidance 시험 2개가 현재 제품에서 폐기된 소스까지 동결 대상으로 검사하던 문제를 고쳤다. 보존된 manifest 39개 항목을 당시 커밋 `11762bd`와 대조한다. 실제 실행기의 동결·승인 검사는 그대로 적용한다. |
| Backend 단위 회귀 | 12개 테스트 클래스, 59/59 통과. 혼합 모델 비용·기한, 원문·검색·개인정보, 계정·게스트 세션을 포함한다. Docker 격리 PostgreSQL을 요구하는 전체 세트는 별도다. 이전 전체 실행은 [게시 검증](database-baseline-cutover.md)에 있다. |
| 전체 스택 재기동 | `python -X utf8 retrieval_runtime/tests/run_document_search.py --restored-stack` 통과. 독립 복원본에서 Backend·KURE·PostgreSQL을 종료하고 같은 격리 DB 및 세대 파일로 재기동했다. 두 시점 모두 8/8·32/32 통과. 첫 리허설에서 PostgreSQL 재시작에 격리 포트를 다시 지정하지 않아 기동에 실패했다. 시험 명령에 같은 loopback 주소와 포트를 명시하고 재검증했다. 업무 서비스는 계속 실행됐다. |
| Frontend·브라우저 | 복원된 Backend에 대해 현재 소스·기존 의존성으로 `npm test` 6/6, `npm run lint`, `npm run build -- --webpack` 정적 페이지 22/22를 확인했다. 실제 Chrome 390×844에서 홈·공식문서·빈 결과·일반 검색·공식 링크·발췌문 일치·가로 넘침 없음, 레이블 연결, 목록 로딩·네트워크 실패 후 재시도를 검사했다. 보조기기를 이용한 전면 접근성 검수는 남았다. |
| 격리 상담 | `python -X utf8 retrieval_runtime/tests/run_document_search.py --responses-session`에서 제품 HTTP·Hybrid 재검색·합성 Responses 최초 및 후속 승인, 인용 저장·조회·복구, 4개 슬롯 정산을 확인했다. 상담 최대 예약 $0.15420. 외부 모델·계수 0회 |
| 장애·비용·소유권 | `python -X utf8 retrieval_runtime/tests/run_document_search.py --rag`에서 동시 시작·저장, 이전 계정 세션 철회, 서울 자정·조회 만료, 권리 철회·삭제, 만료 후 늦은 응답 차단, 모델 대기 중 프로세스 종료 및 새 JVM 복구, 차감 1회, 사용량 미확인 예약 보호를 확인했다. 이 시험의 과거 합성 전송 fixture와 실제 제품 Responses 경로의 검증을 구분한다. 인쇄는 이번 Frontend 회귀와 기존 합성 Chrome 인쇄 기록을 사용했다. |
| 격리 문서 관리 | `python -X utf8 retrieval_runtime/tests/run_document_search.py --managed-check` 통과. 동일 원문 재처리 생략, 변경 판본·권리 보류, 전환 실패와 재시도, 비활성화·재활성화·철회 후 검색 제외를 검증했다. 업무 자료는 변경하지 않았다. |
| 스케줄 | 격리 앱의 등록 작업에 `ManagedDocumentService.checkDaily`와 `DocumentIndexBuilds.recover`가 포함됐다. 기본 cron은 서울 `0 0 3 * * *`. 이번 수동 시험은 03시 실제 발화 관찰을 대신하지 않는다. 업무 유지보수 서버의 자동 갱신은 꺼진 상태다. |
| 실계정 | 이전 게시 때 본인 카카오 로그인과 관리자 작업을 확인했다. 복원 후 권한 검사는 격리 세션으로 수행했다. 실제 네이버 로그인은 업무용 8080 콜백과 분리된 등록 콜백 및 사용자 직접 로그인이 필요하다. |

네이티브 기동 상태에서 `/health/readiness`, KURE `/v1/health`, Frontend `/official-documents`와 `/official-search`가 HTTP 200이었다. 전체 설치 가이드에는 PostgreSQL 역할·인증, KURE 모델 준비, Backend와 Frontend 설정을 포함해 새 환경에서 직접 따라 하는 확인이 남았다. 문서 관리 가이드는 관리자 작업의 확인 결과를, 유지보수 프롬프트는 새 URL의 현행성·권리 검토와 등록 승인 순서를 사용한다. B83 신규 설치·기존 DB 업그레이드·다음 V84의 위치는 [Migration 관리 검증](database-baseline-cutover.md)을 따른다.

Docker Desktop Linux 엔진의 named pipe가 열리지 않아 이미지 빌드·컨테이너 기동·볼륨 재사용·컨테이너 기반 전체 Backend 회귀는 이번에 실행하지 못했다. 삭제한 Docker 리소스는 0개다. 게시 후 실제 PC 재부팅, 서울 03시 벽시계 실행 및 실계정 네이버 콜백도 미검증이다. 업무 DB 적용, 실모델 최초·후속 시험, 운영 예산 변경과 일반 사용자 AI 활성화는 별도 승인 대상으로 유지한다.
