# 금융도우미 Backend

> **공식 금융 근거 검색부터 저장 기록의 변경 추적까지 담당하는 Spring Boot 서비스**

금융도우미는 사용자의 자연어 금융 질문을 공식문서에서 추출한 **Claim(근거 후보)**과 연결하는 금융정보 안내 프로젝트입니다

검색 유사도만으로 금융정보의 정확성을 보장할 수 없다는 문제에서 출발해, **Reviewer 승인 → READY Generation 활성화 → Hybrid 검색 → 관련성 및 공개 자격 검증**으로 책임을 분리했습니다

공식문서가 변경되면 Reviewer가 이전 Claim과 새 Claim의 대응 관계를 확인하고, 사용자가 과거에 저장한 **불변 Snapshot A와 현재 승인 READY Claim C**를 비교할 수 있도록 설계했습니다

**[Frontend 저장소](https://github.com/Economy0326/financial-helper-frontend) | [프로젝트 문서(Notion)](https://app.notion.com/p/3bd25931ce3580ae8ad8f0fa3acdf41a)**

> **프로젝트 상태:** 포트폴리오용 MVP입니다. 실제 KURE 검색과 근거 공개 자격, 데이터 호환성을 검증했지만 질문 관련성 판단에는 무관 근거 반환과 정답 누락이 남아 있습니다. 일반 사용자 대상 금융정보 자동 안내 서비스의 운영 준비가 완료된 것은 아닙니다

## 1. 핵심 설계

| 설계 과제 | 해결 방식 |
| --- | --- |
| 금융정보의 신뢰성 | 공식 원문의 무결성을 확인하고 Reviewer가 조건과 예외를 검토 |
| 승인과 검색 공개 분리 | 승인된 Claim 중 공개 적격 근거만 READY Generation에 활성화 |
| 다양한 질문 표현 대응 | PostgreSQL FTS와 KURE-v2 의미 검색을 RRF로 결합 |
| 검색 결과의 안전성 | 질문 관련성과 별도로 승인, 무결성, 이용권, READY 상태 재검증 |
| 공식문서 변경 관리 | HTML/PDF 재조회와 해시 비교, 실패 및 비교 불가 상태 관리 |
| 저장 기록의 변경 추적 | Reviewer 변경 결정과 Snapshot 기반 A→C 비교, 사용자별 알림 |

### 시스템 아키텍처

```mermaid
flowchart TB
    U["사용자 / Reviewer"] --> FE["Next.js Frontend"]
    FE --> API["Spring Boot REST API"]

    API --> DOC["공식문서 및 Claim 관리"]
    API --> SEARCH["검색과 공개 자격 검증"]
    API --> RECORD["FAQ 및 사용자 기록"]

    DOC --> PG[("PostgreSQL")]
    RECORD --> PG
    SEARCH --> PG

    SEARCH --> FTS["PostgreSQL FTS"]
    SEARCH --> KURE["KURE-v2 / PyLate / PLAID"]

    FTS --> RRF["RRF 후보 결합"]
    KURE --> RRF
    RRF --> SEARCH

    DOC --> READY["READY Generation"]
    READY --> PG
    READY --> KURE

    DOC --> CHANGE["문서 변경 감지 및 Reviewer 결정"]
    CHANGE --> RECORD
```

근거의 공개 여부는 Backend에서 결정합니다. Frontend는 승인 또는 제한 판정 결과를 사용자에게 표시합니다

KURE-v2는 **한국어 의미 검색 모델**이며 생성형 AI 답변 기능이 아닙니다. MVP에서 선택적 생성형 AI 설명과 외부 OpenAI SDK, 호출 경로를 제거했으며, 과거 보고서 호환 데이터는 유지합니다

## 2. Hybrid 검색

사용자 질문의 키워드와 의미적 유사성을 함께 고려하기 위해 PostgreSQL FTS와 KURE-v2 검색을 결합했습니다

```mermaid
flowchart TD
    Q["자연어 질문"] --> VALID["입력과 질문 범위 검사"]

    VALID --> FTS["PostgreSQL FTS"]
    VALID --> KURE["KURE-v2 의미 검색"]

    FTS --> RRF["RRF 후보 결합"]
    KURE --> RRF

    RRF --> REL["질문 관련성 검사"]
    REL --> RIGHTS["승인, READY, 무결성, 이용권 검사"]

    RIGHTS --> RESULT{"안내 가능?"}

    RESULT -->|가능| E["공식 근거와 적용 조건"]
    RESULT -->|모호함| C["선택형 추가질문"]
    RESULT -->|부족함| N["NO_MATCH"]
```

### 검색 단계별 역할

| 구성 요소 | 역할 |
| --- | --- |
| PostgreSQL FTS | 키워드 기반 검색 후보 확보 |
| KURE-v2 / PyLate / PLAID | 한국어 의미 기반 멀티벡터 검색 |
| RRF | 두 검색 경로의 순위 결합 |
| 질문 관련성 검사 | 상품, 질문 목적, 적용 조건의 적합성 확인 |
| 공개 자격 검사 | Reviewer 승인, READY, 원문 무결성, 발췌 권한 확인 |

KURE-v2는 token-level multi-vector 표현과 MaxSim late interaction 방식을 활용합니다

RRF는 후보 순위를 결합하는 방식이며, 결합 점수를 금융정보의 사실 확률로 해석하지 않습니다

검색 상위에 등장한 Claim이라도 적용 대상이나 목적이 일치하지 않으면 최종 근거로 확정하지 않습니다. 질문이 모호한 경우에는 추가질문을 제공하고, 충분한 근거가 없으면 `NO_MATCH`를 반환합니다

다만 실제 평가에서 **무관한 근거가 허용되거나 관련 근거가 과도하게 제외되는 문제**가 확인됐으며, 이는 현재 개선이 필요한 영역입니다

## 3. 공식 근거와 Reviewer 승인

### 공식 근거 공개 과정

```text
공식문서 등록
  ↓
원문, 출처, 이용조건 확인
  ↓
문서 판본과 해시 보존
  ↓
Claim 후보 추출
  ↓
Reviewer 원문 및 적용 조건 검토
  ↓
Claim 승인과 감사 기록
  ↓
READY Generation 활성화
  ↓
사용자 검색 시 관련성 및 공개 자격 재검증
```

Claim의 원문 위치와 해시가 일치해도 금융적 의미까지 정확하다는 뜻은 아닙니다

Reviewer는 원문과 문맥, 적용 조건, 예외를 검토한 뒤 승인 여부를 결정합니다

승인된 Claim이더라도 실제 검색 반영은 별도의 READY Generation 과정을 거쳐야 합니다

### 문서 변경 감지

등록된 공식 URL을 주기적으로 재조회하고 HTML/PDF 본문을 정규화해 SHA-256 해시 변화를 확인합니다

스케줄러는 5분마다 점검 대상을 확인하며, 문서별 재확인 주기는 24시간, 실패 재시도는 1시간을 기준으로 합니다

| 상태 | 의미 |
| --- | --- |
| `UNCHANGED` | 기존 추출 내용과 일치 |
| `CHANGED` | 비교 가능한 본문에서 변경 감지 |
| `FAILED` | 요청 또는 처리 실패 |
| `INCOMPARABLE` | 추출 신뢰도가 부족해 안전한 비교 불가 |

문서 변경이 발견되더라도 시스템이 금융적 의미 변화를 자동 확정하지 않습니다

Reviewer가 이전 판본과 현재 판본을 비교해 Claim의 대응 관계와 사용자 안내 필요 여부를 직접 판단합니다

## 4. 사용자 기록의 변경 추적

금융정보는 안내 당시의 내용과 이후 변경된 내용을 구분해야 합니다

이를 위해 저장 당시 근거를 Snapshot으로 보존하고, Reviewer가 확인한 변경 관계를 통해 현재 승인된 근거와 비교하도록 구현했습니다

```mermaid
flowchart LR
    A["A: 저장 당시 Snapshot"] --> B["B: Reviewer 검증 변경"]
    B --> C["C: 현재 승인 READY"]

    A -. "원본 보존" .-> COMP["A와 C 비교"]
    C --> COMP

    C --> NOTICE["홈 변경 알림"]
    NOTICE --> READ["사용자 읽음 처리"]
    READ --> HISTORY["기록 목록의 변경 이력 유지"]
```

### 변경 관계와 읽음 상태

| 구성 요소 | 역할 |
| --- | --- |
| V67 `reviewed_claim_change` | Reviewer의 Claim 변경 관계와 안내 결정 기록 |
| V68 `report_change_read` | 사용자별 변경 읽음 상태 관리 |
| Snapshot | 사용자가 저장한 당시의 근거 보존 |
| READY Generation | 현재 공개 가능한 최신 Claim 확인 |

### 주요 동작

- Reviewer가 확인한 연속 1:1 관계를 통해 A→B→C 변경 추적
- 저장 당시 Snapshot A를 변경하지 않고 현재 READY C와 비교
- 홈에서 미확인 변경이 있는 저장 기록 수 표시
- 기록 상세 비교를 열면 읽음 처리
- 읽음 이후에도 기록 목록의 `근거 변경` 표시 유지
- 후속 변경이 승인되고 READY에 반영되면 새 미확인 알림 생성

### 안전 경계

최대 **8개 연속 1:1 변경 관계**를 추적합니다

다음 상황에서는 현재 판본을 임의로 선택하거나 과거 본문을 무조건 공개하지 않습니다

- 중간 판본 연결 누락
- 분기 또는 병합 관계
- 승인 감사 및 원문 무결성 불일치
- 발췌 이용권 상실
- 현재 READY 자격 미충족
- 연결 탐색 한도 초과

과거 원문의 발췌 권한이 없는 경우 문장뿐 아니라 조건, 예외, 출처 URL도 API 응답에서 제외합니다

## 5. 보안과 데이터 정합성

- 일반 사용자와 Reviewer 권한 분리
- 로그인 세션 및 기록 소유권 검사
- CSRF와 CORS 검증
- 승인되지 않은 Claim의 검색 공개 차단
- 승인 철회 및 원문 변경에 따른 `STALE`, `PARTIAL` 처리
- 기록 Snapshot과 승인 감사 이력 보존
- 근거 발췌 이용조건 재검증
- KURE 및 DB 장애 시 `/ready` 503 응답
- 사용하지 않는 Spring Security 기본 계정 생성 및 임시 비밀번호 로그 출력 방지

기존 Flyway 이력과 과거 보고서 호환 데이터는 유지합니다

생성형 AI SDK와 외부 호출 경로는 제거했으며, KURE 의미 검색은 별도 Python 런타임으로 실행합니다

## 6. 검색 정량평가

**검증 기준: 2026년 11월 29일**

실제 KURE-v2/PyLate와 공식문서 5건, 활성 승인 Claim 41건, READY Generation revision 3을 사용해 검색과 API 응답을 검증했습니다

원본 시연 DB는 변경하지 않고 격리된 물리 복제본과 인덱스 사본을 사용했습니다

### 실제 KURE 및 API 회귀 검증

| 평가 단계 | DEV 20문항 | 기존 heldout 10문항 |
| --- | ---: | ---: |
| 답변 가능 질문 | 11 | 5 |
| FTS 원시 Hit@3 | 1/11 | 0/5 |
| KURE 원시 Hit@3 | **11/11** | **5/5** |
| RRF 원시 Hit@3 | 11/11 | 5/5 |
| **제품 최초 응답 Hit@3** | **8/11** | **0/5** |
| 제품 Precision@3 | 10/60 (16.7%) | 1/30 (3.3%) |
| 반환 근거 중 관련 비율 | 10/10 | 1/5 |

Precision@3는 모든 평가 질문의 상위 3개 슬롯을 고정 분모로 계산했습니다

DEV20과 기존 heldout10의 총 **30/30 질문에서 내부 Trace와 실제 게스트 API의 최종 상태 및 근거 ID가 일치**했습니다

이는 시스템 내부 결과와 실제 HTTP 응답의 정합성을 의미하며, **정답 정확도 100%를 의미하지 않습니다**

### 평가에서 확인한 한계

- **FD04, FD05:** KURE가 상위에서 찾은 기대 Claim을 최종 규칙에서 제외
- **FD14:** 무관 근거를 막는 과정에서 관련 근거까지 제외
- **FH06:** 관련 근거와 무관한 근거를 함께 반환
- **FH07:** 반환 근거 3건 모두 사람 판정상 무관
- **기존 heldout:** 답변 가능 5건 모두 KURE 상위 3위 내에 기대 근거가 있었지만 제품 최초 응답 Hit@3는 0/5

해당 수치는 기존 질문 세트를 재사용한 **회귀 검증 결과**입니다

최초 독립 heldout 평가의 제품 Hit@3는 0/5, Precision@3는 1/30, 실제 반환 관련 비율은 1/8이었으며, 이번 회귀 재생으로 기존 결과를 대체하지 않았습니다

KURE의 후보 검색 성능과 최종 사용자 응답의 관련성은 서로 다른 평가 단계입니다

공식적으로 승인된 근거라도 질문과 무관하게 반환될 수 있으므로, 실제 금융정보 서비스로 전환하기 전에는 관련성 판단을 추가 개선해야 합니다

## 7. 데이터 보존과 E2E 검증

| 검증 항목 | 결과 |
| --- | --- |
| Flyway V65→V68 | 기존 51개 테이블의 행과 기존 컬럼 값 보존 |
| 과거 Snapshot | 42건, 항목 106건 정합성 확인 |
| 활성 READY | 승인 Claim 41/41 정합성 확인 |
| 실제 KURE 인덱스 | 기존 파일 21/21 해시 일치 |
| Chrome E2E | **2종 시나리오 총 3/3 성공** |
| Backend Java | **547 통과, 13 조건부 건너뜀** |
| Python 검색 런타임 | **4/4 통과** |
| Python 평가 도구 | **50/50 통과** |
| Frontend | **15/15 통과**, TypeScript, lint, 빌드 성공 |
| 동결 평가 원본 | **12/12 SHA-256 일치** |

Chrome E2E에서는 실제 Next.js와 Spring Boot, Chrome을 연결해 질문, 추가질문, 기록 관리, Reviewer 변경 결정, A→B→C 비교, 읽음 처리와 보안 경계를 확인했습니다

쓰기가 필요한 테스트는 격리 PostgreSQL과 합성 데이터에서 수행했습니다. Chrome에서 사용한 KURE와 외부 OAuth는 로컬 테스트 대역이며, 실제 KURE 검증은 별도 통합 실행으로 구분합니다

외부 카카오, 네이버 실계정 로그인과 배포 HTTPS 구간은 미검증입니다

## 8. 실서비스 전환을 위한 개선 과제

현재는 포트폴리오용 MVP로서 주요 기능과 보안 경계를 검증한 상태입니다

일반 사용자 대상 금융정보 안내 서비스로 확장하려면 다음 과제가 남아 있습니다

| 우선순위 | 개선 과제 |
| --- | --- |
| P0 | 무관한 금융 근거 반환 억제 |
| P0 | 최종 관련성 판단의 과잉 차단 개선 |
| P1 | 새로운 독립 평가 데이터 확대 |
| P1 | 조건과 예외의 관계 검증 강화 |
| P1 | 실제 OAuth와 HTTPS 운영 환경 검증 |
| P2 | 복잡한 PDF 표와 이미지 추출 개선 |
| P2 | 분기 및 병합을 포함한 Claim 변경 관계 확장 |

개선 과제의 상세 원인과 검증 기준은 [실서비스 전환을 위한 개선 로드맵](https://app.notion.com/p/42725931ce35811a9aadffbb2dac56d9)에 정리했습니다

## 9. 기술 스택

| 영역 | 기술 |
| --- | --- |
| Language | Java 21 |
| Framework | Spring Boot 4.1.0 |
| Security | Spring Security |
| Database | PostgreSQL |
| Data Access | Spring Data JPA |
| Migration | Flyway |
| HTML 처리 | jsoup |
| PDF 처리 | Apache PDFBox |
| 문서 처리 기반 | Apache POI |
| 의미 검색 | KURE-v2, PyLate, PLAID |
| 키워드 검색 | PostgreSQL FTS |
| 검색 결합 | Reciprocal Rank Fusion |

## 10. 로컬 실행

### 요구 환경

- Java 21
- PostgreSQL
- Python 및 KURE-v2 의존성
- Gradle Wrapper
- 필요시 Docker Desktop

### Backend 실행

데이터베이스 연결정보를 환경변수로 설정합니다

```text
DB_URL
DB_USERNAME
DB_PASSWORD
```

Windows PowerShell 기준 실행 명령

```powershell
.\gradlew.bat bootRun
```

기본 Backend 포트는 `8080`입니다

### KURE-v2 검색 런타임

```powershell
py -m pip install -r retrieval_runtime/requirements.txt
py -m retrieval_runtime.runtime --host 127.0.0.1 --port 8091
```

실제 의미 검색에는 로컬 KURE 모델과 활성 READY Generation에 맞는 인덱스가 필요합니다

Backend를 실행한다고 KURE 런타임이 자동으로 실행되지는 않습니다

### 테스트 및 빌드

```powershell
.\gradlew.bat test
.\gradlew.bat build
.\gradlew.bat bootJar
```

### 로컬 시연

`scripts/local/separate-review-demo.ps1`은 분리된 PostgreSQL, Backend, Frontend, KURE 환경을 구성하는 시연 스크립트입니다

실행 전에 DB 연결 대상과 인덱스 경로를 확인해 기존 시연 데이터를 변경하지 않도록 주의해야 합니다

생성형 OpenAI API 키는 현행 MVP의 검색에 필요하지 않습니다

## 관련 링크

- [Frontend Repository](https://github.com/Economy0326/financial-helper-frontend)
- [금융도우미 프로젝트 문서 (Notion)](https://app.notion.com/p/3bd25931ce3580ae8ad8f0fa3acdf41a)