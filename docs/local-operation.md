# 금융도우미 로컬 실행과 점검

Windows의 PowerShell 7.6에서 확인했다. Backend와 Frontend 저장소를 같은 상위 폴더에 둔다. 업무 서비스는 PostgreSQL 5432, KURE 8091, Backend 8080, Frontend 3000을 사용한다. Docker 검증용 포트는 각각 15483, 내부 전용, 18080, 13000이다.

## 준비

- 이 프로젝트에서 사용한 도구는 JDK 21, Gradle Wrapper 9.5.1, PostgreSQL 18.6, Python 3.13, Node 24와 npm이다. Docker 경로에는 Linux 엔진과 Compose가 필요하다.
- Backend 루트에서 `.\gradlew.bat bootJar`로 JAR을 만든다. Python 환경에 `python -m pip install -r retrieval_runtime/requirements.txt`로 의존성을 준비한다. 첫 설치에는 패키지와 모델 다운로드가 필요하다. 이미 구성된 업무 환경에서는 설치 단계를 건너뛴다.
- KURE 모델은 `nlpai-lab/KURE-v2`의 `3431f86d399d666083890dbb882aced6708873bc` 리비전을 사용한다. 모델 가중치, 업무 DB, PLAID 세대 파일은 서로 다른 복구 대상이다.
- DB 접속 설정 `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`와 OAuth 공급자 설정은 기존 로컬 환경에서 준비한다. 키·비밀번호·환경 전체를 로그나 Git에 복사하지 않는다. 일반 사용자 AI는 비활성 상태다.

새 PC에서 빈 설치를 확인하려면 아래 Docker 절차에서 새 검증 볼륨과 `FH_VERIFY_DB=fh_verify_empty`를 사용한다. PostgreSQL이 처음 시작할 때 검증용 역할과 DB를 만들고 Backend 기동 때 Flyway가 B83을 적용한다. 모델 캐시의 지정 리비전은 미리 준비해야 한다. 빈 DB에는 게시 문서가 없으므로 검색 데이터까지 복구하려면 [게시 후 백업 복구 절차](../scripts/evaluation/published-snapshot-recovery.md)를 사용한다. 기존 V83 업무 DB를 사용하는 PC에서는 아래 재기동 절차부터 시작한다. Windows에 PostgreSQL·Java·Python·Node를 처음 설치하는 전 과정은 새 PC 실측 대상이다.

## 업무 서비스 재기동

각 서비스를 별도 터미널에서 실행한다. 먼저 `Get-Service postgresql*`와 `pg_isready -h 127.0.0.1 -p 5432 -d financial_helper`로 기존 서비스의 준비를 확인한다. 중지돼 있으면 해당 PostgreSQL Windows 서비스 이름을 확인하고 관리자 PowerShell에서 `Start-Service`로 시작한다. 이미 초기화된 데이터 디렉터리에 `initdb`를 실행하지 않는다.

Backend 루트의 첫 번째 터미널에서 기존 세대와 모델 디렉터리를 확인한다.

```powershell
$env:KURE_MODEL_PATH = (Resolve-Path "$env:USERPROFILE/.cache/huggingface/hub/models--nlpai-lab--KURE-v2/snapshots/3431f86d399d666083890dbb882aced6708873bc").Path
$env:HF_HUB_OFFLINE = '1'
python -m retrieval_runtime.runtime --host 127.0.0.1 --port 8091 --index-root (Resolve-Path var/retrieval-indexes).Path
```

두 번째 터미널에서도 Backend 루트를 사용한다. 아래는 게시된 업무 DB의 **점검용 기동**이다. 기존 스키마를 검증하고 자동 문서 갱신을 정지한 상태에서 시작한다.

```powershell
$env:KURE_RUNTIME_ENABLED = 'true'
$env:KURE_RUNTIME_ENDPOINT = 'http://127.0.0.1:8091'
$env:FRONTEND_ORIGIN = 'http://localhost:3000'
$env:RAG_ENABLED = 'false'
$jar = @(Get-ChildItem build/libs/*.jar | Where-Object Name -NotLike '*-plain.jar')
if ($jar.Count -ne 1) { throw '실행할 Backend JAR을 확인하세요' }
java -jar $jar[0].FullName --spring.profiles.active=local --server.address=127.0.0.1 --server.port=8080 --spring.flyway.enabled=false --spring.jpa.hibernate.ddl-auto=validate --app.managed-documents.check-cron=-
```

세 번째 터미널은 Frontend 루트에서 실행한다. 신규 설치 때는 `npm ci`가 필요하다. `NEXT_PUBLIC_API_BASE_URL`은 빌드 때 반영되므로 기존 업무 주소로 빌드한 산출물이 있으면 마지막 명령만 실행한다.

```powershell
$env:NEXT_PUBLIC_API_BASE_URL = 'http://localhost:8080/api/v1'
npm run build -- --webpack
npm run start -- -H 127.0.0.1 -p 3000
```

[공식문서](http://localhost:3000/official-documents)와 [일반 검색](http://localhost:3000/official-search)을 연다. KURE의 `/v1/health`, Backend의 `/health/readiness`를 먼저 확인한다. 로그인 시 Frontend 주소의 호스트를 OAuth 설정과 일치시키고 브라우저에서 직접 로그인한다.

종료할 때 문서 등록·갱신 작업이 끝났는지 확인하고 Frontend → Backend → KURE 순서로 각 터미널에서 Ctrl+C를 누른다. Windows의 PostgreSQL 서비스는 다른 애플리케이션도 쓸 수 있으므로 일괄 종료하지 않는다. 포트 충돌 시 리스너의 실행 위치를 먼저 확인한다. 인덱스 읽기가 실패하면 모델 리비전·세대 UUID·인덱스 경로부터 대조한다. [백업 및 독립 복원 절차](../scripts/evaluation/published-snapshot-recovery.md)에 따라 복제본에서 복구를 확인한다.

## Docker 격리 환경

Backend 루트의 `compose.verify.yaml`을 사용한다. Compose 프로젝트명은 `fh-v83-verify`다. 검증용 DB와 인덱스는 전용 named volume에 둔다. 호스트 모델 캐시만 읽기 전용으로 연결한다. Frontend 이미지에는 격리 Backend 주소가 들어간다. 업무 자격 증명을 DB 암호에 재사용하지 않는다.

현재 PC에서 검증용 설정 파일은 Git·Docker 대상에서 제외된 `var/stack-verify-local/verify.env`에 있다. 빈 환경에 만들 때에는 별도의 임의 암호 `FH_VERIFY_PASSWORD`와 모델 리비전의 `snapshots` 상위 캐시 경로 `FH_VERIFY_MODEL_DIR`를 설정한다. DB 선택은 `FH_VERIFY_DB`, 실계정 시험은 `FH_VERIFY_NAVER`로 구분한다. 기존 볼륨을 다시 시작할 때 이 파일을 재생성하지 않는다.

```powershell
$stack = @('--context','desktop-linux','compose','--env-file','var/stack-verify-local/verify.env','-f','compose.verify.yaml')
docker @stack config -q
docker @stack up -d --build --wait
docker @stack ps
```

기동 후에는 브라우저에서 문서 제목 하나를 골라 일반 검색 결과의 제목·링크·발췌문을 확인한다. 게시 후 백업을 복원한 이 PC에서는 다음 명령으로 공개 문서와 상담용 문서 목록, 8건의 제목 검색, 32개 인덱스 구성원, 활성 세대 파일의 해시도 검사할 수 있다.

```powershell
$env:FH_VERIFIED_BACKUP = (Resolve-Path var/private-db-backups/20261229T063041Z).Path
python -X utf8 scripts/local/check_compose_stack.py
docker @stack stop
# 다음에 같은 컨테이너와 볼륨으로 다시 시작할 때
docker @stack up -d --no-build --wait
```

Docker Desktop을 켜도 엔진이 준비되기까지 시간이 걸릴 수 있다. `docker --context desktop-linux version`에서 Server가 응답하는지 확인한다. 기동이 지연되면 `docker @stack ps -a`로 최초 실패한 서비스를 찾는다. DB는 PostgreSQL 준비, KURE는 로컬 모델 로딩, Backend는 DB 접속, Frontend는 공식문서 페이지 응답을 검사한다. 전체 검색 가능 여부는 Backend의 `/health/readiness`에서 KURE가 READY인지와 실제 검색으로 확인한다. 모델 디렉터리의 `snapshots`와 가중치 파일이 있는지 확인한 뒤 재시작한다.

네이버 시험은 격리 Backend에 등록된 `http://localhost:18080/api/v1/auth/naver/callback`을 사용한다. 기존 등록 주소를 유지한 채 필요할 때만 해당 주소를 추가한다. 같은 시크릿 창에서 [네이버 시작](http://localhost:18080/api/v1/auth/naver/start)으로 로그인하고 [보관함](http://localhost:13000/account)을 연다. 콜백 URL의 코드, 세션 쿠키와 로그인 정보를 공유하지 않는다.

브라우저 주소는 [격리 공식문서](http://localhost:13000/official-documents)다. 빈 DB의 B83 설치만으로 게시 문서가 생기지는 않는다. 기존 검증 DB를 다시 쓰려면 같은 프로젝트·볼륨·DB명과 해당 활성 세대가 든 인덱스 볼륨을 사용한다. `down -v`나 전역 prune은 사용하지 않는다.

### 게시 후 백업에서 격리 인덱스를 처음 복구할 때

DB 복제본이 가리키는 세대 UUID를 먼저 백업 영수증과 대조한다. 아래는 이 PC의 게시 후 백업을 **빈 격리 볼륨**에 넣는 예다. 원본 폴더는 읽기 전용으로 연결한다. PLAID는 샤드의 수정 시각도 확인하므로 복사할 때 `cp -a`로 보존한다. 일반 파일 복사를 사용한 시험에서는 첫 검색 후 `merged_codes.manifest.json`과 `merged_residuals.manifest.json`의 mtime 기록이 바뀌었다.

```powershell
$gen = '84d167f5-fcdc-4bc8-afc0-eb56a015dc6e'
$archive = (Resolve-Path "var/private-db-backups/20261229T063041Z/indexes/$gen").Path
$volume = 'fh-v83-verify_indexes'
docker @stack create --no-build kure
if ($LASTEXITCODE) { throw '격리 KURE 컨테이너 생성 실패' }
if ((docker --context desktop-linux volume inspect $volume --format '{{index .Labels "com.docker.compose.project"}}') -ne 'fh-v83-verify') { throw '격리 볼륨을 확인하세요' }
docker @stack stop kure
if ($LASTEXITCODE) { throw '격리 KURE 정지 실패' }
docker --context desktop-linux run --rm --network none --mount "type=bind,src=$archive,dst=/archive,readonly" --mount "type=volume,src=$volume,dst=/indexes" --entrypoint sh postgres:18.6 -ec 'test -z "$(ls -A /indexes)" && cp -a /archive "/indexes/$1"' sh $gen
if ($LASTEXITCODE) { throw '볼륨이 비어 있는지와 복구 경로를 확인하세요' }
docker @stack up -d --no-build --wait
```

## 재부팅 전후 기록

재부팅 전에는 열린 관리자 작업을 마치고 현재 DB 버전·게시 수·세대와 모델 경로를 기록한다. 이번 점검의 부팅 시각은 2026-12-29 14:36:28 KST이며 비교 기록은 `var/stack-verify-local/pre-reboot.json`이다. 확인한 업무 기준은 V83, 계정·OAuth 연결·활성 관리자 각 1건, 전체 21판본·149 Chunk, 게시 8판본·32 Chunk, 세대 `84d167f5-fcdc-4bc8-afc0-eb56a015dc6e`다. 활성 인덱스 파일을 게시 후 백업의 SHA-256과 대조했다. 재부팅은 사용자가 수행한다. 다음 부팅에서는 먼저 Windows PostgreSQL 준비를 확인하고 위 순서로 서버를 시작한다. 계정·OAuth 연결·관리자 권한 건수, Migration 이력, 활성 세대와 파일 해시, 목록 8건, 실제 검색 결과를 확인한 시점에만 재부팅 검증을 완료로 기록한다.

업무 DB를 점검할 때는 포트 5432와 DB 이름을 명시한다. `psql -X -h 127.0.0.1 -p 5432 -U $env:DB_USERNAME -d financial_helper`로 접속한 뒤 아래 읽기 전용 SQL을 실행한다. 개인 식별자나 상담 내용은 조회할 필요가 없다.

```sql
BEGIN TRANSACTION READ ONLY;
SELECT current_database(), version, script FROM flyway_schema_history
WHERE success ORDER BY installed_rank DESC LIMIT 1;
SELECT (SELECT count(*) FROM account) AS accounts,
       (SELECT count(*) FROM account_identity) AS identities,
       (SELECT count(*) FROM source_reviewer_grant WHERE revoked_at IS NULL) AS reviewers,
       (SELECT count(*) FROM source_document) AS editions,
       (SELECT count(*) FROM source_chunk) AS chunks,
       (SELECT count(*) FROM public_document_version) AS published,
       (SELECT count(*) FROM document_search_member WHERE index_id=p.active_id) AS members,
       p.active_id FROM document_search_pointer p WHERE singleton;
COMMIT;
```
