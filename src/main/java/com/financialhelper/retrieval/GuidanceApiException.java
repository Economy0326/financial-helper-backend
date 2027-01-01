package com.financialhelper.retrieval;

import com.financialhelper.common.error.ApiException;
import org.springframework.http.HttpStatus;

final class GuidanceApiException extends ApiException {
    GuidanceApiException(HttpStatus status, String code, String message) {
        super(status, code, message);
    }

    static GuidanceApiException invalid() {
        return new GuidanceApiException(HttpStatus.BAD_REQUEST,"INVALID_GUIDANCE_REQUEST","요청 내용을 확인해 주세요.");
    }

    static GuidanceApiException unavailable() {
        return new GuidanceApiException(HttpStatus.SERVICE_UNAVAILABLE,"GUIDANCE_UNAVAILABLE","현재 서비스를 이용할 수 없습니다.");
    }
}
