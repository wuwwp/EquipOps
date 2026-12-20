package com.equipops.intake;

import com.equipops.shared.web.StrictField;

public record DedupReviewRequest(
        @StrictField(required = true) String decision,
        @StrictField(required = true) String comment) {
}
