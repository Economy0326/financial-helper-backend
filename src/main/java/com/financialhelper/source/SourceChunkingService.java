package com.financialhelper.source;

import org.springframework.stereotype.Service;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.ToIntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 변경 불가능한 SourceDocument version을 구조 우선으로 chunk 준비한다.
 * token 계산은 고정된 KURE tokenizer runtime에 위임한다.
 */
@Service
public class SourceChunkingService {

    private static final Pattern ARTICLE_HEADING = Pattern.compile(
            "^제\\s*[0-9]+조(?:의[0-9]+)?(?:\\s|\\(|$).*"
    );

    private static final Pattern PAGE_MARKER = Pattern.compile(
            "\\[PAGE\\s+(\\d+)\\]"
    );

    private static final Pattern NUMBERED_QUESTION_HEADING = Pattern.compile(
            "^[0-9]{1,2}\\.\\s+[^\\r\\n]+[?？]$"
    );

    private static final Pattern NUMBERED_QUESTION_START = Pattern.compile(
            "^[0-9]{1,2}\\.\\s+\\S.*"
    );

    private static final Pattern SECTION_HEADING = Pattern.compile(
            "^(?:제\\s*[0-9]+\\s*(?:장|절|관|편)|부칙|별표)(?:\\s|$).*"
    );

    private static final Pattern ARTICLE_REFERENCE = Pattern.compile(
            "^(제\\s*[0-9]+조(?:의[0-9]+)?(?:\\([^\\r\\n]*?\\))?)"
    );

    private final SourceChunkPersistenceService persistenceService;
    private final SourceChunkTokenizer tokenizer;
    private final SourceChunkingProperties properties;
    private final JsonMapper jsonMapper;

    public SourceChunkingService(
            SourceChunkPersistenceService persistenceService,
            SourceChunkTokenizer tokenizer,
            SourceChunkingProperties properties,
            JsonMapper jsonMapper
    ) {
        this.persistenceService = persistenceService;
        this.tokenizer = tokenizer;
        this.properties = properties;
        this.jsonMapper = jsonMapper;
    }

    /**
     * 변경 불가능한 document version 하나를 chunk로 나눈다. 반복 호출은 기존
     * SourceChunk persistence 멱등 key를 사용하며 review state를 상속하지 않는다.
     * from another document version.
     */
    public List<SourceChunk> chunk(SourceDocument sourceDocument) {
        if (sourceDocument == null || sourceDocument.getId() == null) {
            throw new IllegalArgumentException(
                    "sourceDocument must be persisted"
            );
        }

        String normalizedContent = sourceDocument.getNormalizedContent();
        if (normalizedContent == null || normalizedContent.isBlank()) {
            throw new SourceChunkingException(
                    "source document normalized content must not be blank"
            );
        }

        if (!properties.tokenizerIdentifier().equals(tokenizer.identifier())
                || !properties.tokenizerRevision().equals(tokenizer.revision())) {
            throw new SourceChunkingException(
                    "chunking tokenizer does not match the configured KURE tokenizer"
            );
        }

        String configurationJson = configurationJson();
        if (sourceDocument.getSourceRegistry() != null && OfficialInformationClaimSelector.supports(
                sourceDocument.getSourceRegistry().getSourceKey())) {
            return OfficialInformationClaimSelector.select(sourceDocument,
                            properties.configVersion(), configurationJson).stream()
                    .map(definition -> {
                        int tokenCount = tokenizer.countDocumentTokens(definition.body());
                        if (tokenCount > properties.maxTokens()) {
                            throw new SourceChunkingException("review claim exceeds KURE token limit");
                        }
                        return persistenceService.saveIfAbsent(sourceDocument, definition);
                    }).toList();
        }
        List<StructuralUnit> units = structuralUnits(normalizedContent);
        List<SourceChunk> chunks = new ArrayList<>();
        int sequence = 0;

        for (StructuralUnit unit : units) {
            for (Segment segment : split(unit, normalizedContent)) {
                String body = normalizedContent.substring(
                        segment.startOffset(),
                        segment.endOffset()
                );
                String metadataJson = metadataJson(unit, segment.tokenCount());

                chunks.add(
                        persistenceService.saveIfAbsent(
                                sourceDocument,
                                new SourceChunkData.Definition(
                                        properties.configVersion(),
                                        configurationJson,
                                        sequence++,
                                        body,
                                        unit.parentSection(),
                                        unit.articleReference(),
                                        pageReference(
                                                normalizedContent,
                                                segment.startOffset(),
                                                segment.endOffset()
                                        ),
                                        "normalized-content:utf16:"
                                                + segment.startOffset()
                                                + "-"
                                                + segment.endOffset(),
                                        segment.startOffset(),
                                        segment.endOffset(),
                                        metadataJson
                                )
                        )
                );
            }
        }

        if (chunks.isEmpty()) {
            throw new SourceChunkingException(
                    "source document produced no chunks"
            );
        }

        return List.copyOf(chunks);
    }

    /** Prepare only: tokenizer calls must finish before the registration transaction starts. */
    List<SourceChunkData.Definition> prepareHtml(String title, DocumentHtmlText article) {
        if (!properties.tokenizerIdentifier().equals(tokenizer.identifier())
                || !properties.tokenizerRevision().equals(tokenizer.revision()))
            throw new SourceChunkingException("Unexpected document tokenizer");
        var result = new ArrayList<SourceChunkData.Definition>();
        String version = DocumentHtmlText.VERSION + "-" + properties.configVersion();
        String configuration = configurationJson();
        List<DocumentHtmlText.Block> blocks = article.blocks();
        // The tokenizer and its encoding options are fixed for this registration.
        var recent = new LinkedHashMap<String, Integer>();
        ToIntFunction<String> count = text -> {
            Integer known = recent.get(text);
            if (known != null) return known;
            int tokens = countTokens(text);
            if (recent.size() == 64) recent.pollFirstEntry();
            recent.put(text, tokens);
            return tokens;
        };
        for (int i = 0; i < blocks.size(); i++) {
            var block = blocks.get(i);
            var context = new StringBuilder(title).append('\n');
            if (!block.section().isEmpty()) context.append(block.section()).append('\n');
            for (var span : block.tableContext()) context.append(span.slice(article.text())).append('\n');
            String prefix = context.toString();
            if (prefix.length() > 4000 || count.applyAsInt(prefix) >= properties.maxTokens())
                throw new SourceChunkingException("Document context exceeds the token budget");
            int start = block.body().start();
            int end = block.body().end();
            boolean tableRow = !block.tableContext().isEmpty();
            while (i + 1 < blocks.size()) {
                var next = blocks.get(i + 1);
                if ((!tableRow && (block.keepTogether() || next.keepTogether()))
                        || !next.section().equals(block.section()) || !next.tableContext().equals(block.tableContext())
                        || next.body().end() - start > 4000
                        || count.applyAsInt(prefix + article.text().substring(start, next.body().end())) > properties.targetTokens())
                    break;
                end = next.body().end();
                i++;
            }
            while (start < end) {
                int stop = end;
                if (end - start > 4000 || count.applyAsInt(prefix + article.text().substring(start, end)) > properties.maxTokens()) {
                    if (block.keepTogether()) throw new SourceChunkingException("Indivisible source block exceeds the token budget");
                    stop = largestSafeBoundary(start, Math.min(start + 4000, end), article.text(), prefix, count);
                    if (stop <= start) throw new SourceChunkingException("Cannot split document text safely");
                }
                int bodyEnd = trimTrailingWhitespace(stop, start, article.text());
                String body = article.text().substring(start, bodyEnd);
                int tokenCount = count.applyAsInt(prefix + body);
                if (body.isBlank() || tokenCount > properties.maxTokens())
                    throw new SourceChunkingException("Invalid document chunk");
                var fields = new java.util.LinkedHashMap<String, Object>();
                fields.put("inputTokens", tokenCount);
                fields.put("tableContext", block.tableContext());
                fields.put("kind", DocumentHtmlText.VERSION);
                if (!DocumentHtmlText.VERSION.equals(article.extractionPolicy()))
                    fields.put("extractionPolicy", article.extractionPolicy());
                String metadata = jsonMapper.writeValueAsString(fields);
                result.add(new SourceChunkData.Definition(version, configuration, result.size(), body,
                        block.section().isEmpty() ? null : block.section(), null, null,
                        "normalized-content:utf16:" + start + "-" + bodyEnd, start, bodyEnd, metadata));
                start = skipWhitespace(stop, end, article.text());
            }
        }
        if (result.isEmpty()) throw new SourceChunkingException("Document has no chunks");
        return List.copyOf(result);
    }

    private String configurationJson() {
        try {
            return jsonMapper.writeValueAsString(
                    Map.of(
                            "strategy", properties.configVersion(),
                            "targetTokens", properties.targetTokens(),
                            "maxTokens", properties.maxTokens(),
                            "overlapTokens", properties.overlapTokens(),
                            "tokenizerIdentifier", tokenizer.identifier(),
                            "tokenizerRevision", tokenizer.revision(),
                            "configuredTokenizerIdentifier",
                            properties.tokenizerIdentifier(),
                            "configuredTokenizerRevision",
                            properties.tokenizerRevision()
                    )
            );
        } catch (JacksonException exception) {
            throw new SourceChunkingException(
                    "could not serialize chunk configuration",
                    exception
            );
        }
    }

    private String metadataJson(
            StructuralUnit unit,
            int tokenCount
    ) {
        try {
            return jsonMapper.writeValueAsString(
                    Map.of(
                            "chunker", properties.configVersion(),
                            "tokenCount", tokenCount,
                            "tokenizerIdentifier", tokenizer.identifier(),
                            "tokenizerRevision", tokenizer.revision(),
                            "parentSectionPreserved",
                            unit.parentSection() != null,
                            "articleReferencePreserved",
                            unit.articleReference() != null,
                            "conditionAndExceptionTextPreserved", true
                    )
            );
        } catch (JacksonException exception) {
            throw new SourceChunkingException(
                    "could not serialize chunk metadata",
                    exception
            );
        }
    }

    private List<StructuralUnit> structuralUnits(String content) {
        List<Line> lines = lines(content);
        if (lines.isEmpty()) {
            return List.of();
        }

        List<StructuralUnit> units = new ArrayList<>();
        String parentSection = null;
        String articleReference = null;
        boolean questionUnit = false;
        int unitStart = -1;
        int unitEnd = -1;

        for (int index = 0; index < lines.size(); index++) {
            Line line = lines.get(index);
            boolean section = SECTION_HEADING.matcher(line.text()).matches();
            boolean article = ARTICLE_HEADING.matcher(line.text()).matches();
            String questionHeading = questionHeading(lines, index);

            // FAQ answers must not share a chunk with a different question. This also
            // lets review exclude one question without exposing it through a neighbor.
            if (questionHeading != null) {
                if (unitStart >= 0) {
                    units.add(new StructuralUnit(unitStart, unitEnd, parentSection, articleReference));
                }
                unitStart = line.startOffset();
                unitEnd = line.endOffset();
                parentSection = questionHeading;
                articleReference = null;
                questionUnit = true;
                continue;
            }

            if (section) {
                // heading만 있는 chunk를 만들지 않으면서 parent locator를 유지하도록
                // section heading을 뒤따르는 article과 함께 둔다.
                // retrieval hit.
                if (unitStart >= 0 && (articleReference != null || questionUnit)) {
                    units.add(
                            new StructuralUnit(
                                    unitStart,
                                    unitEnd,
                                    parentSection,
                                    articleReference
                            )
                    );
                }

                unitStart = line.startOffset();
                unitEnd = line.endOffset();
                parentSection = line.text();
                articleReference = null;
                questionUnit = false;

                continue;
            }

            if (article) {
                if (unitStart >= 0 && (articleReference != null || questionUnit)) {
                    units.add(
                            new StructuralUnit(
                                    unitStart,
                                    unitEnd,
                                    parentSection,
                                    articleReference
                            )
                    );
                    unitStart = line.startOffset();
                } else if (unitStart < 0) {
                    unitStart = line.startOffset();
                }
                unitEnd = line.endOffset();
                articleReference = normalizedArticleReference(line.text());
                questionUnit = false;

                continue;
            }

            if (unitStart < 0) {
                unitStart = line.startOffset();
            }
            unitEnd = line.endOffset();
        }

        if (unitStart >= 0) {
            units.add(
                    new StructuralUnit(
                            unitStart,
                            unitEnd,
                            parentSection,
                            articleReference
                    )
            );
        }

        return units;
    }

    private String questionHeading(List<Line> lines, int index) {
        String first = lines.get(index).text();
        if (NUMBERED_QUESTION_HEADING.matcher(first).matches()) {
            return first;
        }
        if (!NUMBERED_QUESTION_START.matcher(first).matches()) {
            return null;
        }
        int continuation = index + 1;
        // A PDF page marker can fall between the two visual lines of a heading.
        if (continuation < lines.size()
                && PAGE_MARKER.matcher(lines.get(continuation).text()).matches()) {
            continuation++;
        }
        if (continuation >= lines.size()) {
            return null;
        }
        String second = lines.get(continuation).text();
        if (NUMBERED_QUESTION_START.matcher(second).matches()
                || second.startsWith("□") || second.startsWith("※")
                || !second.matches("^[^\\r\\n]+[?？]$")) {
            return null;
        }
        return first + " " + second;
    }

    /**
     * HWP paragraph에서는 heading과 같은 줄에 article clause 전체가 들어갈 수 있다.
     * chunk body에는 전체 줄을 유지하되 article locator는 schema의 255자 column
     * 범위 안으로 제한한다.
     */
    private String normalizedArticleReference(String line) {
        if (line.length() <= 255) {
            return line;
        }
        Matcher matcher = ARTICLE_REFERENCE.matcher(line);
        if (!matcher.find()) {
            throw new SourceChunkingException(
                    "article reference exceeds the configured locator length"
            );
        }
        return matcher.group(1);
    }

    private List<Segment> split(
            StructuralUnit unit,
            String content
    ) {
        List<Line> unitLines = lines(
                content.substring(unit.startOffset(), unit.endOffset())
        );
        if (unitLines.isEmpty()) {
            return List.of();
        }

        List<Segment> segments = new ArrayList<>();
        int baseOffset = unit.startOffset();
        int segmentStart = baseOffset + unitLines.get(0).startOffset();
        int segmentEnd = baseOffset + unitLines.get(0).endOffset();
        int segmentTokens = countTokens(
                content.substring(segmentStart, segmentEnd)
        );

        if (segmentTokens > properties.maxTokens()) {
            segments.addAll(splitOversizedLine(segmentStart, segmentEnd, content));
            // Keep the final piece pending so subsequent lines follow the normal path.
            Segment tail = segments.removeLast();
            segmentStart = tail.startOffset();
            segmentEnd = tail.endOffset();
            segmentTokens = tail.tokenCount();
        }

        for (int index = 1; index < unitLines.size(); index++) {
            Line line = unitLines.get(index);
            int candidateEnd = baseOffset + line.endOffset();
            int candidateTokens = countTokens(
                    content.substring(segmentStart, candidateEnd)
            );

            boolean targetReached =
                    segmentTokens >= properties.targetTokens();

            if (candidateTokens > properties.maxTokens()
                    || (targetReached
                    && candidateTokens > properties.targetTokens())) {
                segments.add(
                        new Segment(
                                segmentStart,
                                segmentEnd,
                                segmentTokens
                        )
                );
                segmentStart = baseOffset + line.startOffset();
                segmentEnd = candidateEnd;
                segmentTokens = countTokens(
                        content.substring(segmentStart, segmentEnd)
                );

                if (segmentTokens > properties.maxTokens()) {
                    throw new SourceChunkingException(
                            "one structural line exceeds the configured token limit"
                    );
                }
            } else {
                segmentEnd = candidateEnd;
                segmentTokens = candidateTokens;
            }
        }

        segments.add(
                new Segment(
                        segmentStart,
                        segmentEnd,
                        segmentTokens
                )
        );
        return segments;
    }

    /**
     * Some official HTML pages expose their whole article as one text node.
     * 구조적 line이 token budget을 넘으면 원래 offset을 유지하고 문장부호나
     * whitespace 경계에서만 나눈다. substring을 잘라내지 않고 의도적으로
     * 경계에서 분리한다.
     */
    private List<Segment> splitOversizedLine(
            int startOffset,
            int endOffset,
            String content
    ) {
        List<Segment> segments = new ArrayList<>();
        int cursor = startOffset;
        while (cursor < endOffset) {
            int boundary = largestSafeBoundary(cursor, endOffset, content);
            if (boundary <= cursor) {
                throw new SourceChunkingException(
                        "one structural token exceeds the configured token limit"
                );
            }
            int bodyEnd = trimTrailingWhitespace(boundary, cursor, content);
            if (bodyEnd <= cursor) {
                cursor = boundary;
                continue;
            }
            segments.add(new Segment(
                    cursor,
                    bodyEnd,
                    countTokens(content.substring(cursor, bodyEnd))
            ));
            cursor = skipWhitespace(boundary, endOffset, content);
        }
        return segments;
    }

    private int largestSafeBoundary(int startOffset, int endOffset, String content) {
        return largestSafeBoundary(startOffset, endOffset, content, "", this::countTokens);
    }

    private int largestSafeBoundary(int startOffset, int endOffset, String content, String prefix,
                                    ToIntFunction<String> count) {
        int low = startOffset + 1;
        int high = endOffset;
        int safe = -1;
        while (low <= high) {
            int middle = low + ((high - low) / 2);
            int candidate = middle < content.length() && Character.isLowSurrogate(content.charAt(middle))
                    ? middle - 1 : middle;
            if (candidate == startOffset || count.applyAsInt(prefix + content.substring(startOffset, candidate))
                    <= properties.maxTokens()) {
                safe = candidate;
                low = middle + 1;
            } else {
                high = middle - 1;
            }
        }
        if (safe < 0) {
            return -1;
        }
        for (int index = safe; index > startOffset; index--) {
            char value = content.charAt(index - 1);
            if (Character.isWhitespace(value) || isSentenceBoundary(value)) {
                return index;
            }
        }
        if (safe < content.length() && Character.isLowSurrogate(content.charAt(safe))) return safe - 1;
        return safe;
    }

    private boolean isSentenceBoundary(char value) {
        return value == '.' || value == '!' || value == '?' || value == '。'
                || value == '；' || value == ';';
    }

    private int trimTrailingWhitespace(int boundary, int startOffset, String content) {
        int result = boundary;
        while (result > startOffset && Character.isWhitespace(content.charAt(result - 1))) {
            result--;
        }
        return result;
    }

    private int skipWhitespace(int offset, int endOffset, String content) {
        int result = offset;
        while (result < endOffset && Character.isWhitespace(content.charAt(result))) {
            result++;
        }
        return result;
    }

    private int countTokens(String text) {
        int count = tokenizer.countDocumentTokens(text);
        if (count <= 0) {
            throw new SourceChunkingException(
                    "KURE tokenizer returned no document tokens"
            );
        }
        return count;
    }

    /** document parser가 만든 명시적 page marker만 읽는다. */
    private String pageReference(String content, int startOffset, int endOffset) {
        int firstPage = -1;
        int lastPage = -1;
        var matcher = PAGE_MARKER.matcher(content);
        while (matcher.find() && matcher.start() < endOffset) {
            int page = Integer.parseInt(matcher.group(1));
            if (matcher.end() <= startOffset) {
                firstPage = page;
                lastPage = page;
                continue;
            }
            if (firstPage < 0) {
                firstPage = page;
            }
            lastPage = page;
        }
        if (firstPage < 0) {
            return null;
        }
        return firstPage == lastPage
                ? "p." + firstPage
                : "p." + firstPage + "-" + lastPage;
    }

    private List<Line> lines(String content) {
        List<Line> lines = new ArrayList<>();
        int start = 0;
        while (start <= content.length()) {
            int newline = content.indexOf('\n', start);
            int end = newline < 0 ? content.length() : newline;
            if (!content.substring(start, end).isBlank()) {
                lines.add(
                        new Line(
                                start,
                                end,
                                content.substring(start, end)
                        )
                );
            }
            if (newline < 0) {
                break;
            }
            start = newline + 1;
        }
        return lines;
    }

    private record Line(int startOffset, int endOffset, String text) {
    }

    private record StructuralUnit(
            int startOffset,
            int endOffset,
            String parentSection,
            String articleReference
    ) {
    }

    private record Segment(
            int startOffset,
            int endOffset,
            int tokenCount
    ) {
    }
}
