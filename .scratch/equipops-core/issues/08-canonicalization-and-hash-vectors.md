# 08: 规范化规范与 hash golden vectors

**What to build:** 发布规范化 JSON 规范（按 #2 决策确定重复键/BOM/query 边界）与不少于 20 组（目标 24 组）跨语言 hash golden vectors，交付 Java 规范化与请求哈希实现及逐位匹配测试，并附不依赖 Java 的独立参考校验脚本。所有哈希为 64 位小写十六进制 sha256、UTF-8 无 BOM；向量覆盖键排序、嵌套/数组保序、`null` 保留、空白、RFC 8259 最小转义、数字规范化与拒绝规则、规范化 query、`payload_hash`、`request_hash`、`text_hash`、`file_hash`、`excerpt_hash`、`prompt_hash`、`response_hash` 以及非法输入/边界。作为门二前置资产。

**Blocked by:** #2 决定规范化 JSON 边界规则; #6 后端最小工程骨架

**Status:** resolved

## Decision

已发布 `docs/contracts/canonicalization.md`（含 #02 重复键/BOM/query 规则、response_hash 原始字节语义）、25 组 golden vectors（`tests/fixtures/hash/vectors.jsonl`）、Java 规范化与哈希实现/测试、独立 Node 参考校验脚本；Java 与参考脚本逐位一致（28 个测试，失败 0、跳过 3 个 Docker 相关测试）。

- [x] 规范化规范文档写明全部算法、字段顺序、编码规则与非法输入处理，并纳入 #2 的三项决策
- [x] golden vectors 文件不少于 20 组，覆盖全部哈希类型及非法输入/边界，字段包含 id/类型/输入/期望哈希/说明
- [x] Java 实现与测试逐位匹配全部向量
- [x] 独立参考校验脚本从同一向量文件算出相同结果，避免同一实现自证
- [x] 向量与脚本可被后续幂等执行器和 Python 阶段直接复用
