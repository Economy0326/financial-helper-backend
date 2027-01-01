# 금융도우미 Backend

공식 금융문서를 검색하고, 검색된 원문을 인용해 개인용 AI 안내문을 만드는 로컬 서비스입니다. 일반 검색은 로그인과 OpenAI API 키 없이 이용할 수 있습니다.

상담에서는 두 가지를 따로 확인합니다. **인용문이 실제 원문에 존재하는지**는 Backend가 검사하고, **그 인용이 사용자의 상황에 대한 설명을 뒷받침하는지**는 독립 검증 모델이 판단합니다.

**Java 21 · Spring Boot 4.1 · PostgreSQL 18 · Flyway · Python · KURE-v2 / PLAID · OpenAI Responses API**

## 문서 등록부터 검색·상담까지

```mermaid
flowchart TD
    A["관리자 · 공식 URL 등록"] --> P["원문·이용권 확인 · 판본 생성 · Chunking"]
    P --> DB[("PostgreSQL · 원문 위치 / 권리 / 검색 세대")]
    P --> IDX["KURE-v2 인코딩 · PLAID 인덱스"]

    Q["사용자 질문 또는 후속 선택"] --> K["KURE / PLAID 의미 검색"]
    Q --> F["PostgreSQL FTS / GIN 어휘 검색"]
    IDX --> K
    DB --> F
    K --> R["RRF Top-5 · 현재 이용권 확인"]
    F --> R

    R --> PUB["일반 검색 · 발췌와 공식 출처"]
    R --> G["예산 확인 · 공식 입력 계수 · GPT-5.4 생성"]
    G --> V["직접 인용 검사 · 공식 입력 계수 · GPT-5.4 mini 독립 검증"]
    V --> SAVE["판본·권리·실행 시도 재확인 후 안내문 확정"]
```

**문서 게시.** 관리자가 공식 URL을 입력하면 출처·이용 조건·본문을 확인해 미리보기를 제공합니다. 등록 시 원문을 다시 수집해 관리자가 확인한 판본과 대조하고, Chunk마다 원문 인용 위치를 보존합니다. 새 검색 세대는 적격 Chunk 전체를 다시 인코딩해 구축합니다. 구축 중에는 기존 세대로 검색을 제공합니다. 새 인덱스의 manifest와 구성원이 일치해야 마지막 DB 트랜잭션에서 활성 세대와 게시 상태가 함께 바뀝니다.

**검색과 상담.** KURE·PLAID가 찾은 의미 검색 순위와 PostgreSQL FTS·GIN이 찾은 어휘 검색 순위를 RRF로 결합합니다. 일반 검색은 발췌와 출처를 보여줍니다. AI 상담은 상위 5개 근거의 판본·권리·인용 범위를 확인한 뒤 안내문을 생성합니다. 독립 검증이 거절하거나 필수 검증 블록이 누락되면 해당 초안의 제공을 차단합니다.

## 트랜잭션·동시성·비용 보호

상담 한 턴은 동기로 처리합니다. 외부 모델이 응답하는 동안 DB 커넥션을 계속 점유하지 않도록 **접수와 결과 확정을 각각 짧은 트랜잭션으로 분리**했습니다.

| 처리 단계 | 구현과 보호 대상 |
|---|---|
| 상담 접수 | 계정 소유권·서울 날짜별 사용량·예산을 확인하고 세션과 실행 시도를 확보합니다. 최초 요청 키와 요청 내용, 후속의 검증된 선택지 ID로 같은 요청의 재전송을 식별합니다. |
| 검색·모델 호출 | 접수 트랜잭션을 종료한 뒤 검색·공식 토큰 계수·생성·독립 검증을 수행합니다. 한 턴의 처리 기한은 90초입니다. |
| 결과 확정 | 새 트랜잭션에서 시도 ID·기한·판본·권리를 다시 확인합니다. 늦게 도착한 응답이 이미 확정된 결과를 덮어쓰는 것을 막습니다. 후속 상담 실패 시 유효한 최초 검증본을 다시 조회하거나 저장할 수 있습니다. |
| 비용 정산 | 상담당 최대 **$0.15420**을 선예약합니다. 생성·검증 요청마다 공식 입력 계수로 **18,000토큰**과 비용 상한을 확인합니다. 출력 상한은 최초 생성 1,200·후속 생성 800·검증 800토큰입니다. 확인된 사용량을 정산하고, 전송 후 비용이 불명확하면 예약을 보존합니다. 자동 유료 재시도는 없습니다. |

문서 한 판본에는 원문 위치를 가진 여러 Chunk가 연결됩니다. 검색 세대 구성원은 세대 ID와 Chunk ID의 조합으로 식별합니다. 비용은 호출 단위로 원장에 기록해 상담 세션이 정리된 뒤에도 정산 이력과 미확인 예약을 추적할 수 있습니다.

[핵심 ERD와 문서 게시·상담 처리 시퀀스](docs/architecture-final.md) · [상담 실행 코드](src/main/java/com/financialhelper/retrieval/GuidanceSessions.java) · [설계 결정과 상세 데이터 관계](https://app.notion.com/p/42325931ce358179acaccec647626559)

## 최종 평가

최종 게시 문서 **20판본·58 Chunk**를 기준으로 평가했습니다. 일반 검색은 업무 Docker에서 68문항을 측정했습니다. 실제 AI 상담은 같은 문서 집합을 사용하는 격리 Docker에서 별도 출제한 최초 24문항을 평가하고, 적격 선택지가 나온 2건의 후속 상담을 실행했습니다.

| 무엇을 측정했나 | 결과 |
|---|---|
| 필요한 원문이 검색 상위 5개에 들어왔는가 | 필수 원문 구간 **100/103** 회수. 복수 문서의 필수 구간을 모두 회수한 질문 **6/9** |
| 사용자가 정확한 최초 안내를 받았는가 | 원문·동결 채점 기준 대조 후 **15/24**. 즉답형 **11/12**, 상황 확인형 **2/8**, 근거 부족형 **2/4** |
| 인용이 정확하고 실제 주장을 뒷받침했는가 | 인용 문자열 원문 일치 **117/117**. 연결된 주장을 지지한 인용 **105/117** |
| 사용자 상황을 좁혀 후속 안내까지 제공했는가 | 상황 확인형에서 적격 선택지 확보 **2/8**. 실제 제출한 **2/2**건에서 후속 안내·저장·재조회·인쇄 확인 |
| 응답시간과 비용은 얼마였는가 | 최초 상담 p50 **15.64초**, p95 **20.88초**. 최초·후속 전체 유료 호출 **51회**, 실비 **$0.59800850** |

**남은 한계.** 의미 있는 근거가 없는 검색 질문 13건 모두에서 후보가 반환됐습니다. 독립 검증은 오류 초안 7건 중 4건을 차단했고 3건을 승인했습니다. 인용문을 정확히 찾았더라도 개인의 계약 조건과 적용 시점을 잘못 해석할 수 있습니다. 위 수치는 동일 문서 집합을 대상으로 한 소규모 개발자 채점 결과입니다.

[무료 검색 원자료](scripts/evaluation/business-20-search-metrics.json) · [실제 AI 상담 평가](scripts/evaluation/stage3-20-results.json) · [평가 정의와 실패 사례](https://app.notion.com/p/42325931ce3581f3a3dfd3a8a48990dd)

## 로컬 실행

Docker Compose가 **Frontend·Backend·KURE·PostgreSQL** 네 서비스를 연결합니다. Frontend·Backend·KURE는 프로젝트 소스로 빌드하고, DB는 PostgreSQL 공식 이미지를 사용합니다. DB 데이터·KURE 모델·PLAID 인덱스는 각각 별도 볼륨에 보관합니다. 기본 접속 주소는 `http://localhost:13000`입니다.

### 최초 설치

1. Docker Desktop의 Linux 엔진을 실행하고, 같은 상위 폴더에 이 저장소와 [financial-helper-frontend](https://github.com/Economy0326/financial-helper-frontend)를 둡니다.
2. Backend 루트의 [환경 설정 예시](docs/business-compose.env.example)를 `var/business-local/business.env`로 복사합니다. `FH_DB_BOOTSTRAP_PASSWORD`와 `FH_DB_PASSWORD`에는 서로 다른 비밀번호를 설정합니다. 기존 설치에서는 저장된 환경 파일을 재사용합니다.
3. KURE 모델 볼륨 `fh-business_model`에 `nlpai-lab/KURE-v2`의 고정 리비전 `3431f86d399d666083890dbb882aced6708873bc` 파일을 준비합니다. 컨테이너가 읽는 경로는 `/model/snapshots/3431f86d399d666083890dbb882aced6708873bc`입니다. 모델은 읽기 전용·오프라인으로 사용하므로 최초 실행 전에 준비해야 합니다. [KURE 런타임과 리비전](retrieval_runtime/README.md)
4. 아래 명령을 **Backend 루트**에서 실행합니다. 빈 DB는 Flyway B83으로 초기화됩니다. 개인 업무 DB와 평가에 사용한 게시 문서는 배포본에 포함되지 않으므로, 새 설치에서는 사용할 공식문서를 관리자 화면에서 등록합니다.

```powershell
docker --context desktop-linux compose --env-file var/business-local/business.env -f compose.yaml up -d --build --wait
```

### 일상 실행과 종료

```powershell
# PC 재부팅 후 또는 평소에 시작할 때
docker --context desktop-linux compose --env-file var/business-local/business.env -f compose.yaml up -d --no-build --wait

# 네 서비스 상태 확인
docker --context desktop-linux compose --env-file var/business-local/business.env -f compose.yaml ps

# 사용을 마치고 종료
docker --context desktop-linux compose --env-file var/business-local/business.env -f compose.yaml stop
```

일상 실행은 기존 이미지와 볼륨을 재사용합니다. 문서를 다시 등록하거나 매번 이미지를 빌드할 필요가 없습니다.

### 로그인·관리자·개인 AI

- **로그인.** 사용할 카카오·네이버 앱의 키와 `FH_BUSINESS_KAKAO` 또는 `FH_BUSINESS_NAVER`를 개인 환경 파일에 설정합니다. Callback은 각각 `http://localhost:18080/api/v1/auth/kakao/callback`, `http://localhost:18080/api/v1/auth/naver/callback`입니다.
- **문서 관리.** 최초 로그인 후 운영자가 본인 계정을 확인해 문서 관리 권한을 부여합니다. 이후 공식 URL 입력 → 원문 미리보기 → 이용 조건과 내용 확인 → 등록 순서로 게시합니다. 수동 갱신과 비활성화도 관리자 화면에서 처리합니다. [공식문서 후보 조사 프롬프트](docs/02_공식문서_유지보수_프롬프트.txt)
- **개인 AI.** Git 기본 설정은 비활성입니다. 개인 환경에서 사용하려면 본인의 `FH_BUSINESS_OPENAI_API_KEY`, `FH_BUSINESS_AI_ENABLED=true`, DB 예산 정책이 필요합니다. 개인 운영 기준은 서울 기준 계정당 하루 최초 3회·상담당 후속 1회, 전체 동시 1턴·일 $0.60·월 $5입니다. 일반 문서 검색은 API 키 없이 동작합니다.