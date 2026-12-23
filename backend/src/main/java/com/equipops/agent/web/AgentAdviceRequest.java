package com.equipops.agent.web;

import com.equipops.shared.web.StrictField;

public record AgentAdviceRequest(@StrictField(nullable = true) String query) {
}