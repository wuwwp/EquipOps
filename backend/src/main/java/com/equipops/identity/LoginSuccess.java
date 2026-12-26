package com.equipops.identity;

public record LoginSuccess(String sessionId, UserAccount user) {
}