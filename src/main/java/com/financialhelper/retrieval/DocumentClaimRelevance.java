package com.financialhelper.retrieval;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** A conservative, deterministic check over the document title and approved claim text only. */
final class DocumentClaimRelevance {
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");
    private static final Pattern NUMBER_TOKEN = Pattern.compile("[\\p{L}\\p{N}]+(?:\\.\\d[\\p{L}\\p{N}]*)*");
    private static final Pattern NUMBER_COMMA = Pattern.compile("(?<=\\d),(?=\\d)");
    private static final String WON = "(?<![\\d.,])[0-9]+(?:,[0-9]{3})*(?:\\.[0-9]+)?\\s*(?:조|억|천만|백만|십만|만|천|백)?\\s*원";
    private static final String BOUND = "(?:이하|이내|미만|이상|초과|까지)";
    private static final Pattern SENTENCE_BREAK = Pattern.compile("[;!?\\n]|\\.(?!\\d)");
    private static final String FORM = "(?:서식|양식|(?:신청|청구|신고|접수)서)";
    private static final Pattern FORM_REQUEST = Pattern.compile(
            "(?:어느|어떤|무슨)\\s*(?:[가-힣]+\\s+){0,2}" + FORM + "(?!류|비스)"
            + "|" + FORM + "(?:은|는|이|가|을|를|으로|로)?\\s*(?:$|어디|무엇|뭐|필요|알려|찾|받을|다운로드)");
    private static final String QUALIFIED_ACTION = "(?<![가-힣])([가-힣]{2,}?)(?:을|를)?\\s*(신청|청구|신고|접수)";
    private static final Pattern FORM_ACTION = Pattern.compile(QUALIFIED_ACTION);
    private static final Pattern NAMED_FORM = Pattern.compile(QUALIFIED_ACTION
            + "(?:서|(?:용|에\\s*필요한)?\\s*(?:서식|양식))(?=$|[^가-힣]|으로|입니다|[은는이가을를의로])");
    private static final Pattern OTHER_AMOUNT = Pattern.compile("수수료|참가비|연회비|이용료|보증료|누적\\s*취급액");
    private static final Pattern SUBJECT_LIST = Pattern.compile("(?:와|과)\\s+|\\s+(?:및|또는)\\s+|[·,/]");
    private static final Pattern AMOUNT_CRITERION = Pattern.compile(
            "(?:한도|금액)(?:는|은|가|이|:)?\\s*(?:최대\\s*)?" + WON + "(?!금|인|가)"
            + "|(?:대출|상품|자금)(?:이|가|은|는)?\\s*(?:최대\\s*)?" + WON + "\\s*" + BOUND
            + "|" + WON + "\\s*" + BOUND + "(?:의|인)?\\s*(?:(?:운전|시설)자금(?:대출)?|신용대출|자금|대출)(?=[을를은는이가]|\\s*$)"
            + "|^\\s*" + WON + "\\s*" + BOUND + "(?:입니다|이다)?[.\\s]*$"
            + "|(?:(?:잔여|남은)\\s*(?:대출\\s*)?(?:금액|잔액)|(?:기존\\s*)?대출\\s*잔액)\\s*(?:이내|이하|까지)");
    private static final Pattern NAMED_SUBJECT = Pattern.compile(
            "(?<![\\p{L}\\p{N}])([가-힣A-Za-z0-9]+?(대출|상품|계좌|은행|금고|조합|기관|예금|적금))(?=$|[^\\p{L}\\p{N}]|으로|[이가은는을를의와과에])");
    private static final String AFTER = "\\s*(?:을\\s*)?(?:하면|한\\s*(?:후|뒤)|(?:이후|후)|시(?=\\s|에는|에도|$))";
    private static final String APPLICATION = "(?:신청|가입)(?!시)(?!(?:\\s*(?:을\\s*)?신청)?" + AFTER + ")";
    private static final String ACTION_SUFFIX = "(?!" + AFTER + "|\\s*(?:이|가|은|는)?\\s*(?:중단|차단|제한|정지))";
    private static final Pattern AFTER_ENROLLMENT = Pattern.compile("(?:신청|가입)" + AFTER);
    private static final String OUTCOME = "어떻게\\s*(?:되|돼|됩|바뀌|달라)";
    private static final Pattern ASKS_OUTCOME = Pattern.compile(OUTCOME);
    private static final Pattern EFFECT_QUESTION = Pattern.compile(AFTER_ENROLLMENT.pattern()
            + "(?:에는|에도|에)?\\s*(?:(?:(?:기존(?:에)?|이미)\\s*)?(?:등록(?:된|한|해\\s*둔)?\\s*)?"
            + "(?:계좌|거래|출금|이체|조회|이용)(?:은|는|이|가)?\\s*)?" + OUTCOME);
    private static final Pattern ACCOUNT_CLAUSE = Pattern.compile("[,;.!?\\n]|(?<=(?:되|하|있으)(?:며|지만|고))\\s+");
    private static final Pattern ACCOUNT_EFFECT = Pattern.compile("(?:계좌|거래|출금|이체|조회|등록).{0,24}"
            + "(?:(?:제한|중단|차단|정지)(?:됩|된|되|합|하|한)|불가(?:능)?(?:합|하|한|입))");
    private static final Pattern OTHER_STATE = Pattern.compile("해제|해지|(?:가입|신청)\\s*전");
    private record Purpose(String label, Pattern query, Pattern evidence) {}
    private static final Purpose APPLICATION_WINDOW = purpose("신청 기간",
            "신청\\s*(?:가능\\s*)?(?:기간|기한|시기)", "(?:만기|갱신|신청).{0,60}(?:만기|갱신일|신청일|영업일|일|주|달|개월|년)\\s*(?:이?전|이?후|이내|부터|까지)");
    private static final Purpose BRANCH_FILING = purpose("방문 서류 제출", "영업점|지점",
            "(?:영업점|지점).{0,35}(?:서류|자료).{0,12}(?:제출|접수)");
    private static final Pattern RENEWAL = Pattern.compile("연장|갱신");
    private static final Pattern LEASE_RENEWAL = Pattern.compile("전세\\s*(?:임대차\\s*)?계약[을를의이]?\\s*(?:연장|갱신)");
    private static final Pattern CLAUSE_BREAK = Pattern.compile("[,;!?\\n]|\\.(?!\\d)|지만\\s|반면|한편");
    private static final Purpose GUARANTOR = purpose("보증기관 조건", "보증\\s*기관",
            "전세\\s*대출[^.!?\\n]*보증\\s*기관[^.!?\\n]*(?:동일|같은)[^.!?\\n]*보증\\s*기관");
    private static final Purpose REENROLL = purpose("차단 해제 후 재신청",
            "(?:해제|풀었|풀고|풀어).{0,28}(?:재신청|다시\\s*(?:신청|걸|차단))", "(?:차단\\s*)?해제.{0,18}재신청");
    private static final Purpose SETTLEMENT = purpose("기존 대출 상환",
            "(?:기존|예전|이전).{0,18}(?:은행|대출).{0,26}(?:송금|상환|갚)",
            "개인사업자[^.!?\\n]*기존\\s*대출[^.!?\\n]*자동[^.!?\\n]*상환");
    private static final Purpose PAYMENT_EFFECT = purpose("오픈뱅킹 기반 간편결제 이용",
            "(?:계속|전처럼|그대로)\\s*(?:쓸|사용할|이용할)\\s*수\\s*(?:있|없)",
            "오픈뱅킹\\s*기반\\s*간편결제[^.!?\\n]*(?:중단|제한)");
    private static final Purpose REVIEW_NOTICE = purpose("심사 결과 안내",
            "심사.{0,24}(?:결과|통지|연락)",
            "\\d+\\s*(?:[∼~–-]\\s*\\d+\\s*)?(?:영업일|일)[^.!?\\n]*심사\\s*결과[^.!?\\n]*(?:문자|알림|통지)");
    private static final Purpose REFINANCING_COST = purpose("갈아타기 비용 비교",
            "(?:뭘|무엇을?|어떤\\s*(?:비용|항목)(?:을|들을)?)\\s*비교|(?:돈|비용|이자)(?:을|를)?\\s*(?:아끼|절약|절감)",
            "(?:이자|금리)[^.!?\\n]*중도상환\\s*수수료[^.!?\\n]*비교");
    private static final Purpose PLATFORM_COVERAGE = purpose("비교 플랫폼의 은행 범위",
            "(?:모든|전체|제휴)\\s*은행|(?:비교|조회).{0,10}범위",
            "플랫폼과\\s*제휴(?:한|된)\\s*은행의?\\s*(?:대출)?상품");
    private static final java.util.Map<Purpose,String> REQUIRED_PRODUCT = java.util.Map.of(
            GUARANTOR, "전세대출", REENROLL, "여신거래", SETTLEMENT, "개인사업자", PAYMENT_EFFECT, "오픈뱅킹",
            REVIEW_NOTICE, "주담대", REFINANCING_COST, "개인사업자", PLATFORM_COVERAGE, "개인사업자");
    private static final Pattern GUARANTOR_COMPARISON = Pattern.compile("달라|다른|다르|같아|같은|동일");
    private static final Pattern LEASE_DOCUMENT_FILING = Pattern.compile(
            "전세\\s*(?:임대차\\s*)?계약서(?:\\s*등)?(?:\\s*서류)?[을를]?\\s*직접\\s*(?:촬영|제출)");
    static final String CONFIRM_CONTRACT = "개인사업자 대출 갈아타기 계약 확인";
    private static final Pattern CONFIRMED_SERVICE = Pattern.compile(
            "개인사업자\\s*(?:신용)?대출\\s*갈아타기\\s*서비스(?:로|에서|를\\s*(?:이용해|통해))\\s*(?:대출\\s*)?(?:계약|약정)(?:을|까지)?\\s*(?:체결했|마쳤|끝냈|했)(?:습니다|어요)[.!](?:\\s|$)");
    private static final List<Purpose> PURPOSES = List.of(
            purpose("신청", APPLICATION, "(?:" + APPLICATION + "|접수)" + ACTION_SUFFIX),
            purpose("방법", "어떻게|방법|절차", "(?:신청|접수|절차)" + ACTION_SUFFIX),
            purpose("해제", "해제|해지", "해제|해지"),
            purpose("비용", "수수료|비용", "수수료|비용"),
            purpose("금액·한도", "한도|금액|얼마(?!나\\s*(?:기다|걸리|걸려))", "한도|금액"),
            purpose("제외·예외", "제외|예외", "제외|예외|대상이 아니"),
            purpose("필요 서류", "서류|준비물|소득\\s*(?:증명|증빙)|(?:전세|임대차)\\s*계약서", "서류|자료|증명"),
            purpose("이용 시간", "시간|운영시간", "시간|시부터|시까지|영업일"),
            purpose("영향", "영향|하락|떨어|불이익", "영향|하락|떨어|불이익"),
            purpose("이용 제한", "못\\s*쓰|(?<!결)제한|(?:어떤|무슨).{0,20}거래.{0,12}차단", "제한|중단|불가|불가능|등록.{0,8}차단|거래.{0,8}차단"));

    private static Purpose purpose(String label, String query, String evidence) {
        return new Purpose(label, Pattern.compile(query), Pattern.compile(evidence));
    }

    // Use the existing restriction purpose in the response; its anchor starts at enrollment.
    private static final Purpose ENROLLMENT_EFFECT = new Purpose("이용 제한", EFFECT_QUESTION, ACCOUNT_EFFECT);

    private static boolean evidenceMatches(Purpose purpose, String body, String question) {
        if (purpose == APPLICATION_WINDOW || purpose == BRANCH_FILING) {
            return CLAUSE_BREAK.splitAsStream(body).anyMatch(clause -> purpose.evidence().matcher(clause).find()
                    && (purpose != APPLICATION_WINDOW || !RENEWAL.matcher(question).find() || RENEWAL.matcher(clause).find())
                    && (purpose != APPLICATION_WINDOW || !LEASE_RENEWAL.matcher(question).find() || LEASE_RENEWAL.matcher(clause).find()));
        }
        if (purpose.label().equals("금액·한도")) {
            return SENTENCE_BREAK.splitAsStream(body).anyMatch(sentence ->
                    !OTHER_AMOUNT.matcher(sentence).find() && AMOUNT_CRITERION.matcher(sentence).find());
        }
        if (purpose == ENROLLMENT_EFFECT) {
            boolean existing = question.contains("기존") || question.contains("이미");
            return SENTENCE_BREAK.splitAsStream(body).filter(sentence -> !OTHER_STATE.matcher(sentence).find())
                    .flatMap(ACCOUNT_CLAUSE::splitAsStream)
                    .anyMatch(clause -> ACCOUNT_EFFECT.matcher(clause).find() && (!existing
                            || (!clause.contains("신규") && !clause.contains("새로")
                            && (clause.contains("기존") || clause.contains("이미 등록")))));
        }
        return purpose.evidence().matcher(body).find();
    }

    private static boolean conflictingNamedSubject(String question, String body, String scopedText) {
        var requested = NAMED_SUBJECT.matcher(question);
        while (requested.find()) {
            if (scopedText != null && !scopedText.contains(compact(requested.group(1)))) return true;
            var subjects = NAMED_SUBJECT.matcher(body);
            while (subjects.find()) {
                if (requested.group(2).equals(subjects.group(2)) && !requested.group(1).equals(subjects.group(1)))
                    return true;
            }
        }
        return false;
    }

    // A document title can identify a service, but only the passage can identify its form.
    private static boolean lacksRequestedForm(String question, String body) {
        for (String sentence : SENTENCE_BREAK.split(question)) {
            if (!FORM_REQUEST.matcher(sentence).find()) continue;
            var actions = FORM_ACTION.matcher(sentence);
            if (!actions.find() || conflictingNamedSubject(question, body, null)) return true;
            do {
                var forms = NAMED_FORM.matcher(body);
                if (forms.results().noneMatch(form -> form.group(1).equals(actions.group(1))
                        && form.group(2).equals(actions.group(2)))) return true;
            } while (actions.find());
        }
        return false;
    }

    static boolean supports(String question, String title, String body) {
        List<String> requested = requestedPurposes(question);
        return !requested.isEmpty() && matchedPurposes(question, title, body).containsAll(requested);
    }

    static List<String> matchedPurposes(String question, String title, String body) {
        return matchedPurposesInSection(question, title, body, null);
    }

    static List<String> matchedPurposesInSection(String question, String title, String body, String section) {
        return match(question, title, body, section).purposes();
    }

    enum Reason {
        PURPOSE_MATCH, GENERAL_PROCEDURE, KEYWORD_CONFIRMED,
        MISSING_INPUT, NO_KNOWN_PURPOSE, QUESTION_NUMBER_MISMATCH, NO_ANCHOR,
        RESTRICTION_TITLE_MISMATCH, CONTEXT_ANCHOR_MISMATCH, MULTI_SUBJECT_UNRESOLVED,
        AMOUNT_EXPRESSION_MISSING, AMOUNT_DIGIT_MISSING, METHOD_EVIDENCE_MISSING,
        PURPOSE_EVIDENCE_MISSING, FORM_EVIDENCE_MISSING, KEYWORD_NOT_CONFIRMED, NOT_IN_ELIGIBLE_SET;

        boolean accepted() {
            return this == PURPOSE_MATCH || this == GENERAL_PROCEDURE || this == KEYWORD_CONFIRMED;
        }
    }

    record Match(List<String> purposes, Reason reason) {
        static Match rejected(Reason reason) { return new Match(List.of(), reason); }
    }

    static Match match(String question, String title, String body, String section) {
        return match(question, title, body, section, null);
    }

    private static Match match(String question, String title, String body, String section, String approvedDocumentText) {
        if (question == null || title == null || body == null) return Match.rejected(Reason.MISSING_INPUT);
        String q = question.toLowerCase(Locale.ROOT);
        if (lacksRequestedForm(q, body)) return Match.rejected(Reason.FORM_EVIDENCE_MISSING);
        String heading = section == null ? "" : section;
        String searchContext = compact(title + " " + heading + " " + body);
        List<Purpose> purposes = matchingPurposes(q);
        if (purposes.isEmpty()) return Match.rejected(Reason.NO_KNOWN_PURPOSE);
        if (purposes.contains(BRANCH_FILING) || purposes.contains(APPLICATION_WINDOW)) {
            var named = NAMED_SUBJECT.matcher(q);
            String namedScope = SUBJECT_LIST.matcher(title).find() ? compact(heading + " " + body) : searchContext;
            while (named.find()) {
                if (!namedScope.contains(compact(named.group(1)))) return Match.rejected(Reason.CONTEXT_ANCHOR_MISMATCH);
            }
            if (q.contains("개인사업자") && !searchContext.contains("개인사업자")) return Match.rejected(Reason.CONTEXT_ANCHOR_MISMATCH);
        }
        var numeric = NUMBER_TOKEN.matcher(NUMBER_COMMA.matcher(q).replaceAll(""));
        while (numeric.find()) {
            String token = numeric.group();
            if (token.matches(".*\\d.*") && !containsNumberToken(body, token))
                return Match.rejected(Reason.QUESTION_NUMBER_MISMATCH);
        }
        if (purposes.size() == 1 && purposes.getFirst().label().equals("필요 서류")
                && compact(q).contains("전세대출") && q.contains("계약서")
                && compact(title).contains("전세대출") && LEASE_DOCUMENT_FILING.matcher(body).find()
                && namedSubjectsMatch(q, searchContext)) {
            return new Match(List.of("필요 서류"), Reason.PURPOSE_MATCH);
        }
        Purpose scoped = scopedPurpose(q);
        if (scoped != null) {
            // An explicit condition in the question must have both a product scope and an approved passage.
            String product = REQUIRED_PRODUCT.get(scoped);
            String source = compact(title);
            if (scoped == REVIEW_NOTICE) source = source.replace("주택담보대출", "주담대");
            if (!source.contains(product) || !scoped.evidence().matcher(body).find()
                    || ((scoped == SETTLEMENT || scoped == REVIEW_NOTICE || scoped == REFINANCING_COST || scoped == PLATFORM_COVERAGE)
                    && !source.contains("갈아타기")))
                return Match.rejected(Reason.PURPOSE_EVIDENCE_MISSING);
            // Resolve only the general product name. A named bank still has to match the passage or its heading.
            String subjectContext = searchContext;
            if (scoped == REVIEW_NOTICE) subjectContext += "주택대출";
            if (scoped == PLATFORM_COVERAGE && approvedDocumentText != null
                    && compact(approvedDocumentText).contains("개인사업자신용대출")) subjectContext += "신용대출";
            if (!namedSubjectsMatch(q, subjectContext)) return Match.rejected(Reason.CONTEXT_ANCHOR_MISMATCH);
            // Leave compound requests to the existing purpose and scope checks.
            if (purposes.equals(List.of(scoped))) return new Match(List.of(scoped.label()), Reason.PURPOSE_MATCH);
        }
        int purposeStart = purposes.stream().mapToInt(p -> {
            var match = p.query().matcher(q);
            return match.find() ? match.start() : q.length();
        }).min().orElse(q.length());
        var matcher = WORD.matcher(q.substring(0, purposeStart));
        List<String> anchors = new ArrayList<>();
        while (matcher.find()) {
            String token = matcher.group();
            if (token.matches(".*\\d.*")) continue; // Already checked against the evidence above.
            if (token.matches(".*(신청|가입|해제|해지|수수료|비용|한도|금액|얼마|제외|예외|서류|준비물|시간|어디|어떤|어떻게|필요한|하나요|있나요|쓰나요|가능하|되나요).*")) continue;
            if (token.equals("이용") || token.matches("기능(이|은|을|의|도)?")) continue;
            token = token.replaceFirst("(에서도|에게도|으로는|에는|에도|에서|으로|에게|이라면|이라도|이면|하면|은|는|이|가|을|를|의|에|도)$", "");
            if (token.endsWith("사업자인")) token = token.substring(0, token.length() - 1);
            if (token.length() >= 2) anchors.add(token);
        }
        if (purposes.contains(BRANCH_FILING) && !anchors.contains("영업점") && q.contains("영업점")) anchors.add("영업점");
        if (anchors.isEmpty()) return Match.rejected(Reason.NO_ANCHOR);
        // Restrictions must be attributable to the named subject in the title;
        // a passing mention of another service in the body is not enough.
        if (purposes.stream().anyMatch(p -> p.label().equals("이용 제한"))
                && anchors.stream().filter(anchor -> compact(title).contains(compact(anchor))).count() < Math.min(2, anchors.size())) return Match.rejected(Reason.RESTRICTION_TITLE_MISMATCH);
        int required = Math.min(2, anchors.size());
        if (anchors.stream().filter(anchor -> searchContext.contains(compact(anchor))).count() < required) return Match.rejected(Reason.CONTEXT_ANCHOR_MISMATCH);
        // A title enumerating subjects is insufficient to assign an individual
        // claim to one of them: require the claim text itself to identify it.
        boolean singleSubjectSection = !heading.isBlank()
                && !SUBJECT_LIST.matcher(heading).find()
                && anchors.stream().allMatch(anchor -> compact(heading).contains(compact(anchor)));
        boolean multipleSubjects = SUBJECT_LIST.matcher(title).find();
        boolean explicitLeaseWindow = purposes.equals(List.of(APPLICATION_WINDOW)) && LEASE_RENEWAL.matcher(q).find()
                && evidenceMatches(APPLICATION_WINDOW, body, q);
        if (multipleSubjects && !explicitLeaseWindow
                && !singleSubjectSection && !anchors.stream().allMatch(anchor -> compact(body).contains(compact(anchor)))) return Match.rejected(Reason.MULTI_SUBJECT_UNRESOLVED);
        List<String> matched = new ArrayList<>();
        Reason firstFailure = null;
        for (var purpose : purposes) {
            Reason failure;
            if (purpose.label().equals("금액·한도") && multipleSubjects && body.contains("각각")) {
                failure = Reason.MULTI_SUBJECT_UNRESOLVED;
            } else if (purpose.label().equals("금액·한도") && conflictingNamedSubject(q, body, searchContext)) {
                failure = Reason.CONTEXT_ANCHOR_MISMATCH;
            } else if (!evidenceMatches(purpose, body, q)) {
                failure = switch (purpose.label()) {
                    case "금액·한도" -> purpose.evidence().matcher(body).find() && !body.matches("(?s).*\\d.*")
                            ? Reason.AMOUNT_DIGIT_MISSING : Reason.AMOUNT_EXPRESSION_MISSING;
                    case "방법" -> Reason.METHOD_EVIDENCE_MISSING;
                    default -> Reason.PURPOSE_EVIDENCE_MISSING;
                };
            } else {
                matched.add(purpose.label());
                continue;
            }
            if (firstFailure == null) firstFailure = failure;
        }
        return matched.isEmpty() ? Match.rejected(firstFailure) : new Match(List.copyOf(matched), Reason.PURPOSE_MATCH);
    }

    static Reason candidateReason(boolean knownPurpose, boolean keywordHit, String question, String title,
                                  String body, String section, String approvedDocumentText) {
        if (!knownPurpose) return keywordHit ? Reason.KEYWORD_CONFIRMED : Reason.KEYWORD_NOT_CONFIRMED;
        if (compact(question).contains("전세대출") && requestedPurposes(question).contains("필요 서류")
                && (question.contains("소득") || question.contains("계약서"))
                && (!compact(title).contains("전세대출") || !((question.contains("소득") && body.contains("소득"))
                    || (question.contains("계약서") && body.contains("계약서"))))) {
            return Reason.CONTEXT_ANCHOR_MISMATCH;
        }
        Reason reason = match(question, title, body, section, approvedDocumentText).reason();
        if (!reason.accepted() && reason != Reason.FORM_EVIDENCE_MISSING
                && generalProcedureReference(question, title, approvedDocumentText, body))
            return Reason.GENERAL_PROCEDURE;
        return reason;
    }

    static List<String> requestedPurposes(String question) {
        if (question == null) return List.of();
        return matchingPurposes(question).stream().map(Purpose::label).toList();
    }

    private static List<Purpose> matchingPurposes(String question) {
        List<Purpose> matched = PURPOSES.stream().filter(p -> p.query().matcher(question).find()).toList();
        Purpose scoped = scopedPurpose(question);
        if (scoped != null) {
            var specific = new ArrayList<>(matched);
            if (scoped == REENROLL) specific.removeIf(p -> List.of("신청", "해제").contains(p.label()));
            specific.add(scoped);
            return List.copyOf(specific);
        }
        boolean window = APPLICATION_WINDOW.query().matcher(question).find();
        boolean filing = BRANCH_FILING.query().matcher(question).find() && question.contains("서류");
        if (window || filing) {
            var specific = new ArrayList<Purpose>();
            for (Purpose p : matched) {
                if (window && p.label().equals("신청")) specific.add(APPLICATION_WINDOW);
                else if (filing && p.label().equals("필요 서류")) specific.add(BRANCH_FILING);
                else if (!p.label().equals("방법")) specific.add(p);
            }
            return List.copyOf(specific);
        }
        if (matched.size() == 1 && matched.getFirst().label().equals("방법")
                && AFTER_ENROLLMENT.matcher(question).find() && ASKS_OUTCOME.matcher(question).find()) {
            return EFFECT_QUESTION.matcher(question).find() ? List.of(ENROLLMENT_EFFECT) : List.of();
        }
        return matched.size() > 1 ? matched.stream().filter(p -> !p.label().equals("방법")).toList() : matched;
    }

    // A choice narrows the source. A background action cannot establish what the user is asking.
    private static final Pattern BACKGROUND_END = Pattern.compile("(?:려는데|려고 하는데|했는데|중인데)[,，]?\\s+");

    static boolean supportsForeground(String question, String body) {
        var boundary = BACKGROUND_END.matcher(question);
        while (boundary.find()) {
            if (requestedPurposes(question.substring(0, boundary.start())).isEmpty()) continue;
            String foreground = question.substring(boundary.end());
            var requested = requestedPurposes(foreground);
            return requested.stream().anyMatch(p -> !p.equals("방법"))
                    && purposesCoveredByEvidence(foreground, body).containsAll(requested);
        }
        return true;
    }

    static boolean hasKnownPurpose(String question) {
        // A conditional enrollment question with an unsupported effect must not fall back to keyword-only evidence.
        return question != null && (scopedPurpose(question) != null || AFTER_ENROLLMENT.matcher(question).find()
                || SENTENCE_BREAK.splitAsStream(question).anyMatch(sentence -> FORM_REQUEST.matcher(sentence).find())
                || PURPOSES.stream().anyMatch(p -> p.query().matcher(question).find()));
    }

    private static Purpose scopedPurpose(String q) {
        String text = compact(q);
        if (text.contains("주택대출") && text.contains("갈아타") && !text.contains("사업자")
                && REVIEW_NOTICE.query().matcher(q).find()
                && (text.contains("알려") || text.contains("통지") || text.contains("연락"))) return REVIEW_NOTICE;
        if ((text.contains("사업자대출") || text.contains("사업자신용대출")) && !text.contains("법인")
                && !text.contains("주택") && !text.contains("전세")) {
            if (text.contains("갈아타") && (text.contains("금리") || text.contains("이자"))
                    && REFINANCING_COST.query().matcher(q).find()) return REFINANCING_COST;
            if ((text.contains("갈아타") || text.contains("옮기")) && (text.contains("앱") || text.contains("플랫폼"))
                    && PLATFORM_COVERAGE.query().matcher(q).find()) return PLATFORM_COVERAGE;
        }
        if (text.contains("전세대출") && GUARANTOR.query().matcher(q).find()
                && !text.contains("사업자") && !text.contains("주담대")
                && GUARANTOR_COMPARISON.matcher(text).find())
            return GUARANTOR;
        if (text.contains("오픈뱅킹") && text.contains("간편결제") && text.contains("안심차단")
                && !text.contains("여신거래") && PAYMENT_EFFECT.query().matcher(q).find()) return PAYMENT_EFFECT;
        if (text.contains("여신거래") && !text.contains("오픈뱅킹") && REENROLL.query().matcher(q).find()) return REENROLL;
        if ((text.contains("사업자대출") || text.contains("사업자신용대출")) && text.contains("갈아타") && !text.contains("법인")
                && !text.contains("전세") && !text.contains("주택") && SETTLEMENT.query().matcher(q).find()) return SETTLEMENT;
        return null;
    }

    static boolean needsContractConfirmation(String question) {
        return scopedPurpose(question) == SETTLEMENT && !CONFIRMED_SERVICE.matcher(question).find();
    }

    private static boolean namedSubjectsMatch(String question, String context) {
        var named = NAMED_SUBJECT.matcher(question);
        while (named.find()) {
            if (!context.contains(compact(named.group(1)))) return false;
        }
        return true;
    }

    static List<String> purposesCoveredByEvidence(String question, String body) {
        if (question == null || body == null || lacksRequestedForm(question, body)) return List.of();
        return matchingPurposes(question).stream().filter(p -> evidenceMatches(p, body, question))
                .filter(p -> !p.label().equals("금액·한도") || !conflictingNamedSubject(question, body, null))
                .map(Purpose::label).toList();
    }

    /** Labels are existing general question purposes, supported by this approved text. */
    static List<String> availablePurposes(String body) {
        if (body == null) return List.of();
        var labels = PURPOSES.stream().filter(p -> evidenceMatches(p, body, ""))
                .map(Purpose::label).distinct().toList();
        return labels.contains("신청") ? labels.stream().filter(label -> !label.equals("방법")).toList() : labels;
    }

    /** Return general procedural evidence as a document reference, not a product eligibility decision. */
    static boolean generalProcedureReference(String question, String title, String approvedDocumentText, String body) {
        if (question == null || title == null || approvedDocumentText == null || body == null) return false;
        if (!SUBJECT_LIST.matcher(title).find()) return false;
        List<String> requested = requestedPurposes(question);
        if (requested.isEmpty() || requested.stream().anyMatch(p -> !List.of("신청", "방법", "필요 서류").contains(p))) return false;
        if (Pattern.compile("[0-9,]|제외|예외|한도|금액|기간|조건|이상|이하|초과|미만|대상|제한|차단|불가|전용|일부|만\\s*(?:신청|가능|해당|이용|제공)").matcher(body).find()) return false;
        var word = WORD.matcher(question);
        if (!word.find()) return false;
        String subject = word.group().replaceFirst("(에서는|에서도|에는|에도|에서|으로|은|는|이|가|을|를|의|에|도)$", "");
        if (subject.codePointCount(0, subject.length()) < 4 || !compact(approvedDocumentText).contains(compact(subject))) return false;
        for (String part : title.split("[·,/]|\\s+(?:및|또는)\\s+")) {
            var titleWord = WORD.matcher(part);
            if (titleWord.find()) {
                String named = compact(titleWord.group());
                if (named.length() >= 2 && !compact(question).contains(named) && compact(body).contains(named)) return false;
            }
        }
        return PURPOSES.stream().filter(p -> requested.contains(p.label())).anyMatch(p -> p.evidence().matcher(body).find());
    }

    private static boolean containsNumberToken(String body, String token) {
        String start = Character.isDigit(token.charAt(0)) ? "(?<!\\d)(?<!\\d\\.)" : "";
        String end = Character.isDigit(token.charAt(token.length() - 1)) ? "(?!\\d|\\.\\d)" : "";
        String text = NUMBER_COMMA.matcher(body.toLowerCase(Locale.ROOT)).replaceAll("").replaceAll("\\s+", "");
        return Pattern.compile(start + Pattern.quote(token) + end).matcher(text).find();
    }

    private static String compact(String value) { return value.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", ""); }
    private DocumentClaimRelevance() {}
}
