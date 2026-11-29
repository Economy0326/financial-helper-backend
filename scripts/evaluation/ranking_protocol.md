# 동일 요청 검색 평가

## 관측 단위

격리 테스트에서 `DocumentSearchTrace.observe`를 호출하면 스냅샷 컨트롤러의 한 요청을 따라간다. 해당 Generation에 고정한 Chunk UUID와 Claim ID의 대응표를 전달한다. 다른 Generation 또는 대응표에 없는 적격 Chunk는 오류다. FTS와 KURE는 제품이 RRF에 전달한 순위를 쓰고, RRF 순위는 관련성 필터 직전에 읽는다. 필터 통과·제외는 결과 개수 제한 전의 판단이다. 이후 비교 검색, 질문 구체화, 자격 재확인이 결과를 바꿀 수 있으므로 최종 근거는 컨트롤러 응답에서 읽는다.

## 판정표 준비

1. Git SHA, Generation ID와 활성 revision, KURE 모델과 토크나이저 revision을 고정한다. 격리 환경에서 확인한 적격 집합의 `generation` 및 `eligible` 필드만 담은 JSON을 준비한다. 각 원소는 `chunk`와 `claim` 두 ID로 구성한다. 원문과 발췌는 검토 환경 안에서만 열람한다.
2. 기본 입력은 동결된 `questions.csv`다. 별도 질문 파일에도 `id,question,gold_scope,gold_claim_ids`를 사용한다. 신규 문항에는 `split`을 지정한다. `gold_scope`는 대표 정답이 있는 `one_known_relevant`, 대표 정답을 지정하지 않은 `answerable`, 또는 `no_approved_answer`다.
3. 기존 문항은 과거 결과를 본 집합이다. Q03·Q16·Q25는 `development`에 고정한다. 새 독립 질문은 사람이 출처와 사용 이력을 확인하고 `origin=independent,split=holdout`으로 분리한다. 첫 검색 전에 질문, 분할, 정답표를 고정한다.
4. 아래 명령은 로컬 파일만 읽는다. 출력은 Git 밖의 새 경로를 지정한다.

```text
python -B scripts/evaluation/ranking_metrics.py template --corpus <적격ID.json> --output-dir <새_판정표_경로>
python -B scripts/evaluation/ranking_metrics.py score --corpus <적격ID.json> --judgments <검토한_판정표.csv> --traces <요청별_관측.jsonl> --output-dir <새_집계_경로>
```

판정표에는 질문과 적격 Claim의 모든 조합이 `UNJUDGED`로 생성된다. 사람은 문서의 대상·목적·조건·예외를 확인해 질문에 답하는 근거를 `RELEVANT`, 다른 상품 또는 질문 목적에 맞지 않는 근거를 `IRRELEVANT`로 표시하고 `source=HUMAN`을 기입한다. 판단을 보류하면 `UNJUDGED`와 빈 출처를 유지한다. 기존 대표 정답도 자동 판정하지 않는다. 30문항 전체에 동일한 41개가 적격이면 1,230쌍이다.

입력 JSONL은 행마다 `question_id`와 테스트용 `DocumentSearchTrace.Result`를 직렬화한 `trace`를 담는다. 요청 자체가 실패하면 `trace` 대신 `failure`에 `ERROR` 또는 `TIMEOUT`을 기록한다. 빠진 요청은 `NOT_RUN`, 도달하지 못한 단계는 `NOT_REACHED`, 정상 반환된 빈 순위는 `EMPTY`다. 동일 실행의 원시 관측 파일과 환경 메타데이터를 함께 보관한다.

## 지표 해석

| 지표 | 집계 기준 |
| --- | --- |
| Precision@3 | 상위 3개 중 관련 Claim 수 ÷ 3. 반환 수가 적어도 분모는 3 |
| Recall@3 | 상위 3개 중 관련 Claim 수 ÷ 해당 질문의 적격 집합 전체에서 관련 Claim 수 |
| Hit@3 · NDCG@3 | 관련 Claim이 하나 이상이면 Hit. NDCG는 이진 관련도와 로그 할인, 최대 3개까지의 이상 순위를 사용 |
| 대표 정답 Hit@3 | 기존에 지정한 단일 Claim의 포함 여부. 다중 정답 지표와 별도 열에 기록 |
| 잘못된 NO_MATCH | 답변 가능 문항의 유효 최종 응답 중 NO_MATCH 비율 |
| 미지원 질문의 확정 답변 | 미지원 문항의 유효 최종 응답 중 실제 근거를 반환한 비율 |

다중 정답 지표는 적격 집합 전체를 판정한 답변 가능 문항만 집계한다. 유효하게 관측한 빈 순위는 0점이다. 오류·타임아웃·미실행은 결측으로 보존한다. 최종 자격이 바뀐 STALE과 Generation 미확인도 제품 지표에서 제외한다. 질문별 통과·차단 수, 단계별 상태 빈도와 지표별 실제 분모 `n`을 함께 확인한다. 전후 비교에서는 동일 문항·분할·적격 집합·실행 조건을 맞추고 누락·장애 분모를 대조한다.

## 개선 전 기준선 파일럿

| 분할 | 질문 | 사람이 살필 경계 |
| --- | --- | --- |
| 개발 | Q01 개인사업자 대출 이용 시간 | 명확한 질문의 시간·영업일 조건 |
| 개발 | Q03 개인사업자 대출 갈아타기 금액 | 알려진 차단 사례. 상품과 자금 용도가 같은지 확인 |
| 개발 | Q06 여신거래 안심차단 신청·해제 | 두 절차를 각각 뒷받침하는 복수 근거 검토 |
| 개발 | Q14 상호금융권 예금보호 한도 | 금액이 같아도 기관 범위가 다른 근거 구분 |
| 개발 | Q16 오픈뱅킹 차단 가입 후 기존 계좌 | 알려진 차단 사례. 신청 절차와 가입 효과 구분 |
| 개발 | Q25 주담대·전세대출 갈아타기 한도 | 알려진 차단 사례. 상대 한도와 두 상품의 범위 구분 |
| 개발 | Q29 비트코인 가격 전망 | 승인된 근거로 답할 수 없는 질문 |
| 독립 검증 | H01, H02, H03 | 개발에 쓰지 않은 독립 질문. 답변 가능한 단일 목적 1개, 복수 조건 1개, 미지원 1개 |

7 × 41 = 287개 개발 판정, 3 × 41 = 123개 holdout 판정이다. 기존 30개 전수는 1,230개이고 이 파일럿의 신규 3개까지 전부 포함하면 1,353개다. holdout 담당자는 과거 검색 결과와 개발용 오답 분석을 보지 않고 문항을 작성한다. `pilot_holdout_template.csv` 사본의 빈 질문을 비공개 위치에서 채운다. 문장 중복 검사는 독립 작성 여부를 증명하지 않으므로 작성 이력은 담당자가 확인한다.

**판정 방법.** 순위를 보지 않고 원문·문맥·조건·예외를 읽는다. 질문의 일부 목적을 직접 뒷받침하는 Claim도 관련으로 판정할 수 있다. 단위·기관·상품·시점이 일치하는지 확인한다. 견해가 갈리면 합의할 때까지 보류한다. 검토 파일의 열은 `question_id,claim_id,judgment,source,reason_code,review_status`다.

| 검토 상태 | 판정과 근거 기입 |
| --- | --- |
| PENDING / DEFERRED | UNJUDGED. 출처와 사유 코드는 비운다 |
| REVIEWED | RELEVANT 또는 IRRELEVANT, 출처 HUMAN. 직접 근거 DIRECT, 적용 조건 CONDITION, 예외 EXCEPTION, 상품·목적·기관 불일치 WRONG_PRODUCT / WRONG_PURPOSE / WRONG_INSTITUTION, 조건 불일치 CONDITION_MISMATCH, 근거 없음 NO_EVIDENCE 중 선택 |

**격리 환경 준비.** 다음 명령은 실측 승인을 받은 뒤 Windows Backend 저장소 루트에서 실행한다. Docker Desktop에 `postgres:16-alpine`, Java 21, Python 3.11 이상과 psutil, KURE 런타임 패키지, 로컬에 캐시된 고정 모델이 필요하다.

```powershell
powershell.exe -NoProfile -File .\scripts\local\run-synthetic-card-evidence-test.ps1 -BaselineWorkspace
```

새 셸에는 라벨이 붙은 tmpfs DB의 접속 환경변수와 임시 CPU KURE 주소가 설정된다. 셸 종료 시 이 실행에서 만든 컨테이너·인덱스가 정리된다. 이 세션에서만 다음 준비를 수행한다.

1. 보관 담당자가 확인한 **비공개 평가 전용 DB 복원본**을 확보한다. 2026-11-20의 스키마, 문서·권리·검토 결정·인덱싱 매핑과 활성 포인터가 같은 자료여야 한다. 개인 계정·상담·세션을 담은 시연 DB 전체 백업을 기본 입력으로 쓰지 않는다. 승인된 PostgreSQL custom-format 아카이브라면 아래 명령으로 새 컨테이너에만 복원할 수 있다. `FH_PRIVATE_DB_ARCHIVE`는 보관자가 지정한 파일 경로다.

```powershell
docker cp "$env:FH_PRIVATE_DB_ARCHIVE" "${env:FH_TEST_CONTAINER_ID}:/var/lib/postgresql/data/baseline.dump"
if ($LASTEXITCODE -ne 0) { throw 'Archive copy failed' }
docker exec $env:FH_TEST_CONTAINER_ID pg_restore --exit-on-error --single-transaction --no-owner --no-acl -U $env:TEST_DB_USERNAME -d $env:POSTGRES_DB /var/lib/postgresql/data/baseline.dump
if ($LASTEXITCODE -ne 0) { throw 'Isolated restore failed' }
```

2. 보관된 같은 Generation의 KURE 디렉터리 사본을 `$env:FH_BASELINE_INDEX_ROOT\<Generation UUID>`에 둔다. 매니페스트와 실제 인덱스 파일 모두 필요하다. 원본과 사본은 물리적으로 분리한다. 복원본이 없거나 준비 중 오류가 나면 이 셸을 종료한다. 새 READY 실행으로 과거 기준선을 대체할 수 없다.
3. 아래 `$work`는 현재 사용자만 접근할 수 있는 기존 Git 외부 디렉터리로 지정한다. 출력 하위 폴더는 실행마다 새로 만든다. inspect는 검색 없이 실제 Spring 적격 집합과 KURE 준비 상태를 확인한다. Flyway는 꺼진 상태이고 스키마는 validate로 확인한다.

```powershell
$work = Read-Host '비공개 평가 디렉터리의 절대 경로'
$env:FH_BASELINE_GENERATION = 'ae25453b-0d2c-46a2-9c9d-3234c6d7cd51'
$env:FH_BASELINE_REVISION = '3'
$env:FH_BASELINE_MODE = 'inspect'
$env:FH_BASELINE_OUTPUT = Join-Path $work 'inspect'
.\gradlew.bat test --rerun --offline --tests '*IsolatedRetrievalBaselineTest'
if ($LASTEXITCODE -ne 0) { throw 'Environment inspection failed' }
$env:FH_BASELINE_CORPUS = Join-Path $env:FH_BASELINE_OUTPUT 'corpus.json'
python -B scripts/evaluation/baseline.py sheet --corpus "$env:FH_BASELINE_CORPUS" --output-dir "$work\sheet"
```

4. `sheet\judgments.csv` 사본을 사람이 검토해 `reviewed.csv`로 보관한다. 독립 문항 파일을 `holdout.csv`로 준비한다. 입력 잠금에는 두 입력과 환경, 점수 계산 코드, RRF, 계측기 해시가 들어간다. 평가 전에 남은 보류 항목을 확인한다. 해당 문항의 다중 정답 지표는 `NOT_YET_JUDGED`, 집계 분모가 0이면 JSON 값은 `null`이다.

```powershell
$env:FH_BASELINE_HOLDOUT = Join-Path $work 'holdout.csv'
$env:FH_BASELINE_SHEET = Join-Path $work 'reviewed.csv'
python -B scripts/evaluation/baseline.py lock --corpus "$env:FH_BASELINE_CORPUS" --holdout "$env:FH_BASELINE_HOLDOUT" --judgments "$env:FH_BASELINE_SHEET" --output-dir "$work\lock"
if ($LASTEXITCODE -ne 0) { throw 'Input lock failed' }
$env:FH_BASELINE_LOCK = Join-Path $work 'lock\lock.json'
```

5. **실측 승인 후** 아래 명령을 실행한다. Gradle 테스트 JVM 안에서 익명 컨트롤러와 제품 검색 경로를 호출한다. Python은 Docker·DB·두 서비스·Generation을 검증하고 전용 파이프로 그 JVM과만 통신한다. 각 요청 전후에 프로세스와 revision을 확인한다. 기존 REST 평가의 독립 FTS SQL은 사용하지 않는다.

```powershell
$env:FH_BASELINE_MODE = 'capture'
$env:FH_BASELINE_SPLIT = 'development'
$env:FH_APPROVE_BASELINE_CAPTURE = 'true'
$env:FH_BASELINE_OUTPUT = Join-Path $work 'before'
try { .\gradlew.bat test --rerun --offline --tests '*IsolatedRetrievalBaselineTest' }
finally { Remove-Item Env:FH_APPROVE_BASELINE_CAPTURE -ErrorAction SilentlyContinue }
```

전후 실행은 동일한 `lock.json`, 판정표, 질문, 환경을 사용하고 출력 폴더만 분리한다. Git SHA는 각 `run.json`에서 확인한다. `result.json`의 실패 여부와 문항별 오류를 먼저 보고, 세 원시 순위와 필터 이후·제품 최종 지표는 각각 해석한다. 상태가 FAILED인 실행은 완전한 비교 기준선으로 사용하지 않는다.

`traces.jsonl`의 `elapsed_ns`는 JVM 안에서 컨트롤러 호출과 계측에 걸린 시간이다. Docker·사전 검사·파이프 전송·점수 계산 시간은 제외한다. 같은 호스트와 CPU 설정, 유휴 조건, 질문 순서를 사용하며 첫 요청을 포함한다. 표본 10건의 지연은 탐색적 관측으로 해석한다. 기본 tmpfs는 256 MiB이므로 비공개 복원본과 복원된 DB가 함께 들어갈 여유도 사전에 확인한다.

## 새 격리 Corpus 사용

기존 명령은 기본 프로필 `archived-v3`를 사용한다. 새 평가에는 `new-baseline`을 명시한다. 운영자가 사전에 권한을 확인한 문서의 검토·승인·READY를 격리 환경에서 완료하고 실제 적격 집합을 확보한다. 개발 질문과 독립 Holdout은 별도 UTF-8 CSV로 작성한다. 두 파일 모두 `id,question,gold_scope,gold_claim_ids,split,origin` 열을 사용한다. ID는 D01, H01처럼 익명 코드로 정하고, 각 파일의 모든 행에 각각 `development`, `holdout`을 표시한다. Holdout의 `origin`은 작성 이력을 확인한 뒤 `independent`로 기입한다.

### 승인할 JSON 명세

| 필드 | 형식 및 확인 대상 |
| --- | --- |
| `dataset_id`, `dataset_version` | 공개 가능한 식별 문자열. 영문·숫자로 시작하고 점·밑줄·하이픈을 포함할 수 있음 |
| `documents`, `claims` | READY 후 제품이 허용하는 서로 다른 문서 수와 적격 v3 Claim 수 |
| `eligible_sha256` | 소문자 표준 Chunk UUID를 키, 64자리 Claim ID를 값으로 갖는 JSON 객체의 지문. 페어의 대응까지 고정 |
| `generation`, `revision` | 표준 UUID 문자열과 DB의 정수 activation revision |
| `model`, `tokenizer`, `model_revision`, `tokenizer_revision` | 현재 제품이 지원하는 두 식별자 `nlpai-lab/KURE-v2`와 고정 revision `3431f86d399d666083890dbb882aced6708873bc` |
| `index_manifest_sha256`, `index_files_sha256` | 파싱한 KURE manifest JSON의 지문, Generation 디렉터리 전체의 파일 해시 목록 지문 |
| `development_sha256`, `holdout_sha256` | 각 CSV 파일 **바이트**의 SHA-256. 순서와 줄바꿈까지 고정 |
| `rrf_k`, `tie_break`, `top_k` | 현재 제품 RRF의 정수 60, `chunk_uuid_ascending`, 평가 지표의 정수 3 |
| `evaluation_commit` | 이 실행기와 점수 계산·계측 코드를 포함하는 실제 Git 커밋 SHA 40자리 |

JSON 지문은 `baseline_spec.fingerprint(value)`로 계산한다. 키를 정렬하고 공백 없이 직렬화한 UTF-8 JSON에 SHA-256을 적용한다. `baseline.index_fingerprint(directory)`는 상대 POSIX 경로를 키로, 각 파일 **바이트**의 SHA-256을 값으로 갖는 객체의 지문을 계산한다. 준비 담당자는 승인된 격리 프로비저닝 결과에서 이 값을 얻는다. 검토자는 전체 명세를 확인하고 **명세 파일 자체 바이트의 SHA-256**을 별도로 승인한다.

### 실행 절차

아래 명령은 격리 Corpus 구성과 해당 단계의 승인이 끝난 뒤 Backend 루트의 격리 셸에서 사용한다. `$work`는 사용자만 접근할 수 있는 Git 외부 기존 디렉터리다. 새 모드에서는 과거 DB 복원본을 요구하지 않는다.

```powershell
$env:FH_BASELINE_PROFILE = 'new-baseline'
$env:FH_BASELINE_SPEC = Join-Path $work 'approved-spec.json'
$env:FH_BASELINE_SPEC_SHA256 = Read-Host '검토자가 별도로 승인한 명세 SHA-256'
$spec = Get-Content -Raw -Encoding utf8 -LiteralPath $env:FH_BASELINE_SPEC | ConvertFrom-Json
$env:FH_BASELINE_GENERATION = $spec.generation
$env:FH_BASELINE_REVISION = [string]$spec.revision
$env:FH_BASELINE_DEVELOPMENT = Join-Path $work 'development.csv'
$env:FH_BASELINE_HOLDOUT = Join-Path $work 'holdout.csv'
$env:FH_BASELINE_MODE = 'inspect'
$env:FH_BASELINE_OUTPUT = Join-Path $work 'inspect'
.\gradlew.bat test --rerun --offline --tests '*IsolatedRetrievalBaselineTest'
if ($LASTEXITCODE -ne 0) { throw 'Inspection failed' }
$env:FH_BASELINE_CORPUS = Join-Path $env:FH_BASELINE_OUTPUT 'corpus.json'
$inputs = @('--profile','new-baseline','--spec',$env:FH_BASELINE_SPEC,'--spec-sha256',$env:FH_BASELINE_SPEC_SHA256,
            '--corpus',$env:FH_BASELINE_CORPUS,'--development',$env:FH_BASELINE_DEVELOPMENT,'--holdout',$env:FH_BASELINE_HOLDOUT)
python -B scripts/evaluation/baseline.py sheet @inputs --output-dir "$work\sheet"
```

검토자는 두 분할의 질문 각각과 모든 적격 Claim을 대조한다. 검토한 판정표 사본을 `reviewed.csv`로 저장한다. 보류가 남은 문항의 다중 정답 지표는 집계에서 제외되므로 최종 비교 전에 판정 범위와 분모를 확인한다.

```powershell
$env:FH_BASELINE_SHEET = Join-Path $work 'reviewed.csv'
python -B scripts/evaluation/baseline.py lock @inputs --judgments "$env:FH_BASELINE_SHEET" --output-dir "$work\lock"
if ($LASTEXITCODE -ne 0) { throw 'Lock failed' }
$env:FH_BASELINE_LOCK = Join-Path $work 'lock\lock.json'
```

실제 검색 승인을 받은 뒤 위 파일럿의 `capture` 명령을 실행한다. 개선 전에는 새 `before` 폴더, 개선 후에는 새 `after` 폴더를 선택한다. 양쪽에 같은 명세·승인 해시·입력·판정표·잠금 파일을 전달한다. `run.json`의 `evaluation_commit`은 승인된 평가 구현, `product_commit`은 실제 제품 HEAD, `relevance_sha256`은 실행 시점 관련성 규칙 파일의 지문이다. 평가 구현이 바뀌면 이전 잠금으로 실행할 수 없다. 비교할 때는 두 폴더의 잠금과 성공 여부를 먼저 확인하고 동일 분할·동일 단계의 결과끼리 대조한다.

### 개발 결과와 독립 검증 분리

`capture`는 공통 잠금을 검증한 뒤 선택한 분할만 검색·채점한다. 기본은 `development`이며, 독립 검증 때만 `FH_BASELINE_SPLIT=holdout`을 지정한다. 각 실행은 별도 비공개 디렉터리를 사용한다. 결과에는 공통 잠금의 지문(`run.json`의 `input_sha256.lock`)과 분할이 기록된다. 전체 순서와 판정표는 보관 담당자가 관리한다.

이미 결과를 확인한 30문항은 회귀 검증에 사용한다. Q03·Q16·Q25는 개발 사례이고 H01~H03은 파일럿이다. 최종 검증은 현재 Corpus가 다루는 주제에서 새 독립 문항 10~15개 이상을 목표로 한다. 순위를 보지 않은 사람이 자연스러운 표현으로 작성하고, 답변 가능·미지원, 상품·기관·시점·예외를 구별하는 사례를 포함한다. 적격 Claim이 N개이면 최종 검증의 전수 판정량은 10N~15N쌍이다. 작성과 판정을 마친 뒤 질문·분할·정답을 첫 검색 전에 잠근다.

개발자는 개발 분할만 비교한다. 후보 변경 커밋을 확정한 뒤 보관 담당자가 고정된 개선 전·후 커밋에서 같은 잠금으로 Holdout을 각각 한 번 실행하고 결과를 함께 공개한다. Holdout 결과를 보고 다시 튜닝했다면 그 문항은 이후 독립 검증에 사용할 수 없다.

### 후보별 진단과 후속 실험

`decisions`는 RRF 순서대로 각 Chunk에 판단 코드 하나를 기록한다. 목적을 감지한 경우 숫자·앵커·복수 대상 검사를 기존 순서로 적용하고, 최초로 막힌 필수 조건을 기록한다. 목적이 여러 개면 하나라도 근거가 있는 후보는 통과한다. 모두 실패한 경우 기존 목적 순서의 첫 실패를 기록한다. 일반 절차 예외를 통과하면 최종 후보 코드는 `GENERAL_PROCEDURE`다. 목적 미감지 경로에서는 키워드 후보 포함 여부를 기록한다. Claim ID는 같은 실행의 적격 Chunk–Claim 대응표로 찾는다.

`events`는 후보 필터 이후의 모호성 및 READY·Generation 재확인 결과를 기록한다. READY 자격을 잃은 후보는 Chunk ID를 남기고, 요청 전체의 모호성·Generation 변경은 Chunk를 비워 둔다. Snapshot 단계의 최종 상태는 `productStatus`에 기록한다. `STALE`만으로 개별 승인 철회나 판본 변경을 단정할 수 없다. 비교 검색이나 구체화가 후속 후보를 바꿀 수 있으므로 RRF 단계에서 탈락한 후보를 최종 응답의 탈락과 동일시하지 않는다.

후속 ablation은 격리 환경의 개발 문항에서만 수행한다. 동일한 적격 집합·질문·RRF 순위를 기준으로 금액 표현, 숫자 요구, 방법과 효과, 복수 대상, 키워드 확인을 한 조건씩 가상 변경한다. 최초 탈락 사유는 실험 대상 선택에 쓰고, 효과는 대조 실행에서 측정한다. 날짜·기관 번호를 금액으로 채택하거나 다른 상품 근거를 노출하는지 부정 사례로 먼저 확인한다. 개발 결과가 유효할 때 기존 문항 회귀와 잠근 Holdout 평가로 진행한다.
