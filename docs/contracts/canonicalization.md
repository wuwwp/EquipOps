# EquipOps 规范化与哈希规范（第一阶段，门二冻结）

<!-- doc-meta
summary: JSON/文本/查询规范化、请求哈希与 golden vectors 校验规范。
tags: contracts, canonicalization, hashing
-->

> 状态：冻结（边界规则依据 `docs/contracts/phase1-decisions.md` §2 与历史审计决策；2026-12-20 审计硬化补充回写不改变既有向量，历史审计见 [phase1-audit-decisions-2026-12-21.md](../archive/reports/phase1-audit-decisions-2026-12-21.md)；哈希输入定义依据 [api.md](../api.md) §3）。
> 适用：`payload_hash`、`request_hash`（JSON 请求）、`text_hash`、`file_hash`、`excerpt_hash`、`prompt_hash`、`response_hash`。所有哈希统一为 UTF-8 无 BOM 输入的 SHA-256，输出 64 位小写十六进制 `[0-9a-f]{64}`。
> 机器向量：`tests/fixtures/hash/vectors.jsonl`（25 组基础向量）与 `backend/src/test/resources/canonical/hardening-vectors.jsonl`（12 组硬化向量）。Java 实现位于后端 `com.equipops.shared.canonical`；独立参考校验脚本为 `scripts/verify_hash_vectors.mjs`。

## 1. 编码与通用错误

- 所有规范化 JSON / 文本输入按 UTF-8 编码，不带 BOM。
- 输入开头出现 UTF-8 BOM 字节 `EF BB BF`（等价于解码后首字符 U+FEFF）时**拒绝**，不自动剥离；错误类别 `BOM`。字符串内部的 U+FEFF 作为普通字符保留。
- 无法按严格 UTF-8 解码时拒绝；错误类别 `INVALID_ENCODING`。
- 字符串、对象键、文本输入及 query 解码结果中不得出现未配对的 UTF-16 代理码位（`U+D800`–`U+DFFF`）；出现时拒绝，错误类别 `INVALID_ENCODING`（JSON 转义 `\uD800` 等同样拒绝，不得静默替换为 `?`）；合法成对代理（如 `\uD83D\uDE00`）正常保留并编码为对应 UTF-8 码点。规范化与哈希输出统一使用严格 UTF-8 编码（编码错误报告 `REPORT`）。
- `null` 保留，未提供的字段不补，数组保持原顺序。
- 错误类别（供向量与跨语言实现对齐）：
  `BOM`、`INVALID_ENCODING`、`DUPLICATE_KEY`、`INVALID_JSON`、`EXPONENT_NOT_ALLOWED`、`DECIMAL_PRECISION_EXCEEDED`、`INVALID_QUERY_ENCODING`、`INVALID_REQUEST_PART`。

## 2. 规范化 JSON（`canonical_json`）

用于 `payload_hash`、`prompt_hash` 以及 `request_hash` 的 body 段。

### 2.1 解析规则

- 严格 RFC 8259 JSON：不接受注释、单引号、尾随逗号、`NaN`/`Infinity`、前导零数字（如 `01`）、尾随多余 token。
- 任意嵌套层级的对象键必须唯一；出现重复键（如 `{"a":1,"a":2}`）立即拒绝，错误类别 `DUPLICATE_KEY`，不允许后值覆盖。
- 空输入或非法 JSON 拒绝，错误类别 `INVALID_JSON`。

### 2.2 输出规则

- 无任何多余空白；对象 `{}`、数组 `[]` 原样输出。
- **对象键排序**：按 Unicode 码点序列升序递归排序（不是 UTF-16 code unit 顺序）。例如 `"A" < "a" < "中" (U+4E2D) < "" < "😀" (U+1F600)`。
- **数组**：保持原顺序。
- **字面量**：`true` / `false` / `null` 原样小写输出。
- **字符串**（RFC 8259 最小转义）：
  - `"` → `\"`，`\` → `\\`；`/` 不转义。
  - 控制字符 U+0008、U+000C、U+000A、U+000D、U+0009 分别写 `\b`、`\f`、`\n`、`\r`、`\t`。
  - 其余 U+0000–U+001F 控制字符写 `\u00xx`（**小写**十六进制）。
  - 非 ASCII 字符按原 UTF-8 字符输出（不转 `\uXXXX`）；字符串内部的 U+FEFF 原样保留。
- **数字**：
  - 语法：可选 `-`，整数部分（`0` 或非零数字后跟数字），可选小数部分（`.` 后至少一位数字）；不接受前导 `+`、前导零、指数记号 `e`/`E`。
  - 出现指数记号拒绝，错误类别 `EXPONENT_NOT_ALLOWED`。
  - 小数去尾随零；小数部分清空后省略小数点；整数值写整数形式（`1.0` → `1`，`1.50` → `1.5`）。
  - `-0`、`-0.0`、`-0.00` 统一归一为 `0`。
  - 精度上限（覆盖第一阶段最大列 `decimal(14,2)`）：规范化后整数部分最多 12 位、小数部分最多 2 位；超出拒绝，错误类别 `DECIMAL_PRECISION_EXCEEDED`。

## 3. 文本规范化（`text_hash` / `excerpt_hash`）

输入以 U+FEFF 开头时拒绝（错误类别 `BOM`），其余按以下步骤依次执行：

1. Unicode **NFKC** 规范化；
2. 去除首尾空白；
3. 将连续空白折叠为单个 ASCII 空格 U+0020。

空白集合按 Unicode `White_Space` 属性：U+0009–U+000D、U+0020、U+0085、U+00A0、U+1680、U+2000–U+200A、U+2028、U+2029、U+202F、U+205F、U+3000。不做大小写转换，不删除其他字符；全部为空白时结果为空串。

## 4. 规范化 query

输入为不含前导 `?` 的原始 query 串（空串表示无 query）：

1. 按 `&` 拆分，忽略空段；每段按第一个 `=` 拆成 key 与 value，缺少 `=` 时 value 为空串（裸 `key` 与 `key=` 等价）。
2. 对 key 与 value 分别做百分号解码：`%HH` 解为一个字节（`H` 仅允许 ASCII 十六进制 `[0-9A-Fa-f]`，大小写均可），其余字符按 UTF-8 字节处理；`+` 按字面加号处理，不转为空格（RFC 3986，不采用 form-urlencoded 的 `+` 空格语义）。解码后必须是以严格 UTF-8 表示的有效字符串；非法 `%` 序列（含全角数字等非 ASCII 字符）或非法 UTF-8 拒绝，错误类别 `INVALID_QUERY_ENCODING`。
3. 按**解码后的 key** 的 Unicode 码点升序排序；同名 key 保持原出现顺序（稳定排序）。
4. 对 key 与 value 按 RFC 3986 百分号编码（UTF-8）：`A-Za-z0-9-._~` 不编码，其余每个字节编码为大写 `%HH`（空格为 `%20`，`+` 为 `%2B`）。value 为空也必须输出 `key=`。
5. 以 `&` 连接为 `key=value`。空 query 的结果为空串。

示例：`?b=&a=1&flag` → `a=1&b=&flag=`；`tag=b&tag=a&q=a%20b&flag` → `flag=&q=a%20b&tag=b&tag=a`。

## 5. 请求哈希 `request_hash`

仅适用于 JSON 写请求（multipart 附件上传公式不属于本期，留待附件阶段）：

```
request_hash = sha256( UTF8( method + "\n" + path + "\n" + canonical_query + "\n" + canonical_json_body ) )
```

- `method`：大写 HTTP 方法（`[A-Z]+`），原样使用。
- `path`：实际请求路径（以 `/` 开头，含具体资源 id，不含 `?` 与 `#`，不做解码/重编码）。
- `canonical_query`：按 §4 规范化；无 query 时为空串。
- `canonical_json_body`：按 §2 规范化 JSON body；无 body（字段缺失或 `null`）时为空串；body 为字符串时必须是合法 JSON。
- 四段按固定顺序以单个换行符 `\n` 连接；即使 query 或 body 为空也保留对应分隔换行。
- 任何段不合法（method/path 不合规等）拒绝，错误类别 `INVALID_REQUEST_PART`。

## 6. 哈希类型汇总

| `hash_kind` | 输入 | 哈希输入字节 |
|---|---|---|
| `payload_hash` | JSON 原文（字符串） | `UTF8(canonical_json(payload))` |
| `request_hash` | 结构化请求 `{method, path, query?, body?}` | 按 §5 的 UTF-8 字节 |
| `text_hash` | 原始文本 | `UTF8(normalize_text(text))`（§3） |
| `file_hash` | 原始文件字节（向量中为 `bytes_hex`） | 原始字节流，不变换 |
| `excerpt_hash` | 原始摘录文本 | `UTF8(normalize_text(excerpt))`（§3） |
| `prompt_hash` | prompt 消息 JSON 原文（字符串） | `UTF8(canonical_json(prompt_json))` |
| `response_hash` | 模型原始响应体（字符串按 UTF-8 编码为原始响应字节） | 原始响应字节直接哈希：不剥离 BOM、不因 BOM 拒绝，空白/换行/非 ASCII 原样保留，不做规范化 JSON |

## 7. Golden vectors 格式

`tests/fixtures/hash/vectors.jsonl` 每行一个 JSON 对象：

| 字段 | 含义 |
|---|---|
| `id` | 向量编号（`V01`…） |
| `hash_kind` | 上表七种之一 |
| `input_type` | `json` / `request` / `text` / `bytes_hex` |
| `input` | 对应输入：JSON 原文串 / `{method,path,query?,body?}` / 文本串 / 十六进制字节串 |
| `expect_error` | `true` 表示该向量必须被拒绝，`false` 表示成功 |
| `error_kind` | 拒绝时的错误类别（成功为 `null`） |
| `expected_sha256` | 成功时的 64 位小写十六进制 SHA-256（拒绝为 `null`） |
| `notes` | 用例说明 |

当前基础向量集共 25 组，覆盖 7 种哈希类型、键排序、嵌套/数组保序、`null`、空白、最小转义、数字规范化、query 规范化、JSON 与文本的 BOM、重复键、指数、精度超限、尾随 token、非法 query 编码等边界。`response_hash` 按原始响应字节计算，不剥离或拒绝 BOM。

另设 12 组硬化向量 `H01`–`H12`（`backend/src/test/resources/canonical/hardening-vectors.jsonl`，期望值由独立 Node 参考实现固定）：覆盖字符串与对象键中的孤立高/低代理转义、合法成对代理（emoji）、字面 `?`、转义后同名重复键、嵌套数组孤立低代理、全角百分号与非 ASCII 十六进制、合法 `%41` query 及文本规范化孤立代理拒绝。

## 8. 校验方式

- Java：`cd backend && ./mvnw -B -ntp test` 中 `HashVectorTest` 读取同一份 `vectors.jsonl` 并与 Java 实现逐位比对（含非法向量错误类别）；`HardeningVectorTest` 校验 `hardening-vectors.jsonl` 的 12 组固定硬化向量。
- 独立参考实现（不依赖 Java）：`node scripts/verify_hash_vectors.mjs` 从同一向量文件计算并校验全部预期值；Python 阶段可直接复用该 JSONL 格式。
