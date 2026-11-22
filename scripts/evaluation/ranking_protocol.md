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
