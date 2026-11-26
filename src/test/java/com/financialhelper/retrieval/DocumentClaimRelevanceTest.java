package com.financialhelper.retrieval;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

class DocumentClaimRelevanceTest {
    @Test void aRequestedFormMustIdentifyTheProcedureInTheApprovedPassage() {
        String question = "가상상품 이용 중 어느 서식으로 환급 신청을 하나요?";
        String title = "가상상품 이용 안내";
        assertThat(DocumentClaimRelevance.supports(question, title, "환급 신청서를 창구에 제출합니다.")).isTrue();
        for (String unrelated : List.of("창구에서 가입 신청이나 해제를 할 수 있습니다.",
                "환급 신청이 가능합니다. 가입 신청서는 창구에 있습니다.",
                "다른상품의 환급 신청서를 제출합니다.")) {
            assertThat(DocumentClaimRelevance.candidateReason(true, true, question, title, unrelated, null, title).accepted()).isFalse();
            assertThat(DocumentClaimRelevance.purposesCoveredByEvidence(question, unrelated)).isEmpty();
        }
        String generic = "가상상품에서 신청을 접수합니다.";
        assertThat(DocumentClaimRelevance.candidateReason(true, true, question, "가상상품·다른상품",
                generic, null, generic).accepted()).isFalse();
        assertThat(DocumentClaimRelevance.supports("가상상품 가입 신청은 어떻게 하나요?", title,
                "가상상품 가입 신청은 창구에서 접수합니다.")).isTrue();
    }

    @Test void reviewNotificationRequiresBothTimeAndDeliveryInTheRefinancingSource() {
        String q = "주택대출 갈아타기 심사 결과는 언제 알려 주나요?";
        String body = "3일간 심사한 뒤 심사 결과를 문자로 통지합니다.";
        assertThat(DocumentClaimRelevance.supports(q, "주택담보대출 갈아타기", body)).isTrue();
        assertThat(DocumentClaimRelevance.supports(q, "개인사업자 대출 갈아타기", body)).isFalse();
        assertThat(DocumentClaimRelevance.supports(q, "주담대 갈아타기", "심사 결과를 문자로 통지합니다.")).isFalse();
    }

    @Test void aBusinessServiceComparisonMustExplainTheCostOrThePlatformScopeAskedAbout() {
        String title = "개인사업자 대출 갈아타기";
        String cost = "신규 대출의 이자와 기존 대출의 중도상환 수수료를 비교합니다.";
        String coverage = "플랫폼과 제휴한 은행의 대출상품을 비교할 수 있습니다.";
        String priceQuestion = "사업자 대출을 갈아타면 금리를 보고 뭘 비교해야 할까요?";
        String platformQuestion = "사업자 신용대출을 옮기면 앱에서 모든 은행 상품을 보나요?";
        assertThat(DocumentClaimRelevance.supports(priceQuestion, title, cost)).isTrue();
        assertThat(DocumentClaimRelevance.supports(priceQuestion, "전세대출 갈아타기", cost)).isFalse();
        assertThat(DocumentClaimRelevance.candidateReason(true, false, platformQuestion, title, coverage, null,
                "개인사업자 신용대출에 관한 승인 정보").accepted()).isTrue();
        assertThat(DocumentClaimRelevance.candidateReason(true, false, platformQuestion, title, coverage, null, title).accepted()).isFalse();
        assertThat(DocumentClaimRelevance.supports(priceQuestion, title, coverage)).isFalse();
    }
    @Test void namedLeaseDocumentsDoNotMatchGenericFilingInstructionsOrBusinessLoans() {
        String q = "전세대출을 옮길 때 소득 증빙과 임대차계약서를 직접 보내나요?";
        String title = "주담대·전세대출 갈아타기";
        assertThat(DocumentClaimRelevance.requestedPurposes(q)).containsExactly("필요 서류");
        for (String passage : List.of("소득 증빙 서류는 온라인으로 확인합니다.", "임대차계약서 등 서류를 촬영합니다.")) {
            assertThat(DocumentClaimRelevance.candidateReason(true, false, q, title, passage, null, title + passage).accepted()).isTrue();
            assertThat(DocumentClaimRelevance.candidateReason(true, false, q, "사업자 대출", passage, null, passage).accepted()).isFalse();
        }
        assertThat(DocumentClaimRelevance.candidateReason(true, false, q, title, "서류를 확인합니다.", null, title).accepted()).isFalse();
        String upload = "전세 임대차계약서 등 서류를 직접 촬영해 제출합니다.";
        assertThat(DocumentClaimRelevance.supports(q, title, upload)).isTrue();
        assertThat(DocumentClaimRelevance.supports(q, title, upload.replace("전세", "사업장"))).isFalse();
    }
    @Test void namedGuaranteeConditionMustBelongToTheLeaseLoan() {
        String q = "전세대출을 옮길 때 보증기관이 다르면 되나요?";
        String title = "주택담보·전세대출 갈아타기";
        String evidence = "전세대출은 기존 보증기관과 동일한 보증기관의 보증이 필요합니다.";
        assertThat(DocumentClaimRelevance.supports(q, title, evidence)).isTrue();
        assertThat(DocumentClaimRelevance.supports(q, title, evidence.replace("전세대출", "주택담보대출"))).isFalse();
        assertThat(DocumentClaimRelevance.supports(q, "사업자 대출", evidence)).isFalse();
        assertThat(DocumentClaimRelevance.supports(q.replace("옮길 때", "새봄은행으로 옮길 때"), title, evidence)).isFalse();
    }

    @Test void liftingAndReinstatingBlockRequiresTheSecondActionInEvidence() {
        String q = "여신거래 차단을 풀고 다시 걸 수 있나요?";
        String body = "차단 해제 이후 재신청이 가능합니다.";
        assertThat(DocumentClaimRelevance.supports(q, "여신거래 안심차단", body)).isTrue();
        assertThat(DocumentClaimRelevance.supports(q, "오픈뱅킹 안심차단", body)).isFalse();
        assertThat(DocumentClaimRelevance.supports(q, "여신거래 안심차단", "차단 해제가 가능합니다.")).isFalse();
    }

    @Test void paymentEffectNeedsTheOpenBankingPaymentChannel() {
        String q = "오픈뱅킹 기반 간편결제를 안심차단 후에도 계속 쓸 수 있나요?";
        String title = "오픈뱅킹 안심차단";
        assertThat(DocumentClaimRelevance.supports(q, title, "오픈뱅킹 기반 간편결제가 제한될 수 있습니다.")).isTrue();
        assertThat(DocumentClaimRelevance.supports(q, title, "계좌 등록이 제한됩니다.")).isFalse();
    }

    @Test void aCompletedContractAloneDoesNotIdentifyTheSettlementService() {
        String q = "사업자 대출 갈아타기 계약을 마쳤어요. 기존 은행에 직접 송금해야 하나요?";
        assertThat(DocumentClaimRelevance.needsContractConfirmation(q)).isTrue();
        String stated = "개인사업자 대출 갈아타기 서비스를 통해 계약을 체결했어요. 기존 은행에 직접 송금해야 하나요?";
        assertThat(DocumentClaimRelevance.needsContractConfirmation(stated)).isFalse();
        assertThat(DocumentClaimRelevance.needsContractConfirmation(stated.replace("체결했어요.", "체결했나요?"))).isTrue();
        assertThat(DocumentClaimRelevance.supports(q, "개인사업자 대출 갈아타기", "개인사업자의 기존 대출은 자동 상환됩니다.")).isTrue();
        assertThat(DocumentClaimRelevance.supports(q, "개인사업자 대출 갈아타기", "직접 송금해야 합니다.")).isFalse();
    }
    @Test void leaseRenewalWindowCannotBeAnsweredByGenericApplicationInstructions() {
        String q = "전세 계약을 연장할 때 대출 신청 기간은 언제인가요?";
        String timing = "전세 계약을 갱신할 때는 만기 한 달 전부터 신청할 수 있습니다.";
        assertThat(DocumentClaimRelevance.supports(q, "주담대·전세대출 안내", timing)).isTrue();
        assertThat(DocumentClaimRelevance.supports(q, "사업자 대출 신청", "대출 신청은 은행 앱에서 합니다.")).isFalse();
        assertThat(DocumentClaimRelevance.supports(q, "주담대·전세대출 안내", "주담대는 만기 한 달 전부터 신청합니다.")).isFalse();
        assertThat(DocumentClaimRelevance.supports(q, "전세대출 안내", "전세 계약을 갱신할 때는 앱에서 신청합니다.")).isFalse();
        assertThat(DocumentClaimRelevance.supports(q, "주담대·전세대출 안내", "전세 계약을 갱신해도, 주담대는 만기 한 달 전부터 신청합니다.")).isFalse();
        assertThat(DocumentClaimRelevance.supports(q, "전세대출 안내", "전세 계약을 갱신하면 잔액 이내로 신청합니다.")).isFalse();
        assertThat(DocumentClaimRelevance.supports("새봄은행 전세 계약을 연장할 때 신청 기간은?", "새봄은행·다른은행 안내", timing)).isFalse();
    }

    @Test void branchFilingNeedsBothTheNamedBorrowerAndAnInPersonDocumentRoute() {
        String q = "개인사업자인 부모님이 서류를 앱에 올리기 어려운데 영업점에서 낼 수도 있나요?";
        String body = "개인사업자는 영업점을 방문하여 관련 서류를 제출할 수 있습니다.";
        assertThat(DocumentClaimRelevance.supports(q, "개인사업자 대출 안내", body)).isTrue();
        assertThat(DocumentClaimRelevance.supports(q, "전세대출 안내", "영업점에서 서류를 제출합니다.")).isFalse();
        assertThat(DocumentClaimRelevance.supports(q, "개인사업자 대출 안내", "서류는 앱에 올리세요. 영업점에서 금리를 확인하세요.")).isFalse();
    }

    @Test void inflectedPaymentVerbIsNotARestrictionOrAmountQuestion() {
        assertThat(DocumentClaimRelevance.requestedPurposes("앱에서 결제한대요")).isEmpty();
        assertThat(DocumentClaimRelevance.requestedPurposes("이체가 제한되나요?")).contains("이용 제한");
        assertThat(DocumentClaimRelevance.requestedPurposes("심사 결과를 얼마나 기다려야 하나요?")).doesNotContain("금액·한도");
    }
    // The same inputs are used to compare the original and revised product decisions.
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', value = {
            "가상상품 금액은?|가상상품|운전자금은 7억 원 이하입니다.|PURPOSE_MATCH",
            "가상상품에 가입하면 어떻게 되나요?|가상상품|기존 거래가 중단됩니다.|PURPOSE_MATCH",
            "가상상품 한도는?|가상상품|한도는 남은 잔액 이내입니다.|PURPOSE_MATCH",
            "가상은행 가상상품 한도는?|가상은행 가상상품|한도는 7만 원입니다.|PURPOSE_MATCH",
            "가상상품 한도는?|가상상품|한도 안내는 3월에 게시합니다.|AMOUNT_EXPRESSION_MISSING",
            "가상상품 한도는?|가상상품|한도 문의는 기관 번호 123으로 합니다.|AMOUNT_EXPRESSION_MISSING",
            "가상상품 한도는?|별도상품|별도상품 한도는 7만 원입니다.|CONTEXT_ANCHOR_MISMATCH",
            "가상상품에 가입하면 어떻게 되나요?|가상상품|앱에서 신청합니다.|PURPOSE_EVIDENCE_MISSING",
            "가상상품 한도는?|가상상품·별도상품|한도는 남은 잔액 이내입니다.|MULTI_SUBJECT_UNRESOLVED",
            "가상상품 7억 한도는?|별도상품|일반 안내입니다.|QUESTION_NUMBER_MISMATCH",
            "가상상품 가입하면 어떤 거래가 차단되나요?|별도상품|가상상품 신규 거래가 차단됩니다.|RESTRICTION_TITLE_MISMATCH",
            "가상상품 앱은?|별도상품|일반 안내입니다.|KEYWORD_NOT_CONFIRMED",
            "가상상품 서류와 한도는?|가상상품|자료를 제출합니다.|PURPOSE_MATCH",
            "가상상품은 어떻게 신청하나요?|가상상품·별도상품|앱에서 신청합니다.|GENERAL_PROCEDURE"
    })
    void recordsCurrentDecision(String question, String title, String body, DocumentClaimRelevance.Reason expected) {
        var actual = DocumentClaimRelevance.candidateReason(DocumentClaimRelevance.hasKnownPurpose(question),
                false, question, title, body, null, title + " " + body);
        assertThat(actual).isEqualTo(expected);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', value = {
            "새봄대출 한도는?|새봄대출|새봄대출은 10억 원 이하입니다.|true",
            "새봄대출 한도는?|새봄대출|잔여 대출 금액 이내로 제한됩니다.|true",
            "새봄대출 한도는?|새봄대출|한도 변경은 2027년 1월에 시행됩니다.|false",
            "새봄대출 한도는?|새봄대출|한도 안내 행사의 참가비는 3만 원 이하입니다.|false",
            "새봄대출 한도는?|새봄대출|이체 수수료는 5천 원 이하입니다.|false",
            "새봄대출 한도는?|새봄대출|누적 취급액은 10억 원입니다.|false",
            "새봄대출 한도는?|새봄대출|가을대출의 한도는 3억 원입니다.|false",
            "새봄대출 한도는?|새봄대출·가을대출|두 상품의 한도는 각각 1억 원과 2억 원입니다.|false",
            "새봄대출 한도는?|새봄대출·가을대출|새봄대출과 가을대출의 한도는 각각 1억 원과 2억 원입니다.|false",
            "새봄대출 한도는?|새봄대출·가을대출|새봄대출은 2억 원 이하입니다.|true",
            "새봄은행 새봄대출 한도는?|새봄은행 새봄대출|가을은행의 한도는 3억 원입니다.|false",
            "별빛서비스에 가입한 후 기존 계좌는 어떻게 되나요?|별빛서비스|기존 계좌의 출금이 중단됩니다.|true",
            "별빛서비스에 가입한 후 기존 계좌는 어떻게 되나요?|별빛서비스|영업점에서 가입을 신청합니다.|false",
            "별빛서비스 가입 방법은?|별빛서비스|앱에서 가입을 신청합니다.|true",
            "별빛서비스 가입 방법은?|별빛서비스|가입하면 기존 계좌의 거래가 중단됩니다.|false",
            "별빛서비스 가입 방법은?|별빛서비스|신청 후 기존 계좌의 출금이 중단됩니다.|false",
            "별빛서비스에 가입하면 기존 계좌는 어떻게 되나요?|별빛서비스|신규 계좌의 개설이 제한됩니다.|false"
    })
    void financialBoundary(String question, String title, String body, boolean shouldPass) {
        var reason = DocumentClaimRelevance.candidateReason(DocumentClaimRelevance.hasKnownPurpose(question),
                false, question, title, body, null, title + " " + body);
        assertThat(reason.accepted()).as("candidate reason %s", reason).isEqualTo(shouldPass);
    }

    @Test void coverageAndSelectionUseTheSameEvidenceBoundaries() {
        String question = "새봄대출의 한도는?";
        for (String body : java.util.List.of("대출은 2억 원 이하입니다.", "잔여 대출 금액 이내로 제한됩니다.")) {
            assertThat(DocumentClaimRelevance.purposesCoveredByEvidence(question, body)).contains("금액·한도");
            assertThat(DocumentClaimRelevance.availablePurposes(body)).contains("금액·한도");
        }
        assertThat(DocumentClaimRelevance.availablePurposes("한도 공지는 4월에 게시됩니다.")).doesNotContain("금액·한도");
        assertThat(DocumentClaimRelevance.purposesCoveredByEvidence("별빛서비스 가입 방법은?", "가입하면 거래가 중단됩니다.")).isEmpty();
    }

    @Test void incidentalAmountsAndOtherAccountStatesCannotSupplyTheRequestedLimitOrEffect() {
        assertThat(DocumentClaimRelevance.supports("새봄대출 한도는?", "새봄대출", "5천 원 이하의 대출 수수료를 면제합니다.")).isFalse();
        assertThat(DocumentClaimRelevance.supports("새봄대출 한도는?", "새봄대출", "5천 원 이하의 대출 이자를 지원합니다.")).isFalse();
        assertThat(DocumentClaimRelevance.supports("초록 대출 한도는?", "초록·보라 대출", "초록 및 보라 대출 한도는 각각 2억 원과 3억 원입니다.")).isFalse();
        String workingCapital = "2억 원 이하의 운전자금대출을 취급합니다.";
        assertThat(DocumentClaimRelevance.supports("운전자금대출 금액은?", "운전자금대출", workingCapital)).isTrue();
        assertThat(DocumentClaimRelevance.supports("새봄대출 금액은?", "새봄대출", workingCapital)).isFalse();
        assertThat(DocumentClaimRelevance.match("새봄대출 1억 한도는?", "새봄대출", "새봄대출은 11억 원 이하입니다.", null).reason())
                .isEqualTo(DocumentClaimRelevance.Reason.QUESTION_NUMBER_MISMATCH);
        assertThat(DocumentClaimRelevance.supports("새봄은행 일반 대출 한도는?", "가을은행 일반 대출", "대출 한도는 2억 원입니다.")).isFalse();
        String question = "별빛서비스에 가입하면 기존 계좌는 어떻게 되나요?";
        assertThat(DocumentClaimRelevance.supports(question, "별빛서비스", "기존 계좌는 유지되며 신규 계좌의 개설이 제한됩니다.")).isFalse();
        assertThat(DocumentClaimRelevance.supports(question, "별빛서비스", "신규 등록은 차단되며 기존 계좌의 출금도 중단됩니다.")).isTrue();
        assertThat(DocumentClaimRelevance.supports(question, "별빛서비스", "기존 계좌의 거래 중단을 예방하기 위한 안내입니다.")).isFalse();
        assertThat(DocumentClaimRelevance.supports(question, "별빛서비스", "해제 후 기존 계좌의 거래가 중단됩니다.")).isFalse();
        assertThat(DocumentClaimRelevance.supports("별빛서비스 가입 방법은?", "별빛서비스", "가입하면 신규 계좌 신청이 제한됩니다.")).isFalse();
        for (String unsupported : java.util.List.of("별빛서비스 가입 후 환율 전망은?", "별빛서비스에 가입하면 환율은 어떻게 되나요?")) {
            String body = "앱에서 가입을 신청합니다.";
            assertThat(DocumentClaimRelevance.candidateReason(DocumentClaimRelevance.hasKnownPurpose(unsupported),
                    true, unsupported, "별빛서비스", body, null, body)).isEqualTo(DocumentClaimRelevance.Reason.NO_KNOWN_PURPOSE);
        }
    }

    @Test void purposesComeFromApprovedTextAndDoNotDuplicateMethod() {
        assertThat(DocumentClaimRelevance.availablePurposes("앱에서 신청하고 필요한 서류를 제출합니다."))
                .contains("신청", "필요 서류").doesNotContain("방법");
        assertThat(DocumentClaimRelevance.availablePurposes("일반적인 안내입니다.")).isEmpty();
    }
    @Test void generalProcedureUsesApprovedDocumentSubjectButNotProductConditions() {
        String document = "가상상품과 다른상품을 이용할 수 있습니다.";
        String title = "가상상품·다른상품 안내";
        assertThat(DocumentClaimRelevance.generalProcedureReference("가상상품은 어떻게 신청하나요?", title, document, "앱에서 신청합니다.")).isTrue();
        assertThat(DocumentClaimRelevance.generalProcedureReference("제삼상품은 어떻게 신청하나요?", title, document, "앱에서 신청합니다.")).isFalse();
        assertThat(DocumentClaimRelevance.generalProcedureReference("가상상품은 어떻게 신청하나요?", title, document, "다른상품만 신청할 수 있습니다. 3개월 이내에 신청합니다.")).isFalse();
        assertThat(DocumentClaimRelevance.generalProcedureReference("가상상품은 어떻게 신청하나요?", title, document, "다른상품만 신청할 수 있습니다.")).isFalse();
        assertThat(DocumentClaimRelevance.generalProcedureReference("가상상품은 어떻게 신청하나요?", title, document, "다른상품 신청은 앱에서 합니다.")).isFalse();
        assertThat(DocumentClaimRelevance.generalProcedureReference("가상상품 서류는 무엇인가요?", title, document, "가상 서류, 다른상품 서류 등을 제출합니다.")).isFalse();
        assertThat(DocumentClaimRelevance.generalProcedureReference("가상상품은 얼마 후 가능한가요?", title, document, "앱에서 신청합니다.")).isFalse();
    }
    @Test void singleSubjectSectionCanIdentifyClaimWithinMultiSubjectDocument() {
        assertThat(DocumentClaimRelevance.matchedPurposesInSection("가상상품 신청 방법은?", "가상상품·다른상품 안내", "앱에서 신청합니다.", "가상상품"))
                .containsExactly("신청");
        assertThat(DocumentClaimRelevance.matchedPurposesInSection("가상상품 신청 방법은?", "가상상품·다른상품 안내", "앱에서 신청합니다.", "다른상품"))
                .isEmpty();
        assertThat(DocumentClaimRelevance.matchedPurposesInSection("가상상품 신청 방법은?", "가상상품·다른상품 안내", "앱에서 신청합니다.", null))
                .isEmpty();
    }
    @Test void effectAndTransactionQuestionsRequireRelatedApprovedEvidence() {
        assertThat(DocumentClaimRelevance.matchedPurposes("가상거래 안심서비스에 가입하면 점수가 떨어지나요?", "가상거래 안심서비스 안내", "신용평점에는 영향을 미치지 않습니다."))
                .containsExactly("영향");
        assertThat(DocumentClaimRelevance.matchedPurposes("가상거래 안심서비스에서 어떤 금융거래가 차단되나요?", "가상거래 안심서비스 안내", "신규 거래가 차단됩니다."))
                .containsExactly("이용 제한");
        assertThat(DocumentClaimRelevance.matchedPurposes("가상거래 안심서비스에서 어떤 금융거래가 차단되나요?", "다른거래 안심서비스 안내", "가상거래 안심서비스와 함께 거래가 차단됩니다."))
                .isEmpty();
    }
    @Test void oneUnmatchedSubjectWordDoesNotHideApprovedProcedure() {
        assertThat(DocumentClaimRelevance.matchedPurposes("가상사업자 전용대출 갈아타기 신청은 어떻게 하나요?", "가상사업자 대출 갈아타기", "은행 앱에서 신청합니다."))
                .containsExactly("신청");
    }
    @Test void titleProvidesScopeButClaimMustAnswerPurpose() {
        assertThat(DocumentClaimRelevance.supports("가상상품 수수료가 있나요?", "가상상품 안내", "기존 수수료를 비교하세요.")).isTrue();
        assertThat(DocumentClaimRelevance.supports("가상상품 수수료가 있나요?", "가상상품 안내", "가입 안내입니다.")).isFalse();
    }
    @Test void unknownOrMixedSubjectAndUnsupportedNumbersFailClosed() {
        assertThat(DocumentClaimRelevance.supports("다른상품 수수료가 있나요?", "가상상품 안내", "기존 수수료를 비교하세요.")).isFalse();
        assertThat(DocumentClaimRelevance.supports("가상상품 10억 한도는 얼마인가요?", "가상상품 안내", "한도는 1억 원입니다.")).isFalse();
    }
    @Test void amountQuestionsRequireNumbersAndAllRequestedPurposes() {
        assertThat(DocumentClaimRelevance.supports("가상상품 한도는 얼마인가요?", "가상상품 안내", "한도 변경 이유를 설명합니다.")).isFalse();
        assertThat(DocumentClaimRelevance.supports("가상상품 신청하고 해제하나요?", "가상상품 안내", "신청할 수 있습니다.")).isFalse();
        assertThat(DocumentClaimRelevance.supports("가상상품 신청하고 해제하나요?", "가상상품 안내", "신청 및 해제할 수 있습니다.")).isTrue();
    }
    @Test void separateClaimsCanCoverDifferentRequestedPurposes() {
        String question = "가상상품에 필요한 서류와 이용 시간은 어떻게 되나요?";
        assertThat(DocumentClaimRelevance.requestedPurposes(question)).containsExactly("필요 서류", "이용 시간");
        assertThat(DocumentClaimRelevance.matchedPurposes(question, "가상상품 안내", "신청 서류를 제출합니다."))
                .containsExactly("필요 서류");
        assertThat(DocumentClaimRelevance.matchedPurposes(question, "가상상품 안내", "이용 시간은 오전 9시부터 오후 4시까지입니다."))
                .containsExactly("이용 시간");
        assertThat(DocumentClaimRelevance.matchedPurposes(question, "다른상품 안내", "이용 시간은 오전 9시부터 오후 4시까지입니다."))
                .isEmpty();
    }
    @Test void conditionalEnrollmentIsNotARequestForEnrollmentInstructions() {
        String question = "가상상품에 가입하면 어떤 기능이 제한되나요?";
        assertThat(DocumentClaimRelevance.requestedPurposes(question)).containsExactly("이용 제한");
        assertThat(DocumentClaimRelevance.matchedPurposes(question, "가상상품 안내", "영업점에서 가입할 수 있습니다."))
                .isEmpty();
        assertThat(DocumentClaimRelevance.matchedPurposes(question, "가상상품 안내", "가입하면 거래가 중단됩니다."))
                .containsExactly("이용 제한");
    }
    @Test void enumeratedTitleCannotTransferAnotherProductToAClaim() {
        assertThat(DocumentClaimRelevance.matchedPurposes("가상상품 수수료가 있나요?", "가상상품과 다른상품 안내", "다른상품의 수수료를 확인하세요."))
                .isEmpty();
    }
}
