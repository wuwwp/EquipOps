-- 幂等作用域与所有权令牌使用 ASCII 二进制排序规则，使大小写不同即不同作用域，
-- 并保证 owner_token 条件比较大小写敏感。长度、非空约束与唯一索引保持不变。
alter table idempotency_record
    modify column endpoint varchar(255) character set ascii collate ascii_bin not null,
    modify column idempotency_key varchar(64) character set ascii collate ascii_bin not null,
    modify column owner_token varchar(64) character set ascii collate ascii_bin not null;
