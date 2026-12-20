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
}
