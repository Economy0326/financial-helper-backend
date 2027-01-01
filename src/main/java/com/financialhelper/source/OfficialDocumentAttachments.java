package com.financialhelper.source;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.pdfparser.PDFStreamParser;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Attachment identity comes from the official article. Never fetch a client-supplied file URL. */
@Service
class OfficialDocumentAttachments {
    static final String POLICY="document-pdf-v1";
    private static final Pattern PAGE_MARKER=Pattern.compile("(?m)^\\[PAGE [0-9]+\\]$");
    private static final Set<String> UNSUPPORTED_PAINT=Set.of(
            "Do","BI","sh","S","s","f","F","f*","B","B*","b","b*","Tr");
    record Link(String name, String url) {}
    record Selection(String url, String sha256) {}
    record Preview(Selection selection, String text) {}
    static DocumentHtmlText blocks(String text) {
        var blocks=new java.util.ArrayList<DocumentHtmlText.Block>();
        var markers=PAGE_MARKER.matcher(text);
        int start=-1;
        while (markers.find()) {
            if (start>=0) blocks.add(new DocumentHtmlText.Block(new DocumentHtmlText.Span(start,markers.start()-1),"",List.of(),true));
            else if (markers.start()!=0) throw invalid();
            start=markers.start();
        }
        if (start<0) throw invalid();
        blocks.add(new DocumentHtmlText.Block(new DocumentHtmlText.Span(start,text.length()),"",List.of(),true));
        return new DocumentHtmlText(text,List.copyOf(blocks),"PDFBox pages",POLICY);
    }
    private final SourceContentFetcher fetcher;
    private final SourceUrlPolicy urls;
    private final OfficialSourceDomainRepository domains;
    private final PdfSourceDocumentParser parser;

    OfficialDocumentAttachments(@Qualifier("pinnedOfficialSourceContentFetcher") SourceContentFetcher fetcher,
                                SourceUrlPolicy urls, OfficialSourceDomainRepository domains, PdfSourceDocumentParser parser) {
        this.fetcher=fetcher; this.urls=urls; this.domains=domains; this.parser=parser;
    }

    static boolean board(URI uri) {
        return "https".equals(uri.getScheme()) && ("www.fsc.go.kr".equals(uri.getHost()) || "fsc.go.kr".equals(uri.getHost()))
                && uri.getUserInfo()==null && (uri.getPort()==-1 || uri.getPort()==443)
                && uri.getRawPath().matches("/(?:no010101|po040200)/[0-9]+/?")
                && uri.getRawQuery()==null && uri.getRawFragment()==null;
    }

    static SourceReviewException invalid() {
        return new SourceReviewException(HttpStatus.CONFLICT,"DOCUMENT_ATTACHMENT_REVIEW_REQUIRED");
    }

    List<Link> list(String url) {
        if (url==null || url.length()>2000) throw invalid();
        URI page=urls.normalizeRegisteredUrl(url,"fsc.go.kr");
        if (!board(page) || !domains.existsByDomainAndEnabledTrue("fsc.go.kr")) throw invalid();
        var fetched=fetch(page,SourceAcquisitionType.HTML);
        try (var bytes=new java.io.ByteArrayInputStream(fetched.originalContent())) {
            return linkedPdfs(page,Jsoup.parse(bytes,null,page.toString()));
        } catch (java.io.IOException ex) { throw invalid(); }
    }

    static List<Link> links(URI page, String html) {
        return linkedPdfs(page,Jsoup.parse(html));
    }

    private static List<Link> linkedPdfs(URI page,Document articlePage) {
        if (!board(page)) throw invalid();
        var found=new LinkedHashMap<String,Link>();
        String article=page.getPath().replaceFirst("/$","").replaceFirst(".*/","");
        for (var a:articlePage.select("a[href]")) {
            String name=a.text().strip();
            if (!name.toLowerCase(Locale.ROOT).endsWith(".pdf")) continue;
            URI file;
            try { file=page.resolve(a.attr("href")); } catch (IllegalArgumentException ex) { continue; }
            if (!page.getScheme().equals(file.getScheme()) || !page.getRawAuthority().equals(file.getRawAuthority())
                    || !"/comm/getFile".equals(file.getRawPath()) || file.getRawFragment()!=null) continue;
            String query=file.getRawQuery();
            if (query==null) continue;
            var parts=java.util.Arrays.asList(query.split("&",-1));
            if (parts.size()!=4 || !parts.contains("srvcId=BBSTY1") || !parts.contains("upperNo="+article)
                    || !parts.contains("fileTy=ATTACH") || parts.stream().noneMatch(s->s.matches("fileNo=[0-9]+"))) continue;
            found.putIfAbsent(file.toString(),new Link(name,file.toString()));
        }
        return List.copyOf(found.values());
    }

    Preview preview(String page,String wanted) { return read(list(page),wanted,null); }

    Preview read(List<Link> links,String wanted,String expectedHash) {
        var link=links.stream().filter(l->l.url().equals(wanted)).findFirst().orElseThrow(OfficialDocumentAttachments::invalid);
        URI uri=urls.validate(link.url(),"fsc.go.kr");
        var fetched=fetch(uri,SourceAcquisitionType.PDF);
        String sha=SourceHashing.sha256(fetched.originalContent());
        if (expectedHash!=null && !sha.equals(expectedHash)) throw invalid();
        byte[] bytes=fetched.originalContent();
        if (bytes.length<5 || !new String(bytes,0,5,java.nio.charset.StandardCharsets.US_ASCII).equals("%PDF-")) throw invalid();
        var layout=inspectPlainPages(bytes);
        var parsed=parser.parse(snapshot(uri,SourceAcquisitionType.PDF),fetched);
        String text=parsed.normalizedContent();
        if (text.length()>100_000 || text.contains("\uFFFD") || DocumentHtmlText.containsMarkupDelimiter(text)) throw invalid();
        layout.verify(text);
        com.financialhelper.consultation.ConsultationInputPrivacy.requireSafe(text);
        return new Preview(new Selection(link.url(),sha),text);
    }

    // Support text-only pages. Drawn grids, pictures, forms and an ambiguous reading order need separate review.
    record PlainLayout(int pageCount, String inReadingOrder) {
        void verify(String normalized) {
            if (PAGE_MARKER.matcher(normalized).results().count()!=pageCount
                    || !inReadingOrder.equals(compact(normalized))) throw invalid();
        }
    }

    static PlainLayout inspectPlainPages(byte[] bytes) {
        try (var doc=Loader.loadPDF(bytes)) {
            if (doc.isEncrypted() || doc.getNumberOfPages()>64 || doc.getDocumentCatalog().getAcroForm()!=null) throw invalid();
            // Reject unsupported graphics on any page before decoding text on the preceding pages.
            for (var page:doc.getPages()) {
                if (!page.getAnnotations().isEmpty() || page.getRotation()!=0) throw invalid();
                var stream = new PDFStreamParser(page);
                try {
                    for (Object token; (token = stream.parseNextToken()) != null;) {
                        if (token instanceof Operator op && UNSUPPORTED_PAINT.contains(op.getName())) throw invalid();
                    }
                } finally {
                    stream.close();
                }
            }
            var stripper=new PDFTextStripper();
            stripper.setSortByPosition(true);
            var pages=new StringBuilder();
            for (int n=1;n<=doc.getNumberOfPages();n++) {
                stripper.setStartPage(n); stripper.setEndPage(n);
                String sorted=stripper.getText(doc);
                if (sorted.isBlank()) throw invalid();
                pages.append("[PAGE").append(n).append("]").append(compact(sorted));
                if (pages.length()>100_000) throw invalid();
            }
            return new PlainLayout(doc.getNumberOfPages(),pages.toString());
        } catch (java.io.IOException ex) { throw invalid(); }
    }

    private static String compact(String text) {
        return java.text.Normalizer.normalize(text,java.text.Normalizer.Form.NFC).replaceAll("(?U)\\s+","");
    }

    private SourceIngestionData.Fetched fetch(URI uri,SourceAcquisitionType type) {
        var result=fetcher.fetch(snapshot(uri,type));
        if (!Integer.valueOf(200).equals(result.httpStatus()) || !uri.toString().equals(result.resolvedUrl())) throw invalid();
        return result;
    }

    private static SourceIngestionData.Snapshot snapshot(URI uri,SourceAcquisitionType type) {
        return new SourceIngestionData.Snapshot(null,"managed-source-review","금융위원회","fsc.go.kr",uri.toString(),type,null);
    }
}
