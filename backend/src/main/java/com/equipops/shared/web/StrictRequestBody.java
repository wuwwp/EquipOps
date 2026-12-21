package com.equipops.shared.web;

import com.equipops.shared.canonical.CanonicalJson;
import com.equipops.shared.canonical.CanonicalizationException;

/**
 * Decodes raw request bytes as strict UTF-8 before idempotency claim/hash work.
 */
public final class StrictRequestBody {

    private StrictRequestBody() {
    }

    public static String decode(byte[] rawBody) {
        if (rawBody == null) {
            return null;
        }
        try {
            return CanonicalJson.decodeUtf8(rawBody);
        } catch (CanonicalizationException exception) {
            throw ApiException.badRequest("请求参数不合法");
        }
    }

    /**
     * Endpoints whose OpenAPI operation declares no requestBody accept only a
     * missing or zero-byte body. Any non-empty body is rejected before
     * idempotency claim/hash work.
     */
    public static void requireEmpty(String rawBody) {
        if (rawBody != null && !rawBody.isEmpty()) {
            throw ApiException.badRequest("该接口不接受请求体");
        }
    }
}
