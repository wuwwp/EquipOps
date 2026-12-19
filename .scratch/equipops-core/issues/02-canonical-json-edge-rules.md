# 02: 决定规范化 JSON 边界规则

**What to build:** 冻结规范化 JSON 的三个未定边界：重复对象键的处理方式、带 BOM 输入的处理方式、规范化 query 的空值编码规则；给出明确结论与示例输入/输出，供规范化规范、hash golden vectors 与幂等请求哈希实现使用。不擅自替用户决定。

**Blocked by:** None (can start immediately)

**Status:** resolved

## Decision

重复对象键拒绝、开头 UTF-8 BOM 拒绝、query 空值统一为显式 `key=`；详见 `docs/contracts/phase1-decisions.md` §2。

- [x] 三项规则各有明确结论（重复键、BOM 输入、query 空值编码）
- [x] 每项规则有至少一个合法示例与一个边界/拒绝示例
- [x] 结论写入规范化契约说明并纳入 golden vectors 覆盖清单
