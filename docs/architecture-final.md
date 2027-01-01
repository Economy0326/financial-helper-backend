# Backend 아키텍처와 데이터 경계

금융도우미의 작업 단위는 **문서 판본**, **검색 세대**, **상담 시도**다. 새 문서를 등록하는 도중에도 기존 문서를 검색할 수 있어야 하고, 상담을 생성하는 동안 문서의 권리가 바뀌면 최종 제공을 막아야 한다. 각각 어떤 시점의 데이터를 확인하는지 아래에 표시했다.

## 1. 문서 게시와 검색 세대

```mermaid
sequenceDiagram
    actor Admin as 문서 관리자
    participant API as Spring Boot
    participant DB as PostgreSQL
    participant PY as KURE / PLAID
    Admin->>API: URL 미리보기 → 원문 대조 → 등록
    API->>API: 원문 재수집 · 미리보기 판본 대조
    API->>DB: 적격 Chunk 집합과 이전 세대 확인
    API->>PY: 새 UUID로 전체 집합의 인덱스 구축
    Note over DB,PY: 구축 중에는 기존 활성 포인터로 검색
    PY-->>API: manifest · 구성원 · 준비 상태
    API->>DB: 포인터 잠금 · 현행 권리와 구성원 재검사
    alt 구축과 최종 검사가 모두 성공
        API->>DB: 새 포인터와 문서 게시를 한 트랜잭션으로 커밋
    else 구축 실패 또는 조건 변경
        API->>DB: 기존 활성 세대 보존
    end
```

Python 런타임에는 세대별 검색 산출물을, DB에는 게시 여부·권리·구성원·활성 포인터를 둔다. 검색 중에도 DB의 현재 적격성을 적용하므로 권리가 철회된 판본이 옛 인덱스에 남아 있어도 근거로 제공되지 않는다. 모델 캐시를 재사용하며 문서 추가 시에는 새 세대 전체를 인코딩한다.

## 2. 최초·후속 상담의 트랜잭션

```mermaid
sequenceDiagram
    participant B as 브라우저
    participant A as 상담 API
    participant D as PostgreSQL
    participant K as Hybrid 검색
    participant O as OpenAI Responses
    B->>A: 최초 요청 키 또는 기존 세션의 선택지 ID
    A->>D: 접수 TX · 소유권과 중복 확인 · 시도 확보 · 예산 예약 또는 확인
    D-->>A: 커밋
    A->>K: 원질문 또는 선택을 반영한 재검색
    K-->>A: 적격 판본의 상위 근거
    loop 생성과 독립 검증 각각
        A->>D: 전송 자격 · 예약 확인
        A->>O: 공식 입력 계수
        A->>D: 토큰 상한 · 권리 · 전송 가능 비용 확인
        A->>O: 제한된 출력으로 모델 호출
        O-->>A: 구조화 응답 · 사용량
        A->>D: 호출 슬롯별 사용량 정산
        Note over A: 생성 초안의 인용 검사를 통과해야 검증 단계 진행
    end
    A->>D: 확정 TX · 시도 ID와 기한 · 판본과 권리 재검사
    A-->>B: 검증 안내문 또는 실패 상태
```

HTTP 요청은 동기 처리한다. 검색과 외부 모델 응답을 기다리는 구간은 접수·확정 트랜잭션 밖이다. 같은 선택 재전송은 서버에 보관한 선택 ID와 대조한다. 후속 실패는 최초 검증본으로 복귀하며, 최초 실패는 무료 문서 검색으로 연결한다. 외부 전송 여부나 비용이 불명확하면 확인되지 않은 예약액을 보존한다.

## 3. 핵심 데이터 관계

V83의 주요 외래키를 발췌했다. 저장 안내문은 계정에 속하고, 호출 원장은 세션 삭제 후에도 잔존할 수 있다.

```mermaid
erDiagram
    account ||--o{ account_identity : authenticates
    account ||--o{ document_guidance_session : owns
    account ||--o{ saved_guidance_report : saves
    document_guidance_session |o--o{ guidance_call_budget : reserves
    source_document ||--o{ source_chunk : contains
    source_document ||--o{ source_document_usage_review : has
    source_document ||--o{ public_document_version : publishes
    source_chunk ||--o{ document_search_member : indexes
```

빈 DB는 B83으로 설치하고 기존 설치는 V1~V83 이력으로 검증한다. 업무 DB, KURE 모델, PLAID 파일은 별도 Docker 볼륨으로 보존한다. [V83 스키마](../src/main/resources/db/migration/B83__baseline_schema.sql) · [Compose 구성](../compose.yaml) · [검색 런타임](../retrieval_runtime/README.md)
