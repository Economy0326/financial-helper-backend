# 신규 금융정보 검색 평가

## 자료와 권한

등록표의 네 URL은 사용자가 지정한 후보다. 발행기관, 게시일, 판본, 재이용 조건은 확보한 자료와 대조해 기입한다. 기존 평가 결과, 등록 SQL, 합성 파서 Fixture만으로는 승인된 Corpus를 구성할 수 없다.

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
