package com.financialhelper.retrieval;

import com.financialhelper.account.AccountProperties;
import org.springframework.core.MethodParameter;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

import java.io.*;
import java.lang.reflect.Type;

@ControllerAdvice(assignableTypes = DocumentApiController.class)
final class PublicSearchBodyLimit extends RequestBodyAdviceAdapter {
    private final int maxBytes;

    PublicSearchBodyLimit(AccountProperties properties) {
        maxBytes = properties.limits().maxRequestBytes();
    }

    @Override
    public boolean supports(MethodParameter parameter, Type targetType,
                            Class<? extends HttpMessageConverter<?>> converter) {
        return targetType == DocumentApiController.Search.class;
    }

    @Override
    public HttpInputMessage beforeBodyRead(HttpInputMessage input, MethodParameter parameter, Type type,
                                           Class<? extends HttpMessageConverter<?>> converter) throws IOException {
        // The servlet filter checks declared sizes. Chunked requests can omit Content-Length.
        if (input.getHeaders().getContentLength() >= 0) return input;
        var body = input.getBody();
        byte[] bytes = body.readNBytes(maxBytes);
        if (body.read() != -1) throw new GuidanceApiException(HttpStatus.CONTENT_TOO_LARGE,
                "REQUEST_TOO_LARGE", "요청 크기가 허용 범위를 초과했습니다.");
        return new HttpInputMessage() {
            public HttpHeaders getHeaders() { return input.getHeaders(); }
            public InputStream getBody() { return new ByteArrayInputStream(bytes); }
        };
    }
}
