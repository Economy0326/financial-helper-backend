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
    record Block(Span body, String section, List<Span> tableContext, boolean keepTogether) {}

    static DocumentHtmlText extract(String html) {
        if (html == null || html.isBlank() || html.length() > 2_000_000) throw unsupported();
        var dom = Jsoup.parse(html);
        String selector = FscHtmlBodySelector.select(dom);
        var root = dom.selectFirst(selector);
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
        return new DocumentHtmlText(content, List.copyOf(builder.blocks), selector,
                builder.usedPanel || content.contains("<") ? "document-html-v1.1" : VERSION);
    }

    // A literal bracketed non-ASCII word cannot open an HTML tag. Keep its exact source offsets.
    // All other raw less-than delimiters still fail the text-only storage check.
    static boolean containsMarkupDelimiter(String text) {
        for (int at = text.indexOf('<'); at >= 0; at = text.indexOf('<', at + 1)) {
            int end = at + 1;
            while (end < text.length()) {
                int cp = text.codePointAt(end);
                if (cp < 128 || !Character.isLetter(cp)) break;
                end += Character.charCount(cp);
            }
            if (end == at + 1 || end >= text.length() || text.charAt(end) != '>') return true;
        }
        return false;
    }

    private static IllegalArgumentException unsupported() {
        return new IllegalArgumentException("Unsupported or ambiguous article structure");
    }

    private static final class Builder {
        private final Element root;
        private boolean usedPanel;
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
            if (superscripts.isEmpty()) {
                paragraph(inline(paragraph));
                return;
            }
            if (superscripts.size() != 1) throw unsupported();
            var sup = superscripts.first();
            String marker = sup.text();
            if (!List.of("*", "†", "‡").contains(marker) || sup.getAllElements().stream()
                    .anyMatch(e -> e != sup && !e.is("span,b,strong,em,i,u,small"))) throw unsupported();
            Element note = followingContent(paragraph);
            if (note == null || !note.normalName().equals("p")) throw unsupported();
            String definition = inline(note);
            if (!startsNote(definition, marker)) throw unsupported();
            Element following = followingContent(note);
            if (following != null && following.is("p") && startsNote(following.text(), marker)) throw unsupported();

            // Unwrap only the verified marker. Its own text stays at the original inline position.
            sup.unwrap();
            String reference = inline(paragraph);
            if (reference.indexOf(marker) <= 0 || reference.indexOf(marker) != reference.lastIndexOf(marker))
                throw unsupported();
            var start = line(reference);
            var end = line(definition);
            blocks.add(new Block(new Span(start.start(), end.end()), section(), List.of(), true));
            note.remove();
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
                    if (p.is("span") && p.attributesSize() == 0 && p.childNodes().stream()
                            .allMatch(node -> node instanceof TextNode text && text.getWholeText().isBlank())) continue;
                    if (!p.is("p")) throw unsupported();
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
            if (next == null && table.parent() != root) throw unsupported();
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
