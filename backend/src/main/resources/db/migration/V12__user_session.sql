-- Server-side browser sessions for cookie authentication.
-- Raw session ids never reach the database; only SHA-256 lowercase hex is stored.

create table user_session (
    id bigint not null auto_increment,
    session_hash char(64) character set ascii collate ascii_bin not null,
    user_id bigint not null,
    created_at datetime(3) not null,
    last_seen_at datetime(3) not null,
    idle_expires_at datetime(3) not null,
    expires_at datetime(3) not null,
    revoked_at datetime(3) null,
    revoke_reason varchar(32) null,
    primary key (id),
    unique key uk_user_session_hash (session_hash),
    key idx_user_session_user (user_id),
    key idx_user_session_expiry (expires_at),
    key idx_user_session_revoked (revoked_at),
    constraint fk_user_session_user foreign key (user_id)
        references `user` (id) on delete cascade on update restrict,
    constraint chk_user_session_times check (
        last_seen_at >= created_at
        and idle_expires_at >= last_seen_at
        and idle_expires_at <= expires_at
        and expires_at > created_at
    )
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;