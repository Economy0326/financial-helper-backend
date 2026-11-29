# 신규 금융정보 검색 평가

## 자료와 권한

2026-11-22에 [후보 등록표](source_candidates.csv)의 네 기사에 대해 정책브리핑 PC판의 제목·게시일·기관·텍스트 이용조건을 열람했다. `verified_url`이 근거 페이지다. S04의 최초 제안 주소는 모바일이므로 두 주소를 구분해 보존했다. 페이지의 공공누리 제1유형 표시는 `article_license`에, 프로젝트의 미승인 상태는 `rights_status=PENDING`에 기록했다. `document_version`은 비워 두었다. 게시일로 본문 해시나 Backend 판본을 추정할 수 없다.

사용자는 후보별로 **격리 환경에 보관할 본문 범위, Claim 추출, 내부 검색·KURE 색인, 평가자에게 보여 줄 발췌, 보존 기간**을 결정한다. 기사의 공통 표시가 명시하는 것은 출처를 밝힌 텍스트 이용이다. KURE 색인이나 보존 기간은 기사에 따로 명시돼 있지 않다. 출처에는 기관·기사 제목·정책브리핑·게시일·공식 URL·이용유형을 남기고, 발췌임을 표시한다. 사진·이미지·영상·도표와 캡션, 권리가 불명확한 인용, 문의처·인명 등 불필요한 식별 정보, 댓글과 첨부물은 대상에서 제외한다. 외부 AI 전달은 이 평가에 필요하지 않다.

S01·S02는 우선 검토하고 S03은 입법예고 시점의 기사로 검토한다. S04는 공동 기관 표기만 확인되며 제품이 요구하는 금융위원회 단독 링크는 확인되지 않아 보류한다. 승인 후 실제 등록 미리보기에서 허용 URL·기사 본문·기관·이용조건 표시가 검증되는지 확인한다. 검사 실패 시 출처 표기를 고치거나 HTML을 편집해 통과시키지 않는다. 현행 등록 경로의 최초 권한은 `STORE,EXTRACT,REVIEW`이며, 서비스 근거로 쓰려면 해당 판본의 `SEARCH`와 `EXCERPT` 범위 및 Claim 자격도 확인한다.

격리 적재 전 문서별로 다음을 확인한다.

- [ ] 제공기관·게시 플랫폼·정식 URL·게시일·판본과 허가된 본문 범위를 확인했다.
- [ ] 저장·추출·검토·검색·발췌 표시·색인의 근거와 출처표시 방법을 확인했다. 사진·도표·제3자 인용 등 제외 범위를 분리했다.
- [ ] 개인정보와 보존 기한을 검토하고 비공개 보관 장소를 정했다. 공개 Git에는 식별자·서식만 둔다.
- [ ] 해당 판본의 비공개 바이트 해시, 원문과 문맥, 상품·기관·조건·예외를 Reviewer가 대조했다.
- [ ] 실제 이용조건 결정, Claim 승인, READY 세대, 적격 Chunk와 Claim 및 문서 대응, 인덱스 매니페스트가 일치한다.

## 질문과 판정

`development.csv` 7문항과 `regression.csv` 6문항은 신규 작성 초안이다. 보관자가 세 파일을 Git 밖으로 복사한 뒤 실제 문서로 답할 수 있는지를 확인하여 `gold_scope`에 `answerable` 또는 `no_approved_answer`를 입력한다. 금액·상대 한도, 가입 효과와 신청 절차, 기관 단위·복수 상품·예외, 미지원 의도를 포함한다. 과거 정답 ID를 옮기지 않는다.

Holdout 담당자는 결과를 보기 전에 빈 `holdout.csv`에 독립 질문 10~15개 이상을 작성한다. `split=holdout`, `origin=independent`와 새 ID를 사용한다. 개발·회귀·과거 30문항과 구두점·띄어쓰기·대소문자를 정규화한 중복을 검사한다. 같은 상황을 표현만 바꾼 문항은 사람이 따로 대조해 제외한다. Holdout 원본·판정·결과는 보관자만 접근하는 위치에 둔다. 신규 질문 작성과 사람 확정을 마치기 전에는 서식을 측정에 쓰지 않는다.

`judgments.csv`는 열 정의다. 실제 `sheet` 명령은 잠글 Corpus의 적격 Claim 전부와 각 질문을 교차해 세 개의 CSV를 생성한다. 모두 `UNJUDGED,PENDING`으로 시작한다. 관련 Claim이 여러 개면 각각 판정한다. 판정자는 검색 순위를 보지 않고 출처·상품·기관·시점·조건·예외를 확인하고 `source=HUMAN`, `review_status=REVIEWED`, 판정 및 사유 코드를 입력한다. 사유 코드 목록은 상위 폴더의 ranking_protocol.md에 있다. 상세 원문은 판정표에 옮기지 않는다. 확정 질문 23~28개와 적격 Claim N개라면 23N~28N쌍이다.

## 격리 실행 순서

1. 자료 사용과 환경 구성 승인 후 `scripts/local/run-synthetic-card-evidence-test.ps1 -BaselineWorkspace`로 격리 세션을 연다. 새 DB에 제품 스키마를 준비하고 승인 범위의 본문만 비공개 적재한다. Reviewer의 이용조건 검토·Claim 승인과 기존 READY 절차로 독립 KURE 인덱스를 만든다. 임시 세션을 닫기 전에 재현에 필요한 승인 데이터와 인덱스를 허가된 비공개 위치에 보존한다.
2. 실제 세대·revision·문서/Claim 수, Chunk→Claim 지문, 인덱스 파일/매니페스트 지문, 모델·토크나이저 revision, K=3과 RRF k=60, 평가 도구 커밋으로 기존 new-baseline 명세를 작성한다. 세 질문 파일의 바이트 SHA-256을 `development_sha256`, `regression_sha256`, `holdout_sha256`에 넣고 명세 자체의 승인 해시를 별도 보관한다. 파일/명세 작성법과 모델 식별자는 ranking_protocol.md를 따른다.
   `documents_by_claim_sha256`은 승인된 Claim ID를 키, 출처 문서 UUID를 값으로 둔 전체 대응표에 `baseline_spec.fingerprint`를 적용한 값이다. 문서 수와 Claim 수가 같아도 출처가 바뀌면 실행을 중단한다.
3. 같은 문서의 new-baseline PowerShell 설정에서 `FH_BASELINE_REGRESSION`도 비공개 regression.csv 경로로 지정한다. `inspect`로 원격 호출 전 경로·격리 조건과 실제 환경을 대조한다. 출력 corpus.json에는 문서 ID 대응도 포함된다. 이 단계에서 검색은 수행하지 않는다.
4. 기존 `$inputs` 인수에 `--regression $env:FH_BASELINE_REGRESSION`을 추가한다. 저장소 루트에서 다음 순서로 실행한다. `$work`는 기존 Git 외부의 비공개 부모다.

   ```powershell
   $inputs += @('--regression', $env:FH_BASELINE_REGRESSION)
   python -B scripts/evaluation/baseline.py sheet @inputs --output-dir "$work\sheet"
   # 세 CSV 사본을 reviewed 폴더에서 사람이 판정한다.
   $env:FH_BASELINE_SHEET = "$work\reviewed"
   python -B scripts/evaluation/baseline.py lock @inputs --judgments "$work\reviewed" --output-dir "$work\lock"
   $env:FH_BASELINE_LOCK = "$work\lock\lock.json"
   ```

5. 과거 제품 커밋은 새 평가기를 포함하지 않는다. 실측 준비 승인 후 **별도 평가용 작업 폴더**에서 각 제품 커밋 위에 같은 승인 평가 커밋의 `scripts/evaluation` 트리만 반영한 깨끗한 로컬 재현 커밋 두 개를 준비한다. 같은 작업 경로에서 순차 실행한다. `FH_BASELINE_PRODUCT_REFERENCE`에 수정 전 `2474a7894d5f7147ca592a97cf7324f5fd742c3a` 또는 수정 후 `85158b7af745a56ff0b688676fd6b0e40e6f0934`를 지정한다. 실행기가 평가 도구를 승인 커밋과, 나머지 트리를 해당 제품 커밋과 각각 비교한다. 제품 기준 SHA와 실제 실행 HEAD가 함께 기록된다.
6. 실측 승인 후에만 `FH_APPROVE_BASELINE_CAPTURE=true`, `FH_BASELINE_MODE=capture`, `FH_BASELINE_SPLIT=development`로 두 버전을 실행한다. 이어서 `regression`을 각각 실행한다. 같은 명세·잠금·DB·인덱스를 사용하고 매번 `FH_BASELINE_OUTPUT`을 Git 밖의 새 경로로 바꾼다. 실행 명령은 `.\gradlew.bat test --offline --rerun --tests '*IsolatedRetrievalBaselineTest'`다. 튜닝 종료·후보 커밋 확정 후 보관자가 별도 승인하에 `FH_APPROVE_FINAL_HOLDOUT=true`, `FH_BASELINE_SPLIT=holdout`으로 두 버전을 각각 한 번만 측정하고 함께 공개한다.

실행을 비교할 때 같은 split·명세·입력·판정·환경 잠금 해시, 서로 다른 승인 제품 기준 SHA, 결과 상태와 실제 지표 분모를 확인한다. 과거 30문항의 수치는 비교 표의 개선 전 값으로 사용하지 않는다.

## 실패한 질문 읽기

`metrics.csv`에는 실제 분할·단계별 Hit, 고정 분모 3의 Precision, 사람 관련 Claim 전수를 분모로 하는 Recall, NDCG가 들어간다. `wrong_no_match`는 답변 가능 문항, `unsupported_answer`는 미지원 문항에서 유효한 최종 상태를 분모로 쓴다. `diagnostic_summary.json`의 무관 근거 확정률은 확정 근거가 있는 판정 완료 응답 가운데 하나라도 IRRELEVANT인 Claim을 확정한 비율이다. 반환된 네 번째 이후 근거도 검사한다.

`diagnostics.jsonl`의 각 행에는 관련 정답 전체, 실제 후보 ID·Chunk, FTS/KURE/RRF/필터 통과/최종 순위, 필터 판단 사유, 재검사 이벤트와 최종 상태가 있다. 순위가 4 이상이면 후보에는 있었지만 @3 바깥이다. 빈 순위는 그 단계의 `stage_outcomes`와 함께 읽는다. 요청 단위 `earliest_observations`는 관련 Claim별 최초 누락과 실행 실패 중 가장 이른 관측 경계를 표시한다. 복수 정답 중 하나가 빠져도 다른 관련 근거로 질문에 답할 수 있다.

| 관측 | 추가로 대조할 자료 |
| --- | --- |
| FTS와 KURE 양쪽 누락 | 적격 집합·질문 표현·FTS 분석기·KURE subset과 인덱스 revision. 두 분기는 병렬 비교 대상이다. |
| RRF 이전에는 존재 | 원시 순위와 융합 후 반환 상한, 동점 정렬 |
| 관련성 제외 | 해당 Chunk의 실제 reason 코드, 상품·기관·금액·목적 및 부정 대조 사례 |
| 구체화 또는 READY 재검사 | 모호성 이벤트는 요청 전체, READY 탈락은 해당 Chunk, Generation 변경은 요청 전체에 적용 |
| 최종 선별과 Snapshot 사이에서 누락 | 마지막으로 통과한 단계와 Controller의 preview/clarification 경계. STALE만으로 승인 철회나 판본 변경을 특정할 수 없다. |
| 무관 근거 확정 | 확정 Claim의 사람 판정과 순위, 통과 사유, 이후 복수 상품 선택 및 Snapshot 자격을 역추적 |

각 경계에 Java 클래스·메서드와 저장소 상대 경로를 연결한다. KURE의 Java 진입점은 `KureRuntimeHttpClient.query`, Python 런타임은 `retrieval_runtime/runtime.py`의 `query`다. 코드를 연결한 위치와 결함이 입증된 위치는 구분한다.

실행별 run.json의 Run ID와 출력 경로 지문은 비공개 보관대장의 실제 디렉터리와 함께 보관한다. 시간은 Java Controller 호출 전후의 단일 요청 관측값으로, 정상·실패 상태별 중앙값과 최근접 순위 p95를 기록한다. 별도의 부하 시험은 필요하다. JVM·KURE CPU 시간 차이와 요청 전후 RSS는 프로세스 전체 관측이며 동시 작업의 영향을 받는다. 권한 부족은 null이다. PostgreSQL 자원과 순간 최대 메모리는 측정 범위 밖이다.

저장된 Trace를 재분석할 때에는 동일한 명세와 사람이 잠근 세 판정표를 사용한다. 아래 명령은 DB나 KURE를 연결하지 않는다. 캡처 해시나 분할이 다르면 출력을 만들기 전에 중단한다. 보관자는 Holdout 공개 승인 뒤에만 `--release-holdout`을 사용한다.

```powershell
python -B scripts/evaluation/baseline.py diagnose @inputs --judgments "$work\reviewed" --split regression --capture-dir "$work\before-regression" --output-dir "$work\before-regression-analysis"
```
