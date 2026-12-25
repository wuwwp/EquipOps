package com.equipops.shared.security;

/**
 * Internal-only refusal reason. Never serialized into API responses or
 * externally visible error details; used solely for structured denial logs.
 */
public enum AuthzDenialReason {
    NOT_FOUND,
    OUT_OF_SCOPE,
    PERMISSION_DENIED,
    STATE_CONFLICT
}