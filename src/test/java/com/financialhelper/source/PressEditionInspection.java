package com.financialhelper.source;

import org.jsoup.Jsoup;
import org.springframework.context.ApplicationContext;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Map;

/** Evaluation-only read of a mobile press edition through the existing pinned fetcher and extractor. */
public final class PressEditionInspection {
    private PressEditionInspection() {}
    public static Map<String,Object> read(ApplicationContext ctx,String url) throws IOException {
        var uri=ctx.getBean(SourceUrlPolicy.class).normalizeRegisteredUrl(url,"korea.kr");
        if(!KoreaPolicyNews.allowed(uri) || !KoreaPolicyNews.mobilePress(uri)
                || !ctx.getBean(OfficialSourceDomainRepository.class).existsByDomainAndEnabledTrue("korea.kr"))
            throw new IllegalStateException("PRESS_SOURCE_UNSUPPORTED");
        var fetch=ctx.getBean("pinnedOfficialSourceContentFetcher",SourceContentFetcher.class);
        var r=fetch.fetch(new SourceIngestionData.Snapshot(null,"expansion-inspection",KoreaPolicyNews.ISSUER,
                "korea.kr",url,SourceAcquisitionType.HTML,null));
        if(!Integer.valueOf(200).equals(r.httpStatus()) || !url.equals(r.resolvedUrl()))
            throw new IllegalStateException("PRESS_FETCH_MISMATCH");
        var dom=Jsoup.parse(Jsoup.parse(new ByteArrayInputStream(r.originalContent()),null,url).outerHtml());
        String text=KoreaPolicyNews.reviewedText(dom,uri).text();
        return Map.of("text",text,"excludedFigures",0,"reviewedBodySha256",SourceHashing.sha256(text));
    }
}
