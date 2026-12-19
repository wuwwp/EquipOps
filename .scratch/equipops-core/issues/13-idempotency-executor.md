# 13: 幂等执行器

**What to build:** 可复用的写接口幂等执行器，先以测试专用命令处理器验证，不接入业务写接口：校验 `Idempotency-Key` 格式（缺失/非法 400 `IDEMPOTENCY_KEY_REQUIRED`）；按 #8 规范化实现计算 JSON 请求的 `request_hash`；按 `(actor_id, endpoint, Idempotency-Key)` 作用域占位 `processing` 记录（随机 128 位 `owner_token`、5 分钟租约），提供同 key 同 hash 回放（相同状态码/body、`Idempotent-Replay: true`）、同 key 不同 hash 409 `IDEMPOTENCY_KEY_CONFLICT`、租约内并发 409 `IDEMPOTENCY_IN_PROGRESS`、租约过期条件接管、业务事务提交时同事务校验 `owner_token` 完成记录（不匹配则整体回滚并返回 409 `IDEMPOTENCY_OWNER_LOST`）、失败清理带 `state='processing' and owner_token=:my_token` 条件删除（影响 0 行不删除并返回 OWNER_LOST）、仅缓存 2xx 响应、24 小时过期后视为新请求。

**Blocked by:** #8 规范化规范与 hash golden vectors; #9 OpenAPI 3.1 契约冻结与契约校验基线; #11 登录/JWT/权限基础

**Status:** ready-for-agent

- [ ] 缺失/非法 `Idempotency-Key`、同 key 同 body 回放、同 key 异 body 冲突均有测试
- [ ] 同 key 并发与租约过期接管通过 `TestClock` 快进验证，迟到旧请求因 `owner_token` 不匹配整体回滚并返回 409
- [ ] 业务事务失败时条件清理仅删除自己的 `processing` 记录，不误删接管者记录；失败清理影响 0 行返回 409
- [ ] 只缓存 2xx 响应，4xx/5xx 后可同 key 重试；`expires_at` 24 小时过期后同 key 按新请求处理
- [ ] `request_hash` 与 #8 的 golden vectors 一致，覆盖带/不带 query 与中文 body
- [ ] 通过测试命令处理器演示，不新增任何业务 HTTP 接口
