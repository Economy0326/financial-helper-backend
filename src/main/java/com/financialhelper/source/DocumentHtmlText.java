package com.financialhelper.source;

import com.financialhelper.consultation.ConsultationInputPrivacy;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/** Normalized, non-executable article text. All spans use UTF-16 offsets in that text. */
record DocumentHtmlText(String text, List<Block> blocks, String selector, String extractionPolicy) {
    static final String VERSION = "document-html-v1";
    record Span(int start, int end) {
        String slice(String content) { return content.substring(start, end); }
    }
    record Block(Span body, String section, List<Span> tableContext, boolean keepTogether, boolean standalone) {
        Block(Span body, String section, List<Span> tableContext, boolean keepTogether) {
            this(body, section, tableContext, keepTogether, keepTogether);
        }
    }

    static DocumentHtmlText extract(String html) {
        if (html == null || html.isBlank() || html.length() > 2_000_000) throw unsupported();
        var dom = Jsoup.parse(html);
        String selector = FscHtmlBodySelector.select(dom);
        return extractRoot(dom.selectFirst(selector), selector);
    }

    static DocumentHtmlText extractRoot(Element root, String selector) {
        root.select("nav,footer,script,style,[role=navigation],[role=contentinfo]").remove();
        if (!root.select("img,svg,canvas,figure,iframe,form,input,object,embed,video,audio,pre,noscript,"
                + "[hidden],[aria-hidden=true],[style~=(?i)(display\\s*:\\s*none|visibility\\s*:\\s*hidden)],"
                + "[aria-describedby]:not(table),a[href^=#]").isEmpty()) throw unsupported();
        var builder = new Builder(root);
        builder.children(root, 0);
        if (!root.select("sup").isEmpty()) throw unsupported();
        String content = builder.text.toString();
        if (content.length() < 20 || containsMarkupDelimiter(content) || content.indexOf('\uFFFD') >= 0) throw unsupported();
        ConsultationInputPrivacy.requireSafe(content);
        String policy = builder.usedPanel || content.contains("<") ? "document-html-v1.1" : VERSION;
        return new DocumentHtmlText(content, List.copyOf(builder.blocks), selector,
                builder.usedStyledSpacer ? "document-html-v1.5" : builder.usedNeutralPanel ? "document-html-v1.4" :
                        builder.usedEmptySuperscript || MULTIWORD_LABEL.matcher(content).find() ? "document-html-v1.3" :
                        builder.usedNoteGroup || builder.usedIndentedClause ? "document-html-v1.2" : policy);
    }

    private static final String LABEL_WORD = "[\\p{L}&&[^\\p{ASCII}]]++";
    private static final java.util.regex.Pattern TEXT_LABEL = java.util.regex.Pattern.compile(
            "<" + LABEL_WORD + "(?: " + LABEL_WORD + ")*+>");
    private static final java.util.regex.Pattern MULTIWORD_LABEL = java.util.regex.Pattern.compile(
            "<" + LABEL_WORD + "(?: " + LABEL_WORD + ")++>");

    // An already decoded label made solely of non-ASCII words cannot start an HTML tag.
    // Only a single plain space between words is allowed. Keep the original UTF-16 positions.
    static boolean containsMarkupDelimiter(String text) {
        var label = TEXT_LABEL.matcher(text);
        for (int at = text.indexOf('<'); at >= 0; at = text.indexOf('<', at + 1)) {
            if (!label.region(at, text.length()).lookingAt()) return true;
        }
        return false;
    }

    static final class UnsupportedArticle extends IllegalArgumentException {
        private UnsupportedArticle() { super("Unsupported or ambiguous article structure"); }
    }

    private static UnsupportedArticle unsupported() {
        return new UnsupportedArticle();
    }

    private static final class Builder {
        private final Element root;
        private boolean usedPanel;
        private boolean usedNeutralPanel;
        private boolean usedStyledSpacer;
        // A textless font declaration between paragraphs supplies no table or note semantics.
        private static final java.util.regex.Pattern FONT_DECLARATIONS = java.util.regex.Pattern.compile(
                "(?i)(?:\\s*(?:font-size\\s*:\\s*[0-9]{1,3}(?:\\.[0-9]{1,2})?pt"
                        + "|font-family\\s*:\\s*[\\p{L}][\\p{L}\\p{M}0-9 -]{0,63})\\s*;)+\\s*");
        private boolean usedNoteGroup;
        private boolean usedIndentedClause;
        private boolean usedEmptySuperscript;
        private static final java.util.regex.Pattern NOTE_MARK = java.util.regex.Pattern.compile("\\*+|†+|‡+");
        private final StringBuilder text = new StringBuilder();
        private final List<Block> blocks = new ArrayList<>();
        private final String[] headings = new String[6];

        private Builder(Element root) { this.root = root; }

        private Span line(String value) {
            if (!text.isEmpty()) text.append('\n');
            int start = text.length();
            text.append(value);
            return new Span(start, text.length());
        }

        private String section() {
            return String.join(" / ", Arrays.stream(headings).filter(Objects::nonNull).toList());
        }

        private void paragraph(String value) {
            if (!value.isBlank()) blocks.add(new Block(line(value), section(), List.of(), false));
        }

        private void children(Element parent, int depth) {
            if (depth > 40) throw unsupported();
            // Inline formatting within a container cannot introduce paragraph breaks.
            if (parent.children().stream().allMatch(e -> e.is("a,b,strong,span,em,i,u,small,br"))) {
                paragraph(inline(parent));
                return;
            }
            for (Node node : List.copyOf(parent.childNodes())) {
                if (node instanceof TextNode t) {
                    if (!t.isBlank()) paragraph(t.text().strip());
                    continue;
                }
                if (!(node instanceof Element e) || e.parent() == null) continue;
                String tag = e.normalName();
                switch (tag) {
                    case "div", "article", "section", "main", "header" -> children(e, depth + 1);
                    case "h1", "h2", "h3", "h4", "h5", "h6" -> {
                        int level = tag.charAt(1) - '1';
                        Arrays.fill(headings, level, headings.length, null);
                        headings[level] = inline(e);
                        paragraph("#".repeat(level + 1) + " " + headings[level]);
                    }
                    case "ol", "ul" -> {
                        if (e.hasAttr("reversed") || e.hasAttr("type") || e.hasAttr("start")) throw unsupported();
                        int index = 1;
                        for (var child : e.children()) {
                            if (!child.normalName().equals("li") || child.hasAttr("value")) throw unsupported();
                            paragraph((tag.equals("ol") ? index++ + ". " : "- ") + inline(child));
                        }
                    }
                    case "table" -> table(e);
                    case "p" -> paragraphWithNote(e);
                    case "small", "aside", "span", "strong", "b", "em" -> paragraph(inline(e));
                    case "br", "hr" -> { }
                    default -> throw unsupported();
                }
            }
        }

        private void paragraphWithNote(Element paragraph) {
            var superscripts = paragraph.select("sup");
            if (superscripts.stream().anyMatch(sup -> NOTE_MARK.matcher(sup.text()).matches())) {
                // Exported paragraphs may also contain a whitespace-only superscript next to
                // a real note. Unwrap it without deleting the space or skipping the note check.
                superscripts.removeIf(sup -> {
                    if (sup.attributesSize() != 0 || !plainFormattingSpace(sup)) return false;
                    sup.unwrap();
                    usedEmptySuperscript = true;
                    return true;
                });
            }
            if (superscripts.isEmpty()) {
                String value = inline(paragraph);
                if (!SourceChunkingService.startsCaptionedArticle(value) || !appendIndentedClause(paragraph, value)) {
                    paragraph(value);
                }
                return;
            }
            var markers = new ArrayList<String>();
            // Each superscript must have one adjacent definition in the same order.
            // Keep the whole group indivisible so a Chunk cannot lose a condition.
            var definitions = new ArrayList<Element>();
            Element next = followingContent(paragraph);
            for (var sup : superscripts) {
                String marker = sup.text();
                if (!NOTE_MARK.matcher(marker).matches() || markers.contains(marker)
                        || sup.getAllElements().stream().anyMatch(e -> e != sup && !e.is("span,b,strong,em,i,u,small"))
                        || next == null || !next.is("p") || !startsNote(inline(next), marker)) throw unsupported();
                markers.add(marker);
                definitions.add(next);
                next = followingContent(next);
                sup.unwrap();
            }
            if (next != null && next.is("p")) {
                String trailing = next.text();
                var possibleMarker = NOTE_MARK.matcher(trailing);
                if (possibleMarker.lookingAt() && startsNote(trailing, possibleMarker.group())) throw unsupported();
            }
            String reference = inline(paragraph);
            var occurrences = NOTE_MARK.matcher(reference);
            if (!occurrences.results().map(java.util.regex.MatchResult::group).toList().equals(markers)
                    || reference.startsWith(markers.getFirst())) throw unsupported();
            var start = line(reference);
            for (var definition : definitions) {
                line(inline(definition));
                definition.remove();
            }
            blocks.add(new Block(new Span(start.start(), text.length()), section(), List.of(), true));
            usedNoteGroup |= markers.size() > 1 || markers.getFirst().length() > 1;
        }

        private boolean plainFormattingSpace(Element sup) {
            return sup.childNodes().stream().allMatch(node ->
                    node instanceof TextNode text && text.getWholeText().isBlank()
                    || node instanceof Element span && span.is("span") && span.attributesSize() == 0
                       && span.childNodes().stream().allMatch(child ->
                               child instanceof TextNode text && text.getWholeText().isBlank()));
        }

        // Only an uninterrupted run of visibly indented sibling paragraphs belongs to this group.
        // Adjacent groups may share a Chunk. A budget boundary must fall outside the group.
        private boolean appendIndentedClause(Element caption, String value) {
            var continuation = new ArrayList<Element>();
            for (Node node = caption.nextSibling(); node != null; node = node.nextSibling()) {
                if (node instanceof org.jsoup.nodes.Comment || node instanceof TextNode t && t.isBlank()) continue;
                if (!(node instanceof Element p) || !p.is("p")) break;
                String whole = p.wholeText();
                if (!(whole.startsWith("\u00a0") || whole.startsWith("\u3000")) || p.text().isBlank()
                        || SourceChunkingService.startsCaptionedArticle(p.text())) break;
                continuation.add(p);
            }
            if (continuation.isEmpty()) return false;
            int start = line(value).start();
            for (var p : continuation) {
                line(inline(p));
                p.remove();
            }
            blocks.add(new Block(new Span(start, text.length()), section(), List.of(), true, false));
            usedIndentedClause = true;
            return true;
        }

        private boolean startsNote(String text, String marker) {
            return text.startsWith(marker) && text.length() > marker.length()
                    && Character.isWhitespace(text.charAt(marker.length())) && !text.substring(marker.length()).isBlank();
        }

        private Element followingContent(Element paragraph) {
            for (Node n = paragraph.nextSibling(); n != null; n = n.nextSibling()) {
                if (n instanceof org.jsoup.nodes.Comment || n instanceof TextNode text && text.isBlank()) continue;
                if (!(n instanceof Element e)) throw unsupported();
                if (e.is("p") && e.text().isBlank()) {
                    inline(e); // Only skip empty formatting paragraphs.
                    continue;
                }
                return e;
            }
            return null;
        }

        private String inline(Element e) {
            for (var child : e.getAllElements()) {
                if (child != e && !List.of("a","b","strong","span","em","i","u","small","br").contains(child.normalName()))
                    throw unsupported();
            }
            return e.text().strip();
        }

        // Only one physical column, ordinary paragraph cells and no header or span semantics.
        // A blank line marks a cell boundary. Nothing is interpreted as a header or duplicated in a quote.
        private void paragraphPanel(Element table) {
            if (!table.ownText().isBlank() || table.childrenSize() != 1 || !table.child(0).is("tbody")
                    || !table.child(0).ownText().isBlank() || table.child(0).childrenSize() == 0
                    || table.child(0).childrenSize() > 200
                    || !table.select("[scope],[headers],[role],[aria-label],[aria-describedby],[aria-labelledby],[abbr],[rowspan],[colspan],sup").isEmpty()
                    || table.hasAttr("summary")) throw unsupported();
            var rows = new ArrayList<String>();
            for (var row : table.child(0).children()) {
                if (!row.is("tr") || !row.ownText().isBlank() || row.childrenSize() != 1 || !row.child(0).is("td"))
                    throw unsupported();
                var cell = row.child(0);
                if (!cell.ownText().isBlank() || cell.children().isEmpty()) throw unsupported();
                var paragraphs = new ArrayList<String>();
                for (var p : cell.children()) {
                    if (p.is("span") && p.childNodes().stream()
                            .allMatch(node -> node instanceof TextNode text && text.getWholeText().isBlank())) {
                        if (p.attributesSize() == 0) continue;
                        String style = p.attr("style");
                        if (p.attributesSize() == 1 && style.length() <= 256
                                && FONT_DECLARATIONS.matcher(style).matches()) {
                            usedStyledSpacer = true;
                            continue;
                        }
                    }
                    if (p.is("div") && p.attributesSize() == 0) usedNeutralPanel = true;
                    else if (!p.is("p")) throw unsupported();
                    String value = inline(p);
                    if (!value.isBlank()) paragraphs.add(value);
                }
                if (paragraphs.isEmpty()) throw unsupported();
                rows.add(String.join("\n", paragraphs));
            }
            // Keep adjacent prose with the entire panel without assigning it to a particular row.
            // The ordinary note validator consumes a reference and its definition together.
            int start = line(String.join("\n\n", rows)).start();
            var next = followingContent(table);
            if (next == null && table.parent() != root) {
                for (Element wrapper = table.parent(); wrapper != root; wrapper = wrapper.parent()) {
                    if (!wrapper.is("div") || wrapper.attributesSize() != 0 || followingContent(wrapper) != null)
                        throw unsupported();
                }
                usedNeutralPanel = true;
            }
            if (next != null && !next.is("h1,h2,h3,h4,h5,h6")) {
                if (!next.is("p")) throw unsupported();
                paragraphWithNote(next);
                blocks.removeLast();
                // Without a paragraph break or heading the scope of further qualifiers is unknown.
                Node boundary = next.nextSibling();
                while (boundary instanceof org.jsoup.nodes.Comment || boundary instanceof TextNode t && t.isBlank())
                    boundary = boundary.nextSibling();
                if (boundary != null && !(boundary instanceof Element e && (e.is("h1,h2,h3,h4,h5,h6")
                        || e.is("p") && inline(e).isBlank()))) throw unsupported();
                next.remove();
            }
            blocks.add(new Block(new Span(start, text.length()), section(), List.of(), true));
            usedPanel = true;
        }

        private void table(Element e) {
            if (e.select("thead,th,caption,tfoot").isEmpty()) {
                paragraphPanel(e);
                return;
            }
            var preview = new StructuredTablePreview().extract(e);
            if (preview.tables().size() != 1 || preview.tables().getFirst().status().equals("HOLD")
                    || !e.select("[headers],th[scope]:not([scope=col])").isEmpty()) throw unsupported();
            if (e.children().stream().anyMatch(c -> !List.of("caption","thead","tbody","tfoot").contains(c.normalName())))
                throw unsupported();
            var headers = e.select(":root > thead > tr");
            var rows = e.select(":root > tbody > tr");
            var notes = e.select(":root > tfoot > tr");
            if (headers.size() != 1 || rows.isEmpty() || e.select("caption").size() > 1 || notes.size() > 1)
                throw unsupported();
            var header = headers.first();
            int width = header.childrenSize();
            var context = new ArrayList<Span>();
            Element caption = e.selectFirst("caption");
            if (caption != null) context.add(line(inline(caption)));
            context.add(line(cells(header, width, true)));
            var bodies = new ArrayList<Span>();
            for (var row : rows) bodies.add(line(cells(row, width, false)));
            if (!notes.isEmpty()) {
                var foot = notes.first();
                if (foot.childrenSize() != 1) throw unsupported();
                var cell = foot.child(0);
                if (!cell.normalName().equals("td") || cell.hasAttr("rowspan")
                        || ((width > 1 || cell.hasAttr("colspan")) && !String.valueOf(width).equals(cell.attr("colspan"))))
                    throw unsupported();
                context.add(line(inline(cell)));
            }
            // A following note is table context only when the HTML explicitly links it.
            Element next = e.nextElementSibling();
            if (e.hasAttr("aria-describedby")) {
                String id = e.attr("aria-describedby");
                if (id.isBlank() || next == null || !id.equals(next.id()) || e.ownerDocument().getElementsByAttributeValue("id", id).size() != 1
                        || !List.of("p","small","aside").contains(next.normalName())) throw unsupported();
                context.add(line(inline(next)));
                next.remove();
            }
            Node following = e;
            while (following != root) {
                Node sibling = following.nextSibling();
                while (sibling instanceof org.jsoup.nodes.Comment || sibling instanceof TextNode t && t.isBlank())
                    sibling = sibling.nextSibling();
                if (sibling != null) {
                    if (!(sibling instanceof Element element) || !element.is("h1,h2,h3,h4,h5,h6,table"))
                        throw unsupported();
                    break;
                }
                following = following.parent();
            }
            // Repeat location references, never manufactured header/value pairs in a source quote.
            for (int i = 0; i < bodies.size(); i++) {
                int start = i == 0 ? context.getFirst().start() : bodies.get(i).start();
                int end = i == bodies.size() - 1 ? text.length() : bodies.get(i).end();
                blocks.add(new Block(new Span(start, end), section(), List.copyOf(context), true));
            }
        }

        private String cells(Element row, int width, boolean header) {
            if (row.childrenSize() != width || width == 0) throw unsupported();
            var values = new ArrayList<String>();
            for (var cell : row.children()) {
                if (!(header ? cell.normalName().equals("th") : cell.normalName().equals("td"))
                        || cell.hasAttr("rowspan") || cell.hasAttr("colspan")) throw unsupported();
                String value = inline(cell);
                if (value.isEmpty()) throw unsupported();
                values.add(value);
            }
            return String.join("\t", values);
        }
    }
}
