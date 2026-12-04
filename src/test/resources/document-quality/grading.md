# 합성 원문 Chunk RAG 평가 규약 v1

문서 6종은 개발에 사용한 합성 자료다. 이번의 새 질문 40개는 dev 8개와 final 32개로 구분한다. 이전 검색 14문항 및 기존 루프백 시나리오는 회귀 자산이다. 새 질문에도 같은 문서의 사실이 반복되므로 새 질문에 대한 평가만 가능하다. 두 후속 발화는 지정한 이전 사용자 발화에 연결하며 최초 답변의 성공 여부와 관계없이 재생한다. 대화 해결 성공은 최초 추가질문도 적절했을 때만 인정한다.

## 채점 순서

1. 호출 전에 freeze.sha256과 rubric.json을 확정한다. anchors는 합성 문서 별칭과 정규화 원문에서 단 한 번 등장하는 연속 구간이다. 실행기는 sources.json에 원문 및 Java UTF-16 시작 위치와 배타적 끝 위치를 기록한다. 금액 표는 행, 머리글, 단위를 함께 읽는다.
2. 독립 검토자는 먼저 blind-A.json의 질문, 원문 기준과 A만 읽고 human-grades.json을 채운다. 검증 모델의 판단을 정답으로 사용하지 않는다. correct는 기대 유형, 모든 필수 사실, 근거 연결과 금지 사실 검사를 충족할 때만 true다. 의미가 같은 일상 한국어, 숫자 표기, 정확한 단위 환산과 답변 순서 변경은 허용한다. 허용/거부의 방향, 단위, 예외, 시점이 바뀌면 실패다.
3. requirements_met에는 충족한 required 항목 수, correct_citations에는 반환한 인용 중 실제 설명을 뒷받침하는 수를 적는다. 사실이 맞아도 인용한 행이나 제도가 틀리면 해당 인용은 실패다. errors에는 unsupported, number_period_rate, condition_exception, table, effective_date, clarification_inappropriate 중 해당하는 항목을 모두 적는다. 오류가 없으면 빈 배열을 쓴다. 추가질문이면 clarification_appropriate에 true/false를 기록한다. 미채점은 null이다.
4. INSUFFICIENT는 관련 정보를 확인할 수 없다는 안전한 응답이다. 이미 충분한 원문이 있으면 오답이다. PARTIAL은 확인할 수 있는 사실을 제공하고 나머지 부족을 드러내야 한다. 질문에 없는 개인정보 요구는 실패다. CLARIFICATION의 required는 물어야 하는 정보이며 forbidden은 구체적인 실패 예다. 대상이 특정되지 않아도 두 유형을 함께 안내할 수 있는 모호한 문항이 있다. Q32는 사용자가 한 유형을 지정하려는 의도를 우선한 기준이다. 이 기준에 이견이 있으면 호출 전 승인하거나 평가 버전을 분리한다.
5. 같은 A가 B에서 공개된 경우 동일한 의미 점수를 이어 쓴다. 공개된 B에는 Backend 출처와 원문 위치도 있다. 차단은 유용한 정답 제공에 실패한 것으로 센다. 독립 검토로 잘못된 A를 의미 검증이 차단했다고 확인했을 때만 오류 차단으로 센다. 사전 검사·권한 변경·형식 오류·모델 장애는 따로 센다. 판단이 모호하면 note에 이유를 적고 correct를 null로 유지한다.
6. 주입한 초안은 별도로 평가한다. 10개 오류와 2개 정상 대조군은 사람이 미리 정한 초안이다. 해당 근거가 입력에 없으면 실행 불가로 남긴다. 이 12건을 자연 발생 오류율의 분모에 더하지 않는다.

## 결과 재현

각 실행은 새 build/reports/document-hybrid 하위 폴더를 쓴다. pairs.jsonl은 호출 단위 측정과 A/B 결과, sources.json은 합성 원문, review-cards.json은 근거 전달과 결과의 비교표다. 사람 채점 후 `python -B retrieval_runtime/tests/document_quality.py <실행폴더>`로 summary.json과 comparison.md를 갱신한다. 비어 있는 분모는 null이다. 루프백의 고정 답변으로 모델 성능을 추정할 수 없다.
