# 금융도우미 로컬 실행과 점검

Docker Desktop의 Linux 엔진이 준비되면 PowerShell에서 업무 환경을 시작한다.

```powershell
Set-Location "$env:USERPROFILE\Desktop\dev\financial-helper-backend"
docker --context desktop-linux compose --env-file var/business-local/business.env -f compose.yaml up -d --no-build --wait
```

일상 종료 시에는 같은 디렉터리에서 실행한다.

```powershell
docker --context desktop-linux compose --env-file var/business-local/business.env -f compose.yaml stop
```

업무 웹 주소는 [localhost:13000](http://localhost:13000)이다. Backend는 18080을 사용하고 PostgreSQL과 KURE는 Compose 내부에서 접근한다. 복구용 네이티브 환경의 포트는 5432·8091·8080·3000이다.

## 업무 Docker 실행

2026-12-30 실제 PC 종료·부팅 후 사용자가 위 시작 명령을 직접 실행했다. 시작 전 네 컨테이너의 `Exited (255)`는 사용자 관찰이다. 시작 후에는 부팅 전에 생성된 네 컨테이너가 모두 healthy였고 V83·게시 13판본·44 Chunk·PLAID 기존 파일 21개의 해시와 대표 공개 검색 4건이 유지됐다. 종료 코드만 보고 볼륨을 초기화하거나 다시 등록할 필요는 없다. 아래 점검으로 현재 상태를 확인한다.

Backend와 Frontend 저장소를 같은 상위 폴더에 둔다. 이 PC에서는 Docker Desktop의 Linux 엔진을 시작한 뒤 PowerShell에서 아래 명령을 사용한다. 업무 프로젝트는 `fh-business`이고 네이티브 서비스와 예행용 `fh-final13`은 중지해 둔다. 특히 예행 스택은 같은 웹 포트를 사용한다.

```powershell
Set-Location "$env:USERPROFILE\Desktop\dev\financial-helper-backend"
docker --context desktop-linux version
$stack = @('--context','desktop-linux','compose','--env-file','var/business-local/business.env','-f','compose.yaml')
docker @stack config -q
docker @stack up -d --no-build --wait
docker @stack ps
(Invoke-RestMethod 'http://localhost:18080/health/readiness').dependencies
```

브라우저에서 [금융도우미](http://localhost:13000)와 [공식문서 목록](http://localhost:13000/official-documents)을 연다. 정상 상태는 네 서비스 healthy, DB UP, KURE READY, OpenAI DISABLED다. 종료는 `docker @stack stop`이다. PC 재부팅 후에도 Docker Desktop이 준비되면 위 시작 절차를 사용한다. 같은 프로젝트명·볼륨·모델 리비전에서는 재등록이나 재임베딩이 필요 없다. 볼륨 삭제 옵션을 사용하지 않는다.

**처음 설치하는 개발자**는 [환경설정 예시](business-compose.env.example)를 Git 제외 경로 `var/business-local/business.env`에 복사한다. 최초 설치 때만 서로 다른 DB 암호 두 개를 정하고, 필요한 OAuth 공급자를 켜서 자기 앱의 ID와 비밀을 설정한다. Callback은 `http://localhost:18080/api/v1/auth/kakao/callback`, `http://localhost:18080/api/v1/auth/naver/callback`이다. API 키가 없어도 문서 검색이 가능하다. 앱은 일반 DB 역할을 사용하고 PostgreSQL 초기화 역할은 복원·관리용이다. 비밀 설정을 포함하는 전체 Compose 출력은 공유하지 않는다.

최초 설치 순서는 `docker @stack build`, `docker @stack create --no-build db kure`, 고정 KURE 모델 복사, `docker @stack up -d --no-build --wait`이다. CPU 모델 리비전을 아래 디렉터리에 준비한 경우, 빈 업무 모델 볼륨에 한 번만 복사한다.

```powershell
$cache = (Resolve-Path "$env:USERPROFILE\.cache\huggingface\hub\models--nlpai-lab--KURE-v2").Path
docker --context desktop-linux run --rm --network none --mount "type=bind,source=$cache,target=/src,readonly" --mount type=volume,source=fh-business_model,target=/dst postgres:18.6 sh -ec 'r=snapshots/3431f86d399d666083890dbb882aced6708873bc; test -d /src/$r; test ! -e /dst/$r; mkdir -p /dst/snapshots; cp -aL /src/$r /dst/snapshots/; cd /src/$r; find -L . -type f -exec sha256sum {} + | (cd /dst/$r; sha256sum -c --quiet)'
```

빈 DB의 최초 기동은 Flyway B83 경로다. 본인 OAuth 계정에만 문서 관리자 권한을 부여하고 아래 관리자 절차로 판본을 검토해 게시한다. 이 PC의 업무 전환은 별도로 검증한 V83 스냅샷을 복원한 경로다. `fh-business_pg`, `fh-business_indexes`, `fh-business_model` 및 비공개 설정을 보존한다. 업무 모델 볼륨은 실행 중 읽기 전용이다.

최초 설치 예행은 두 저장소의 커밋된 소스와 이 업무 Compose 구성으로 별도 이미지를 빌드했다. 개인 업무 DB·인덱스 없이 새 PostgreSQL 볼륨으로 시작했고, 고정 모델만 읽기 전용으로 재사용했다. Flyway가 84개 파일을 검증한 뒤 `B83__baseline_schema.sql` 한 건만 적용했고 계정·공식문서는 각각 0건이었다. 실제 업무 환경에서 일상 시작 명령을 다시 실행했을 때 기존 컨테이너 ID 4개가 그대로 유지됐다. 이 PC를 Docker 업무 전환 뒤 물리적으로 재부팅한 시험은 아직 남아 있다.

**기동 실패 시** `docker @stack ps -a`로 첫 실패 서비스를 확인한다. DB 암호·역할은 볼륨 생성 당시 설정과 같아야 한다. KURE는 고정 리비전의 파일, Backend는 DB와 인덱스의 같은 활성 세대, Frontend는 13000·18080 포트와 OAuth Callback을 확인한다. Docker에 쓰기 시작한 후에는 두 DB의 차이를 보존하고 복구 승인을 받을 때까지 네이티브 앱을 다시 열지 않는다.

## 준비

- 이 프로젝트에서 사용한 도구는 JDK 21, Gradle Wrapper 9.5.1, PostgreSQL 18.6, Python 3.13, Node 24와 npm이다. Docker 경로에는 Linux 엔진과 Compose가 필요하다.
- Backend 루트에서 `.\gradlew.bat bootJar`로 JAR을 만든다. Python 환경에 `python -m pip install -r retrieval_runtime/requirements.txt`로 의존성을 준비한다. 첫 설치에는 패키지와 모델 다운로드가 필요하다. 이미 구성된 업무 환경에서는 설치 단계를 건너뛴다.
- KURE 모델은 `nlpai-lab/KURE-v2`의 `3431f86d399d666083890dbb882aced6708873bc` 리비전을 사용한다. 모델 가중치, 업무 DB, PLAID 세대 파일은 서로 다른 복구 대상이다.
- DB 접속 설정 `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`와 OAuth 공급자 설정은 기존 로컬 환경에서 준비한다. 키·비밀번호·환경 전체를 로그나 Git에 복사하지 않는다. 일반 사용자 AI는 비활성 상태다.

새 PC에서 빈 설치를 확인하려면 아래 Docker 절차에서 새 검증 볼륨과 `FH_VERIFY_DB=fh_verify_empty`를 사용한다. PostgreSQL이 처음 시작할 때 검증용 역할과 DB를 만들고 Backend 기동 때 Flyway가 B83을 적용한다. 모델 캐시의 지정 리비전은 미리 준비해야 한다. 빈 DB에는 게시 문서가 없으므로 검색 데이터까지 복구하려면 [게시 후 백업 복구 절차](../scripts/evaluation/published-snapshot-recovery.md)를 사용한다. 기존 V83 업무 DB를 사용하는 PC에서는 아래 재기동 절차부터 시작한다. Windows에 PostgreSQL·Java·Python·Node를 처음 설치하는 전 과정은 새 PC 실측 대상이다.

## 네이티브 복구 대안 — 게시 후 PC 재부팅 검증 기록

아래는 전환 전 Windows PostgreSQL 서비스를 대상으로 한 복구 기록이다. 네이티브 DB는 전환 시점의 보존본이며 Docker의 새 쓰기를 반영하지 않는다. 복귀가 결정된 뒤 Windows PowerShell 창 세 개에서 기존 게시본과 로컬 모델을 사용한다.

**재부팅 전**에는 진행 중인 관리자 작업을 마치고 격리 Compose를 정지한다. 직접 시작한 네이티브 서버는 Frontend → Backend → KURE 순서로 각 창에서 Ctrl+C를 눌러 끝낸다. Windows 서비스 `postgresql-x64-18`은 자동 시작이다. Windows의 정상적인 ‘다시 시작’을 사용한다. 이미 종료된 서버는 그대로 둔다.

**재부팅 후 첫 번째 창 — PostgreSQL 확인과 KURE 실행**

```powershell
Set-Location "$env:USERPROFILE\Desktop\dev\financial-helper-backend"
Get-Service -Name postgresql-x64-18
pg_isready.exe -h 127.0.0.1 -p 5432 -d financial_helper
.\scripts\local\start-reboot-check.ps1 -Service Kure
```

PostgreSQL이 `Running`, `accepting connections` 상태인지 확인한 후 마지막 줄을 실행한다. 이 창은 열어 둔다. PostgreSQL 서비스가 중지돼 있다면 관리자 PowerShell에서 `Start-Service -Name postgresql-x64-18`로 기존 서비스를 시작한 후 같은 준비 검사를 한다.

**두 번째 창 — 모델 준비 확인과 Backend 실행**

아래 도우미는 빌드한 JAR을 SHA-256별로 `var/native-runtime`에 복사하고 해시를 검사한 뒤 기동한다. 업무 서버 실행 중 `bootJar`로 새 JAR을 만든 뒤에도 8080의 JVM이 원래 해시의 파일을 사용하고 DB·KURE가 준비 상태인 것을 확인했다. 새 빌드를 적용할 때는 Backend 창에서 정상 종료한 뒤 같은 도우미로 다시 시작한다. 실행 중인 복사본은 보존한다.

```powershell
Set-Location "$env:USERPROFILE\Desktop\dev\financial-helper-backend"
(Invoke-RestMethod 'http://127.0.0.1:8091/v1/health' -TimeoutSec 120).dependenciesAvailable
.\scripts\local\start-reboot-check.ps1 -Service Backend
```

첫 조회 때 로컬 가중치를 읽는 데 시간이 걸릴 수 있다. `True`를 확인하고 Backend를 시작한다. 도우미는 기존 8080용 JAR과 업무 DB 환경변수를 사용하며, Hibernate 스키마 검증·Flyway 미실행·문서 자동 갱신 중지·AI 비활성으로 이 점검을 수행한다. 제품 스케줄 기본값은 서울 03시다.

**세 번째 창 — Backend 준비 확인과 Frontend 실행**

```powershell
Set-Location "$env:USERPROFILE\Desktop\dev\financial-helper-backend"
(Invoke-RestMethod 'http://localhost:8080/health/readiness' -TimeoutSec 60).dependencies
.\scripts\local\start-reboot-check.ps1 -Service Frontend
```

`database=UP`, `kure=READY`, `openai=DISABLED`를 확인한 뒤 마지막 줄을 실행한다. 도우미가 형제 폴더 `financial-helper-frontend`로 이동해 미리 빌드한 Next 서버를 기동한다. 브라우저에서 [메인](http://localhost:3000/), [공식문서](http://localhost:3000/official-documents), [일반 검색](http://localhost:3000/official-search)을 연다. 공식문서 목록에서 고른 제목을 검색해 해당 원문 링크와 발췌문이 표시되는지 확인한다.

**자동 갱신을 허용하는 일상 실행.** Backend 기동 명령에 `-EnableDocumentRefresh`를 추가하면 점검용 비활성 지정을 생략한다. 기본 예약은 서울 03시다. DB와 KURE가 준비되면 서비스 시작 시 가장 최근 03시 이후의 확인 여부를 문서별로 점검한다. 며칠간 전원이 꺼져 있었어도 최신 원문을 한 번 확인한다. 원문·권리의 변경이 있으면 실제 문서 관리 상태가 바뀔 수 있다. 읽기 전용 재부팅 점검에는 기존 명령을 사용한다. 이미 실행 중인 서버에 옵션이 소급 적용되지는 않는다.

### 기동 문제 확인

- 포트가 이미 사용 중이면 `Get-NetTCPConnection -State Listen -LocalPort 3000,8080,8091`로 소유 PID를 확인한다. 정상 실행 중인 서버는 그대로 사용한다.
- Backend가 DB 설정 오류를 내면 기존 Windows 사용자/시스템 환경변수 `DB_URL`·`DB_USERNAME`·`DB_PASSWORD`가 새 터미널에 전달됐는지 확인한다. 값 전체를 화면에 출력할 필요가 없다.
- 모델 준비가 실패하면 로컬 모델 리비전과 `var/retrieval-indexes`를 확인한다. 신규 등록이나 재임베딩은 복구 시험에 필요하지 않다. [게시 후 백업 및 복구 절차](../scripts/evaluation/published-snapshot-recovery.md)
- Frontend는 이 PC의 기존 `.next/BUILD_ID`를 재사용한다. 빌드가 필요한 경우에만 Frontend 폴더에서 `$env:NEXT_PUBLIC_API_BASE_URL='http://localhost:8080/api/v1'`을 설정한 후 `npm.cmd run build -- --webpack`을 실행한다. 과거 삭제한 페이지를 가리킨 `.next/dev/types/validator.ts` 오류는 미사용 생성 타입 폴더를 보관한 후 빌드하여 해결했다. 기존 백업과 업무 데이터는 정리 대상에서 제외한다.

## Docker 격리 환경

**실행 파일 확인.** Backend 이미지는 빌드 결과를 이미지 안의 `/app/app.jar`에 복사한다. 호스트의 `build/libs` 또는 JAR을 이 경로에 마운트하지 않는다. 이미지 갱신을 검증할 때는 기존 컨테이너의 종료·재시작에서 JAR 해시가 같은지, 새 이미지로 Backend를 재생성한 뒤 준비 상태와 실제 검색이 정상인지 각각 확인한다. 기존 DB·인덱스 볼륨을 재사용한다. 12월 29일 기존 검증 이미지를 네트워크·업무 볼륨 없이 두 번 시작했을 때 JAR SHA-256은 두 번 모두 `025bbcf79f0e2819661cfedebd29a8bcc4e4cbc20e13ad9fac70e5a55b19bf87`이었다. 이 점검은 실행 파일 재사용에 한정했다.

Backend 루트의 `compose.verify.yaml`을 사용한다. Compose 프로젝트명은 `fh-v83-verify`다. 검증용 DB와 인덱스는 전용 named volume에 둔다. 호스트 모델 캐시만 읽기 전용으로 연결한다. Frontend 이미지에는 격리 Backend 주소가 들어간다. 업무 자격 증명을 DB 암호에 재사용하지 않는다.

현재 PC에서 검증용 설정 파일은 Git·Docker 대상에서 제외된 `var/stack-verify-local/verify.env`에 있다. 빈 환경에 만들 때에는 별도의 임의 암호 `FH_VERIFY_PASSWORD`와 모델 리비전의 `snapshots` 상위 캐시 경로 `FH_VERIFY_MODEL_DIR`를 설정한다. DB 선택은 `FH_VERIFY_DB`, 실계정 시험은 `FH_VERIFY_NAVER`로 구분한다. 기존 볼륨을 다시 시작할 때 이 파일을 재생성하지 않는다.

```powershell
$stack = @('--context','desktop-linux','compose','--env-file','var/stack-verify-local/verify.env','-f','compose.verify.yaml')
docker @stack config -q
docker @stack up -d --no-build --wait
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

새 이미지가 필요한 최초 설치에서는 Backend·Frontend·KURE 빌드와 PostgreSQL 이미지 준비가 선행된다. 위 명령은 이 PC에 검증된 이미지와 볼륨이 남아 있는 상태에서 재기동할 때 사용한다. Docker Desktop을 켜도 엔진이 준비되기까지 시간이 걸릴 수 있다. `docker --context desktop-linux version`에서 Server가 응답하는지 확인한다. 기동이 지연되면 `docker @stack ps -a`로 최초 실패한 서비스를 찾는다. DB는 PostgreSQL 준비, KURE는 로컬 모델 로딩, Backend는 DB 접속, Frontend는 공식문서 페이지 응답을 검사한다. 전체 검색 가능 여부는 Backend의 `/health/readiness`에서 KURE가 READY인지와 실제 검색으로 확인한다. 모델 디렉터리의 `snapshots`와 가중치 파일이 있는지 확인한 뒤 재시작한다.

네이버 시험은 격리 Backend에 등록된 `http://localhost:18080/api/v1/auth/naver/callback`을 사용한다. 기존 등록 주소를 유지한 채 필요할 때만 해당 주소를 추가한다. 같은 시크릿 창에서 [네이버 시작](http://localhost:18080/api/v1/auth/naver/start)으로 로그인하고 [보관함](http://localhost:13000/account)을 연다. 콜백 URL의 코드, 세션 쿠키와 로그인 정보를 공유하지 않는다.

**로그인 버튼이 계속 대기할 때.** 로그인 페이지의 두 버튼은 브라우저가 Backend의 `/api/v1/auth/{provider}/start`로 직접 이동하는 링크다. 기존 Network 기록에서 시작 요청 자체와 그 뒤의 공급자 이동·콜백을 구분한다. 시작 요청의 시각, 포트, HTTP 상태, Timing의 `Request sent`·`Waiting for server response` 유무를 본다. `Stalled`와 임시 헤더만으로는 Backend 수신을 확인할 수 없다. 같은 시각 서버 접근 기록이 있으면 메서드·경로·상태만 대조한다. 상태 행은 콜백에서 소비되고 만료 정리도 있으므로 나중에 0건인 것은 미도착 증거가 아니다. [Chrome Timing 설명](https://developer.chrome.com/docs/devtools/network/reference/#timing-explanation)

업무 DB를 읽기 전용으로 조사할 때는 기존 탭을 재시도하지 않고 세션·공식문서 조회로 연결을 확인한다. 시작 URL에 GET 또는 HEAD를 보내는 것만으로도 일회용 로그인 상태가 생성될 수 있다. 동일 조건의 직접 주소·버튼, 일반·시크릿, 모바일 화면 비교는 별도 포트와 임시 DB에서 수행한다. 진단 자료는 경로와 시간만 남기고 쿼리 문자열·쿠키·원본 HAR은 공유하지 않는다.

브라우저 주소는 [격리 공식문서](http://localhost:13000/official-documents)다. 빈 DB의 B83 설치만으로 게시 문서가 생기지는 않는다. 기존 검증 DB를 다시 쓰려면 같은 프로젝트·볼륨·DB명과 해당 활성 세대가 든 인덱스 볼륨을 사용한다. `down -v`나 전역 prune은 사용하지 않는다.

### Docker Desktop에서 한 명령으로 시작하기

**개인 업무용 구성 후보.** 같은 두 저장소를 나란히 두고 Backend 루트에서 `docs/local-compose.env.example`를 Git 제외 경로 `var/stack-verify-local/local.env`로 복사한다. 새 PostgreSQL 암호와 오프라인 KURE 모델 캐시의 호스트 디렉터리를 입력한다. 최초 설치 전 리비전 `3431f86d399d666083890dbb882aced6708873bc`의 가중치까지 준비한다. 키가 없어도 공개 검색을 기동할 수 있다. 빈 DB에는 관리자 계정·문서가 없으므로 자기 OAuth 계정으로 로그인한 후 해당 계정에만 문서 관리자 권한을 부여하고, [검토된 등록 목록](../scripts/evaluation/local-corpus-expansion.md)의 원문을 관리자 화면에서 다시 검토·게시한다. 다른 사람의 DB 백업은 초기 설치에 필요하지 않다.

```powershell
$localStack = @('--context','desktop-linux','compose','--env-file','var/stack-verify-local/local.env','-f','compose.verify.yaml','-f','compose.local.yaml')
docker @localStack config -q
docker @localStack up --build -d --wait
# 같은 이미지와 볼륨으로 다시 시작
docker @localStack up --no-build -d --wait
docker @localStack stop
```

위 구성의 기본 프로젝트명은 `fh-local`이다. 예행 시에는 `-p fh-local-rehearsal`로 분리한다. 기존 격리 스택과 예행 스택은 같은 호스트 포트를 사용하므로 한 번에 하나만 기동한다. 네이티브의 5432·8080·8091·3000은 별개다. 브라우저는 `http://localhost:13000`, 제공자에 등록할 콜백은 `http://localhost:18080/api/v1/auth/kakao/callback` 및 `http://localhost:18080/api/v1/auth/naver/callback`이다. 자기 앱의 ID·비밀을 비공개 env에서 설정하고 필요한 공급자 플래그만 켠다. 예행 env는 자동 원문 갱신을 끈다. 설정의 `FH_LOCAL_JAVA_OPTS` 지정을 비우면 기본 서울 03시 및 시작 시 누락 확인 경로를 사용한다. 업무 사본의 포트나 볼륨으로 전환하기 전에는 새 스냅샷·독립 복원·복귀 승인이 필요하다.

**개인 AI 비용 정책 후보.** 제품 DB의 `guidance_budget_policy`에 일 600,000,000·월 5,000,000,000 nano-USD, 동시 1턴을 설정할 수 있다. `GuidanceAllowance`는 서울 일자별 최초 3건, 각 세션은 자정 만료와 후속 1회를 적용한다. `GuidanceBudget`은 정책 행을 잠그고 4개 슬롯 합계 $0.15420를 선예약한 뒤 확인된 사용량을 정산한다. 세 상담의 최대 선예약 합계는 $0.46260이다. 월 $5에서 매번 최대액을 소진하면 32건이며 실측 지출이나 보장 이용 횟수를 뜻하지 않는다. 잔여 예산·동시 점유·미확인 비용에 따라 먼저 거절될 수 있다.

신규 설치 시 Compose의 AI 기본값은 비활성이며 키 없이 공식문서를 검색할 수 있다. 개인 운영을 승인한 뒤 수정 버전의 Backend 이미지를 사용한다. 비공개 로컬 환경에 본인의 `FH_BUSINESS_OPENAI_API_KEY`와 `FH_BUSINESS_AI_ENABLED=true`를 함께 설정한다. 이 플래그는 모델 사용과 사용자 상담 접수를 함께 켠다. 제품의 외부 전송 주소는 `https://api.openai.com/v1/responses`이며, 공식 입력 계수는 같은 주소 뒤의 `/input_tokens`를 사용한다. 계정·이용권·일/월 예산·동시 턴과 상담당 선예약 검사를 통과해야 상담이 시작된다. 키를 Git이나 실행 로그에 기록하지 않는다. 기존 업무 스택의 비공개 설정과 예산은 별도 결정 전까지 유지한다.

Docker Desktop의 Linux 엔진이 준비되고 이 PC의 검증용 이미지·모델 캐시·복원 볼륨·비공개 env 파일이 있으면 Backend 루트에서 아래 한 줄로 기존 네 서비스를 시작한다. 첫 설치 및 업무 데이터 이전은 별도 작업이다.

```powershell
docker --context desktop-linux compose --env-file var/stack-verify-local/verify.env -f compose.verify.yaml up -d --no-build --wait
```

**업무 환경 선택안.** 지금은 네이티브를 업무 원본으로, 위 Compose를 격리 실행용으로 유지한다. 최종 정리에서 기존 서비스 정의·의존성·헬스체크를 재사용한다. 사용자가 Docker를 일상 업무 환경으로 선택할 때만 다음 순서로 전환을 승인받는다.

1. 네이티브 쓰기와 갱신을 중지하고 진행 중인 작업이 없는지 확인한다. 같은 기준점의 PostgreSQL 덤프·역할/권한 요건·Flyway 지문·활성 세대 영수증과 파일 해시를 확보한다. 현재 C: 단독 보관의 물리 디스크 위험을 기록한다.
2. 격리 시험 볼륨과 구분되는 **업무 전용 프로젝트·DB 볼륨·인덱스 볼륨**을 준비한다. 새 DB에 실제 소유권·권한·기존 V83 이력을 복원하고, 세션 보존/만료 방침을 확정한다. 네이버 시험 계정이 있는 검증 DB는 업무 원본으로 사용할 수 없다. PLAID는 수정 시각까지 보존해 복사하고 모델 캐시는 읽기 전용으로 연결한다.
3. 예행 포트에서 테이블 지문·FK·관리자 권한·비용 원장·최종 게시 13판본/44 Chunk·세대 파일 해시·문서 목록·검색을 대조한다. 배포용 Frontend API 주소, 브라우저 origin, 쿠키, 카카오·네이버 callback과 성공 주소를 일치시키고 기존 등록은 보존한다. DB를 외부에 노출할 필요가 없으면 컨테이너 네트워크 안에서 연결한다. 설정·비밀값은 이미지 및 Git 밖에 둔다.
4. 별도 승인 후 네이티브 포트·스케줄러를 정지한 상태에서 Docker만 업무 쓰기를 받도록 전환한다. 준비 상태·재기동·백업 복구·인증·실제 검색을 확인한 뒤 쓰기를 연다. 전환 전 검증 실패 시 원래 네이티브 볼륨과 세대로 복귀한다. Docker에 새 업무 쓰기가 발생한 뒤에는 양쪽 쓰기를 멈추고 변경분과 최신 백업을 대조한 후 복구 승인을 받는다. 네이티브 원본·백업은 보존한다.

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

2026-12-29 Windows 부팅 시각이 14:36:28에서 18:13:35 KST로 바뀌었다. 사용자가 가이드로 직접 서버를 시작하고 공식문서와 일반 검색 화면을 확인했다. 부팅 전후 기록은 Backend의 `var/stack-verify-local/before-owner-manual-start.json`과 `after-owner-manual-start.json`에 있다.

- 업무 DB의 V1~V83 성공 이력·파일 체크섬 83/83, 계정·권한·문서·비용 등 11개 테이블 지문이 일치했다. 기존 카카오 계정·OAuth 연결·활성 관리자 권한 각 1건, 전체 21판본·149 Chunk, 공개 및 상담 적격 8판본·32 Chunk, FK 고아 0건을 확인했다.
- 활성 세대 `84d167f5-fcdc-4bc8-afc0-eb56a015dc6e`의 DB manifest와 디스크 manifest, 구성원 32개 ID가 일치했다. 검색 후 파일 21개의 크기와 SHA-256은 전부 재부팅 전과 같았다. 이때 `merged_codes`·`merged_residuals`의 배열과 보조 manifest 총 4개는 수정 시각만 갱신됐다. 복구 확인에는 시각과 함께 세대·구성원·내용 지문을 사용한다.
- 로컬 KURE의 고정 모델 리비전, Backend READY와 AI DISABLED, Frontend 두 화면 HTTP 200을 확인했다. 대표 문서 제목 검색은 게시 문서 3건을 반환했고 대상 문서의 발췌문은 3개였다. 기존 게시·검색 세대를 재사용했다.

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

## Docker 정리 대상 기록 (2026-12-29)

업무 데이터 기준점은 청년 재무상담 게시로 **전체 22판본·151 Chunk, 공개 9판본·34 Chunk**가 됐다. 위 PC 재부팅 검증은 21판본·149 Chunk 시점의 기록이다. 9판본 게시 후 DB·활성 인덱스·고정 모델의 새 백업과 독립 복원을 마쳤다. Docker 예행에서 확인된 비공개 FTS 생성값 차이와 복귀 조건은 [새 백업 영수증 요약](../scripts/evaluation/published-snapshot-recovery.md)에 기록했다. 실제 이전 시점에는 업무 쓰기를 중단하고 새 기준점으로 다시 대조한다.

Linux 엔진에서 컨테이너 10개가 모두 정지 상태였다. 이번 조사에서 삭제한 컨테이너·이미지·볼륨은 없고 회수 용량은 **0 B**다. 업무 전환과 독립 복구가 끝나면 아래 이름·연결 상태를 다시 확인한다.

| 구분 | 리소스와 판단 |
|---|---|
| 유지 | `fh-v83-verify-backend-1`, `fh-v83-verify-frontend-1`, `fh-v83-verify-kure-1`, `fh-v83-verify-db-1`은 검증된 전체 스택이다. 대응 이미지 `financial-helper-verify-backend:local`, `financial-helper-verify-frontend:local`, `financial-helper-verify-kure:local`, `postgres:18.6`과 `fh-v83-verify_pg`, `fh-v83-verify_indexes`를 유지한다. KURE 모델은 호스트 바인드 마운트다. |
| 정리 후보 | `fh-o03b-e2e-rfb5282d8c1be`, `fh-o03b-e2e-r4523cbc92bdb`는 과거 E2E 이름의 정지 컨테이너이며 연결 볼륨은 없다. 삭제 전 쓰기 레이어에 유일한 증적이 없는지 확인한다. |
| 백업 필요성 확인 | `fh-v3-restore-20261120-131356`의 볼륨 `43e3adb26f9da9848a7573d912fe99e0d00c2044dd3149d132bfb2b32919773b`, `fh-official-review-mvp`의 `fh-official-review-mvp-data`, `fh-official-local-demo`와 `fh-official-local-demo-port54765-backup`이 공유하는 `fh-official-local-demo-data`를 보존한다. 마지막 두 개는 같은 데이터를 마운트한다. 공용 기반 이미지 `postgres:16-alpine`도 유지한다. |
| 범위 밖 | `apr-product-engineer-assignment-{frontend,backend}:latest` 이미지와 `apr-product-engineer-assignment_dbdata`, `shopping-backend_pgdata`, `secondhand-platform_postgres_data`, `secondhand-platform_redis_data`는 다른 프로젝트다. `mariadb-data`, `mariadb_data`의 소유권은 미확인이다. |

엔진 전체 빌드 캐시 10.66 GB 중 reclaimable 4.521 GB라는 표시는 금융도우미 전용 회수 가능량을 뜻하지 않는다. 이미지 레이어도 공유될 수 있다. 삭제 후 확보 공간은 실제 정리 시점에 전후 차이로 측정한다.

## 공식문서 후보 조사와 등록

관리자는 이 판본이 설명하는 사실을 원문과 같은 범위로 읽을 수 있는지 확인한다. 예를 들어 연도별 공시라면 기준 연도·대상 계약·평균이라는 단서가 추출된 본문에도 남아 있어야 한다. 다른 판본에 있는 신청 절차까지 이 판본에 요구하지 않는다. 검색은 정상 Chunk 전체에서 질문별 근거를 고르고, 상담은 실제 전달된 근거에 한해 답변한다. 게시일만으로 시행을 확인할 수 없거나 원문 도입부와 한정 사례가 상충하면 게시 판단에 그 이유를 남긴다.

‘공식문서’에서 제목 필터를 지우고 페이지별 목록을 복사한다. [일반 ChatGPT 조사 프롬프트](02_공식문서_유지보수_프롬프트.txt)에 붙여 넣으면 코드나 DB를 공유할 필요가 없다. 새 문서의 자동 확인은 금융위원회 제공 정책브리핑 본문을 지원한다. ‘문서 관리’에서 공식 URL을 입력하고 원문 및 본문 미리보기를 대조한다. 시행일·예외·그림 제외 범위·제3자 권리를 확인한 뒤 해당 판본의 게시 승인이 있을 때만 등록한다. 같은 URL에서 새 판본이 나오면 기존 문서 카드에서 갱신한다. 기존 문서의 권리 재심사와 첨부 재수집은 문서 카드에서 수행한다.

이 양식 변경은 Backend와 Frontend를 함께 빌드한 버전에서 사용한다. 이전 업무 서버에서 확인한 11개 주소의 결과 및 제품이 지원하는 이용조건 범위는 [후보별 검토](../scripts/evaluation/local-corpus-expansion.md)에 있다.

## 관리자 화면에서 공식문서 관리

1. ‘공식문서’에서 제목 필터를 지운다. ‘이 페이지 문서 목록 복사’를 누르고 다음 페이지가 있으면 끝까지 반복해 같은 목록에 붙인다. 일반 ChatGPT의 새 대화에 [조사·재검토 프롬프트](02_공식문서_유지보수_프롬프트.txt) 및 이 목록만 전달한다.
2. 기존 문서 관리자 계정으로 로그인해 ‘문서 관리’의 ‘공식문서 URL’에 후보 주소를 넣고 ‘원문의 이용 조건과 본문 확인’을 누른다. 지원하는 금융위원회 정책브리핑의 신규 등록에서는 제목·기관·게시일·본문 이용 근거를 가져온다. 등록자가 따로 입력하는 필드는 URL 하나다.
3. ‘정책브리핑 원문과 비교하기’에서 공식 페이지를 열어 대상·조건·시점·예외와 각주가 본문에 남았는지 확인한다. 제외한 그림·캡션에만 중요한 단서가 있거나 이용권·개인정보 문제가 있으면 멈춘다. ‘미리보기에 원문의 적용 범위와 단서가 보존되었음을 확인했습니다’를 누르고 ‘문서의 이용 조건 및 제3자 저작권을 확인했습니다.’를 선택한 뒤 ‘문서 등록하기’를 한 번 누른다.
4. 수집·검색 반영 중에는 다시 제출하지 않는다. ‘목록 새로 확인’에서 ‘판본 … · 공개 검색 반영됨’과 이용 범위를 확인한다. 공식문서 전체 목록, 일반 검색과 AI 상담의 ‘전체 보기’, 새 자료의 자연어 검색 결과와 원문을 대조한다. 상담용 근거 확인에 유료 답변 생성은 필요하지 않다.

![정책브리핑 URL 입력과 미리보기 버튼](admin-registration-url.jpg)

![업무 관리자 화면에서 본문 대조와 이용권 확인 후 등록 버튼이 활성화된 상태](admin-registration.jpg)

**검사 시점.** 새 URL의 미리보기는 관리자 권한·원문 확인 요청·정규화한 공식 주소와 도메인을 확인한다. 이미 관리 중인 주소를 먼저 검사하고 공식 페이지를 수집해 제공기관·본문 이용표시·제목·게시일·추출 본문과 제외 그림을 검사한다. 추출 후에는 활성 관리 본문의 SHA-256 동일 여부 및 타 공식 도메인의 같은 게시일·정규화 제목 중복을 검사한다. 최종 등록은 권한·체크박스·본문 및 판본 지문을 요구하고 주소 중복을 다시 검사한다. URL 잠금과 행 잠금으로 동시 등록을 직렬화하고 재수집한 원문과 검토본을 대조한다. 본문 중복은 저장 경로에서도 검사한다. 같은 URL의 새 판본은 기존 항목에서 갱신한다.

**검색 세대.** 새 게시 세대를 만들 때는 적격 Chunk 전체의 텍스트를 KURE로 배치 인코딩하고 새 PLAID 인덱스를 만든다. 활성 세대 조회에 사용하는 검색기 캐시는 이전 문서 임베딩의 증분 캐시와 용도가 다르다. 구축 중에는 기존 포인터로 검색하고, 완료 시 현재 판본·권리·세대와 작업 소유권을 다시 확인한 뒤 트랜잭션에서 포인터를 전환한다. 이미 비활성화되거나 권리가 철회된 항목은 이전 인덱스 파일이 남아 있어도 적격성 검사에서 제외된다. DB 포인터 변경과 문서 공개는 함께 커밋한다. 게시 도중 실패를 주입한 [기존 격리 회귀](../scripts/evaluation/consumer-registration-readiness.md)에서 포인터 보존을 확인했다. 이번 실화면 검증에서는 정상 구축과 전환을 관측했다.

**갱신·철회·복구.** 해당 문서의 ‘이용권 검토 및 처리’를 펼친다. ‘목록 새로 확인’은 목록만 갱신한다. 원문을 수동 갱신하려면 근거 URL·확인 사유와 저장·개인정보·제3자 권리를 확인하고, 정책뉴스의 본문 대조를 마친 뒤 ‘원문 다시 수집’을 누른다. 잘못 게시한 문서는 ‘문서 비활성화’ → 확인 창의 ‘비활성화’를 선택한다. 이용 근거가 철회된 경우에는 사유를 기록하고 ‘이용권 철회·보류’ → ‘이용 보류’를 선택한다. 비활성 문서는 ‘비활성·재활성 검토 중인 문서만 보기’에서 ‘재활성 검토 시작’을 누른다. 원문 재수집과 권리 검토 후 실제 허용된 범위만 선택해 ‘선택한 이용 범위 승인’ → ‘이용 승인’, ‘공개 검색에 반영’ → ‘검색 반영’을 진행한다. 보류 상태의 활성 문서는 기존 항목의 이용권 재검토부터 진행한다. 마지막으로 공개·상담용 목록과 검색을 확인한다.

**전체 목록 복사와 가로 목록.** 이번 13판본에서는 첫 페이지에서 10줄, 두 번째에서 3줄을 복사했다. 다음 복사가 이전 클립보드를 덮어쓰므로 매번 ChatGPT 메시지 초안에 먼저 붙여 넣는다. 검색·상담 입력창의 가로 목록은 첫 페이지 10건을 보여준다. 오른쪽으로 넘겨도 다음 페이지를 불러오지는 않는다. 전체 13건은 각각의 ‘전체 보기’에서 확인한다.

**판본 변경·보류를 구분하는 방법.** 본문과 판본 지문이 미리보기 때와 달라지면 다시 미리본다. 권리 보류 후 재수집이 차단된 문서는 기존 판본의 권리부터 다시 확인한다. 새 URL로 나온 후속 발표는 두 원문의 게시일과 실행일을 대조해 별도로 검토한다. 과거 발췌를 보존하기 위해 기존 판본을 삭제할 필요가 없다. 공식 가이드라인의 분류와 예시, 향후 일정 발표만으로 개별 계약의 위법성이나 환급 여부를 결정할 수 없다.

### 검증 범위와 격리 관리자 로그인

업무 환경에서 다크패턴 자료의 등록, 중복 URL 차단, 두 페이지 목록 복사와 검색·상담용 표시를 확인했다. 등록 후의 ‘문서 비활성화’ 확인 창은 업무 화면에서 취소했다. 격리 카카오 관리자 화면에서는 같은 원문을 다시 수집해 ‘원문 확인을 마쳤습니다.’와 판본 1 유지, 마지막 정상 확인 시각 갱신을 확인했다. 비활성화 직후 기존 세대 구성원은 44개였고, 실제 공개·상담용 목록은 각각 12판본, 검색 적격 Chunk는 41개였다. 해지 메뉴를 찾기 어렵게 한 사례를 묻는 같은 질문에서 공개 검색과 상담 직전 근거 모두 대상 URL 0건이었다. 재활성 검토를 시작하고 원문을 다시 확인한 뒤에도 카드는 ‘재활성 검토 중 · 공개 검색 미반영’으로 남았다. 카드가 접히면 다시 열어 해당 판본의 이용 범위를 승인한 뒤 별도로 검색 반영을 실행한다.

재게시 중에는 ‘문서 상태를 갱신하고 있어요.’가 표시됐다. 완료 후 ‘비활성·재활성 검토 중인 문서만 보기’를 해제하자 같은 문서가 ‘판본 1 · 공개 검색 반영됨’으로 나타났다. 공개·상담용 목록이 각각 13판본으로 복구됐고 같은 자연어 질문에서 공개 검색은 문서를, 상담 근거 선택은 해당 문서의 Chunk를 1·2·3위로 반환했다. 새 격리 세대의 PLAID manifest와 DB manifest, 44개 구성원 ID가 일치했다. 업무와 격리 양쪽에서 보존한 판본·Chunk, 기존 계정·OAuth 연결·관리자 권한·상담·저장 안내문·비용 원장·Flyway 이력 지문이 작업 전후 일치했다.

격리 로그인 오류 KOE006이 나면 오류 화면을 펼쳐 사용한 Redirect URI를 확인한다. 이 예행에서는 카카오 앱에 `http://localhost:18080/api/v1/auth/kakao/callback`을 추가한 뒤 [격리 로그인](http://localhost:13000/auth/login)으로 관리자 작업을 완료했다. 기존 업무 주소는 유지한다. 업무용 브라우저 세션과 격리용 세션은 분리한다. 콜백 코드·비밀키·쿠키는 공유하지 않는다.

**최종 복원 리허설.** 13판본·44 Chunk의 업무 스냅샷을 별도 프로젝트 fh-final13의 새 PostgreSQL 및 PLAID 볼륨에 복원했다. 네 서비스의 종료·재기동 후 21개 인덱스 파일의 SHA-256, 공개·상담 목록 각 13개, 실제 해지 방해 질문의 공개 검색을 확인했다. [상세 지문](../scripts/evaluation/final-13-verification.json). Windows 원본과 Linux 복원본의 비공개 Chunk 1개에서 PostgreSQL 본문 토큰 분류가 달랐다. 161개 Chunk의 파생 벡터 외 필드와 44개 적격 벡터, 제품 검색 세대의 키워드 행은 동일했다. `ts_debug('simple', …)`에서 Windows는 단어·공백, Linux는 URL·호스트·경로 등도 인식했다. 비식별 예시 ‘📌가’에서도 벡터 차이를 재현했다. 당시 보존된 비공개 자료의 이 차이를 수용할지와 최종 OAuth 주소를 전환 승인 전에 결정한다.

전환 작업일에는 다시 네이티브 쓰기를 멈추고 최신 백업·독립 복원을 검증한다. 데이터와 인덱스를 검증용이 아닌 새 업무 전용 볼륨에 복원하고, 운영 포트와 콜백을 일치시켜 검증한 뒤에만 새 쓰기를 허용한다. 새 쓰기 전 실패라면 Docker 쪽을 정지하고 보존한 네이티브 DB·세대로 복귀한다. 새 쓰기 후에는 두 DB의 차이를 보존하고 별도 복구 승인을 받는다. C:에 있는 원본과 백업은 물리적 디스크 장애를 공유한다.

**업무 전환 승인 범위.** 전환 전 계정·권한·원장·Flyway V83·판본과 Chunk·활성 세대 지문을 기록한다. 중단 시간에는 네이티브 쓰기와 예약 갱신을 정지하고 PostgreSQL 백업, 같은 시점의 PLAID 세대와 고정 KURE 모델을 보존한다. 새 백업의 SHA-256 및 독립 복원 결과가 맞아야 새 업무 Compose 볼륨으로 진행한다. 관리자 시험을 거친 격리 DB는 승격하지 않는다. 업무용 포트와 카카오·네이버 Callback, 모델·인덱스 마운트, 서울 03시 및 시작 시 갱신 설정을 다시 확인한다. 격리 시험의 Scheduler 중지 설정은 업무 설정으로 복사하지 않는다.

네 서비스 준비 상태와 일반 사용자 AI 비활성, 두 문서 목록의 13판본, 44개 적격 Chunk의 DB·파일 manifest, 기존 계정·관리자 로그인, 대표 질문의 공개 검색과 상담 근거를 대조한다. 예행의 비공개 FTS 파생값 한 건을 제외한 차이, 권리·권한 불일치 또는 검색 누락이 있으면 쓰기를 열지 않는다. 새 쓰기 이후 장애라면 Docker 쓰기부터 중지하고 새로 생긴 자료의 백업과 차이를 보존한다. 이후 복귀·병합은 별도 승인 대상이다.
