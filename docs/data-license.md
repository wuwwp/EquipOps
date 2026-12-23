# EquipOps 数据与许可（v14）

> 配套：[设计基线](design.md)、[领域数据模型](domain-model.md)、[测试设计](testing.md)。
> 更新：2026-12-23（第三阶段实现同步）。**第三阶段语料现状**：`manifest.jsonl` 共 21 条；AWS MIT-0 `fault_diagnosis_guide.pdf` 与 `technician_training_manual.pdf` 已复制入 `agent/corpus/external/aws/` 并按 confirmed+external_ok 入索引；7 份自编 SOP（`agent/corpus/synthetic/`）登记为自有资料、confirmed+external_ok 入索引，2 份自编留出 SOP（`agent/corpus/holdout/`）不建索引用于留出评测；其余未确认许可的 PDF 未纳入，鑫磊手册仅作 local_only 不进入模型。当前索引 11 文档（9 indexed + 2 holdout）、23 父块、67 子块、23 allowlist 条；`tokenizer_version=zh-domain-v2`，`index_version=31d9cbd31e18780c32348dbac0852df52a107a938b1c44bbc795a93af70be043`。本文许可矩阵旧行中的“待补 manifest”为 v14 设计口径，现以 manifest 与 `agent/corpus/corpus_registry.json` 为准。

## 一、一期范围与数据规模

- 设备：**空压机 × 3 个车间 × 10~20 台**。
- 语料：空压机相关文档 + 通用维修安全 SOP + 合成故障案例；检索按 `equipment_type=air_compressor`（规范值，显示“空压机”）过滤。
- 评测：10 个金标工单 + 50 条 AI RAG 问题（约 80% 中文）+ 单独的本机手册检索展示测试；100 合成工单/100 RAG 问题放二期。

## 二、RAG 语料（一期基线）

| 语料 | 位置/链接 | 体量 | 许可状态 | 用法 |
|---|---|---|---|---|
| AWS 维护样例 | 源：https://github.com/aws-samples/sample-agentic-maintenance-assistant | 12 份 PDF / 7,974 字 | **confirmed / external_ok**（MIT-0） | 可公开、可改编、可发外部模型；做 SOP/故障报告/备件目录/巡检表样例 |
| 合成空压机 SOP / 故障案例 | 自己编写 | 若干 | **confirmed / external_ok**（自有） | AI 生成建议的主要语料；覆盖 E057 排气温度高、压力不足、异响、漏油等 |
| 特种设备安全法 | https://www.gov.cn/zhengce/2013-06/30/content_2602288.htm | 全文 | **confirmed / external_ok**（公开法律，引用条文） | 安全规则/合规问答 |
| CFDK 中文空压机维修工单 | https://github.com/chentao1999/CFDK | 约 1.1 万条、45 字段、6 千多条文本对 | **review_required**（README 写 CC BY-SA 3.0；需确认服务商条款；确认前默认 local_only） | 确认前**不进入一期正式检索库/正式 AI 评测集**，仅作本地候选资料；确认并记录确认人/日期后才可按 external_ok 纳入（署名+同协议） |
| 鑫磊空压机中文说明书 | 厂商官网公开 PDF：https://www.xinlei.com/public/uploads/files/20240311/5c45b1de595a4ef604a84e6c6ec9659f.pdf | 36 页 / 14,357 字 | **local_only**（版权） | 只本地检索/展示；检索片段不进入外部模型请求；做本地手册检索测试；可据此写合成 SOP |
| 汇川 ACC-F 控制器手册 | 公开 PDF（搜索“汇川 ACC-F 空压机控制器用户手册”） | 待核验 | 候选，**不进一期基线** | 二期候选；核验页数/字数后再入清单 |
| 国标（GB/T 33172/33173/33174 等） | https://openstd.samr.gov.cn/ | 在线查阅 | **local_only** | 只做参照；不整本复制入库/不外发 |
| 其他版权手册（Siemens/TECO/Quincy/齿轮泵/电机） | 厂商官网 | 见下表 | **local_only**（版权） | 二期候选；本地用 |

**一期 AI 可用语料**：AWS MIT-0 + 合成 SOP/案例 + 特种设备安全法条文。CFDK 在确认前只本地用；鑫磊只本地展示。

## 三、PDF 提取实测（pypdf）

| 文件 | 页数 | 提取字数 | 字/页 | 状态/用途 |
|---|---:|---:|---:|---|
| 鑫磊空压机中文手册 | 36 | 14,357 | 398 | 文本可提取（E057=1、排气温度=13、故障=82、保养=11、润滑油=32）；**表格/页码未逐页核对**，只做本地检索展示测试，**不作为 AI 引用正确率的必测来源** |
| AWS 样例（12 份合计） | 1~4/份 | 7,974 | — | 文本可读；可做 AI 评测语料（external_ok） |
| Quincy 空压机手册 | 58 | 95,468 | 1,646 | 英文；本地/二期 |
| 齿轮泵手册 | 31 | 52,818 | 1,703 | 英文；二期 |
| 电机 PdM 指南 | 118 | 135,593 | 1,149 | 英文；二期 |
| OSHA 机器防护 | 215 | 36,024 | 167 | 英文；review_required（页面可能有第三方材料，确认前默认 local_only） |

结论：文本能提取；但**表格结构、页码/章节准确性未逐页验证**；建库时保存页码/章节并抽样人工核对。鑫磊手册只做本地展示测试。

## 四、持久化索引设计（一期）

- 索引：**SQLite FTS5**（持久化文件，重启不丢）。
- 文档表 `rag_document`：`doc_id`、标题、类型、`equipment_type`（规范值，一期固定 `air_compressor`）、`version`、来源 URL、`license_tag`（external_ok/local_only）、`license_status`（confirmed/review_required/local_only）、`acquired_at`、`file_hash`（sha256 小写 64 位）、`confirmed_by`、`confirmed_at`；check 约束 `external_ok` 必须 `confirmed`。
- 分块表 `rag_chunk`：`chunk_id`、`doc_id`、页码、章节、`ordinal`、原文片段、`text_hash`（sha256 小写 64 位）。
- 索引元数据 `rag_index_meta`：`index_version`（计算纳入文档 `version/file_hash/license_status/license_tag` 与 chunk `chunk_id/text_hash/page/section/title`，规范化拼接后 sha256，64 位小写十六进制；**许可状态/标签变化必导致版本变化**；API/allowlist/agent_run 版本校验统一用这个字段）、`corpus_version`（仅人工可读标签，如 `2026-12-v1`，不用于校验）、`built_at`、`doc_count`、`chunk_count`。
- 建库脚本：可重复执行（按 doc_id 删除旧块再插入，或按文件哈希跳过）；内容/许可状态未变时 `index_version` 不变，变了则变化；输出建库报告（文档数、块数、索引版本、失败文件）。
- 检索：FTS5/BM25；**设备类型过滤通过 `rag_chunk JOIN rag_document ON doc_id` 后 `WHERE rag_document.equipment_type = 'air_compressor'`**；返回文档名、页码、章节、原文片段、分数、`text_hash`。
- 版本锁：`agent_run` 记录 `prompt_hash`、`sent_chunk_ids` 与 `sent_chunks`（每项含 `chunk_id/doc_id/title/page/section/license_status/license_tag/file_hash/text_hash`，只能是 confirmed + external_ok）、`citations`（每条含同样许可元数据、`title/page/section`、`excerpt`、`excerpt_hash = sha256(规范化 excerpt 的 UTF-8 字节)` 均 64 位小写十六进制）、`local_excerpts`（本地展示用，不发给模型，API 同名字段）、`input_redacted`/`redacted_fields`/`redaction_methods`、`license_validation`、`model_name/model_version`、`temperature=0`、**`index_version`**（不使用 `corpus_version` 存哈希）、`response_hash`；不保存完整 prompt 原文。哈希输入字节与规范化见 [API 契约](api.md) §3 与 [领域数据模型](domain-model.md) §3。
- **只读 allowlist 与前置/后置双校验**：建库脚本生成 allowlist（`{index_version, chunks:[{chunk_id, doc_id, title, page, section, file_hash, text_hash, normalized_text}]}`，只含 confirmed+external_ok chunk；`normalized_text` 为按摘录规范化规则处理的 chunk 原文，external_ok 内容本可外发，不增加暴露；不含 local_only 任何信息）；发布采用**临时文件 + fsync + 原子 rename**，并保留上一版文件；以命名卷/只读挂载同时提供给 Python 与 Java 只读使用，保证两侧读到同一份 allowlist。
  - **前置门禁（Python，调用模型前）**：allowlist 可读、`allowlist.index_version == rag_index_meta.index_version`、每个将进入 prompt 的 chunk 在 allowlist 且 `file_hash`/`text_hash` 匹配；任一不满足 → **不调用外部模型**，返回 `status=failed`、`error_code=LICENSE_ALLOWLIST_GATE_FAILED`、`citations=[]`、`manual_review_required`；Java 记 `license_validation=failed`、建 `agent_review(reason=license_violation)`。
  - **后置校验（Java，收到响应后）**：Java 启动加载 allowlist 并在文件变更时**整份重新加载**（不在请求中半读），单请求使用同一不可变快照；校验 `index_version`、`sent_chunks`/`sent_chunk_ids`、`citations` 元数据（含 `title/page/section`）/哈希命中 allowlist、`citations[].chunk_id` 属于本次 `sent_chunks`、`excerpt_hash` 与规范化 excerpt 一致且规范化 excerpt 是 allowlist 对应 chunk `normalized_text` 的子串；`local_excerpts` 中 `license_tag=local_only` 或 `license_status<>'confirmed'` 的 chunk 不得出现在 `sent_chunk_ids`/`sent_chunks`（confirmed+external_ok 的 chunk 允许同时出现在本地展示与发送列表）；任何缺失/不符丢弃输出（`LICENSE_VALIDATION_FAILED`，或保留 `LICENSE_ALLOWLIST_GATE_FAILED`/`OUTPUT_UNVERIFIED`）、清空 `citations`、建 `license_violation` 复核；allowlist 不可读或版本不匹配继续 fail closed（全部失败）。
  - **摘录完整性**：规范化 = Unicode NFKC + 首尾去空白 + 连续空白折叠为单空格；Python 校验摘录是 chunk 原文规范化文本的子串并计算 `excerpt_hash`，否则返回 `OUTPUT_UNVERIFIED`；Java 重算校验。
- 数据库归属：`rag_document`、`rag_chunk`、`rag_chunk_fts`、`rag_index_meta` 与 allowlist 只在 Python 侧构建（Java 只读 allowlist，不读 SQLite）；`agent_run`、`agent_review` 存 MySQL（与工单/通知/审计同库事务）。
- 输入防泄漏（**可选增强，不计入一期验收门槛，见设计基线 §11**；未实现时 `input_redacted` 恒为 false、不产生 `input_redaction` 复核）：Java 给自由文本带来源标签（`user_input`/`alarm_feed`/`history`）并限长（description/query/raw_fault_text ≤500 字，历史摘要每条 ≤200 字最多 5 条）；Python 规范化后做三层检测（与 `local_only` chunk 最长公共子串 ≥12 字、8 字 shingle 重叠率 ≥0.15、local_only 文档标题指纹），任一命中整字段剔除，返回 `input_redacted=true`、`redacted_fields`、`redaction_methods`，建 `agent_review(reason=input_redaction)`；整段无可发送症状文本则不调用模型。启发式为纵深防御之一，不宣称绝对识别改写/拼接；**边界声明**：检索片段中的 `local_only` 永不进入模型路；用户粘贴进自由文本的内容在一期不启用该增强时不保证拦截，前端固定提示“请勿粘贴版权手册/敏感内容”，风险接受记录见 [角色权限矩阵](permissions.md) §3。
- 一期不建 `knowledge_article`（关单生成知识草稿放二期）。
- 检索结果分两路：
  - `local_only`：只做本地展示，不进模型 prompt；
  - `external_ok` 且 `license_status=confirmed`：可进模型 prompt。
- 一期不做嵌入向量；二期再评估：嵌入模型、语言、维度、运行位置（2C4G 内存）、失败退化到 BM25。
- 2C4G 部署后记录一次启动后的实际内存峰值（Java/MySQL/Python/FTS）。

## 五、许可矩阵（细化，带三态）

许可状态：`confirmed`（已核对许可文本/条款）、`review_required`（需核对服务商条款/页面材料）、`local_only`（不允许外发）。

| 数据 | 来源 URL | 获取日期 | 许可 | 可改编 | 可商用 | 可发第三方模型 | license_status | license_tag |
|---|---|---|---|---|---|---|---|---|
| AWS 维护样例 | github.com/aws-samples/sample-agentic-maintenance-assistant | 2026-12-16 | MIT-0 | 是 | 是 | 是 | confirmed | external_ok |
| PureStrata | github.com/daikiito-dk/PureStrata | 2026-12-16 | MIT | 是 | 是 | 是 | confirmed（二期） | external_ok |
| 合成 SOP/案例 | 自编（`agent/corpus/synthetic/` 7 份 + `holdout/` 2 份） | 2026-12-23 | 自有 | 是 | 是 | 是 | confirmed（manifest 已登记 9 条） | external_ok（synthetic 入索引；holdout 不建索引） |
| 特种设备安全法 | gov.cn | 2026-12-16 | 公开法律 | 引用 | 是 | 是（引用条文） | **review_required（待补 manifest）**；准入条件：下载入库并登记 manifest 后 confirmed | local_only（确认前） |
| CFDK | github.com/chentao1999/CFDK | 2026-12-17 | CC BY-SA 3.0 | 是 | 是 | 待确认服务商留存/训练条款 | **review_required**（默认 local_only） | local_only（确认前） |
| OSHA | osha.gov | 2026-12-16 | 美国政府公开（页面可能含第三方材料） | 是 | 是 | 待确认页面材料 | **review_required**（默认 local_only） | local_only（确认前） |
| 鑫磊空压机手册 | xinlei.com（PDF） | 2026-12-17 | 版权 | 否 | 否 | **否** | local_only | local_only |
| Siemens/TECO/Quincy/齿轮泵/电机手册 | 厂商官网 | 2026-12-16/17 | 版权 | 否 | 否 | **否** | local_only | local_only |
| 国家标准 | openstd.samr.gov.cn | 2026-12-16 | 在线查阅 | 否 | 否 | **否** | local_only | local_only |

**规则**：
- 只有 `license_status = confirmed` 且 `license_tag = external_ok` 的片段能进模型 prompt；合法组合校验：`external_ok` 必须 `confirmed`；`local_only` 不可 `external_ok`（数据库/应用校验）。
- `review_required` 默认按 `local_only` 处理；完成核对并记录确认人/日期且登记 manifest 行后才可改 `confirmed`。
- 一期 AI 评测只用 confirmed + external_ok 且已登记 manifest 的语料；第三阶段已登记并入索引：AWS MIT-0 2 份（`fault_diagnosis_guide.pdf`、`technician_training_manual.pdf`）与自编 SOP 7 份；2 份自编留出 SOP 登记但不建索引。未确认许可的下载资料不纳入。
- 版权手册只本地检索/展示；检索片段中的版权/`local_only` 内容不进入模型请求；不整本提交公开仓库。用户粘贴进自由文本的内容在一期不启用输入防泄漏增强时不保证拦截，前端固定提示“请勿粘贴版权手册/敏感内容”，风险接受。
- 发送前脱敏（人员/联系方式去掉）。
- 测试：mock 模型服务记录请求体，断言不包含 `local_only` 文档的 chunk_id/文本（见 [测试设计](testing.md)）。

## 五之二、许可证据 manifest（不重新分发原文，v14）

- **实际路径**：`docs/licenses/manifest.jsonl`（UTF-8 无 BOM，每行一条 JSON 记录）；**AWS 维护样例 12 份 PDF 已落盘并登记**（`file_hash` 为 `Get-FileHash -Algorithm SHA256` 实测值，非编造）。
- 每份纳入语料的文档维护一条 manifest 记录，字段（与文件实际键名一致）：
  `doc_id`、`file_name`、`file_hash`（sha256 小写 64 位）、`source_url`、`repo_commit`、`downloaded_at`、`license`、`license_url`、`license_file_sha256`（仓库 LICENSE 原文 sha256）、`author_attribution`、`verifier`（核验人）、`verified_at`（核验日期）、`basis`（确认依据：许可条款/页面原文摘录/法律依据）、`change_history`（状态/标签/哈希变更记录，至少一条初始记录）。
- **`confirmed` 必须关联一条 manifest 记录**：无 manifest 记录的文档不得置 `confirmed`；由**建库脚本强制校验**——文档/片段在缺少对应 manifest 行（`doc_id` + `file_hash` 匹配）时拒绝置 `confirmed` 并拒绝建索引，不允许绕过。`NOTICE` 文件仅为摘要（文档列表、许可名、作者归属），以 manifest 为准。
- 状态/标签变更（如 `review_required → confirmed`、`external_ok`）须新增 `change_history` 并触发 `index_version` 与 allowlist 重新发布（并重新过建库脚本 manifest 校验）。
- manifest 不收录原文全文，不重新分发版权文档。

## 六、评测集与防泄漏（两组评测分开）

- `golden_work_orders`：10 个金标工单（第十轮由 20 裁剪）；带标准结论、期望状态、期望库存、期望审计、期望通知。
- **A. 索引内检索评测（50 题主指标）** `rag_eval_questions`：
  - **50 条，只使用 `confirmed` + `external_ok`、已登记 manifest（`docs/licenses/manifest.jsonl`）且已进入索引的语料**（一期当前可用：AWS MIT-0 12 份；合成 SOP/案例须生成并补 manifest、法律条文须下载入库并补 manifest 后方可纳入）；80% 中文；每条带标准答案、标准引用（doc_id、page、section、chunk_id，必须全部位于索引内）、可接受片段。
  - 引用判定：答案必须引用允许的 doc_id + 页码/章节 + 片段；引用不存在/不相关判错。
  - **引用正确率（主指标）** = 引用集合与标准引用集合匹配的题数 ÷ 50（必需引用全部命中且无错引）。
  - **引用精确率（辅指标）** = 正确引用条目数 ÷ 系统输出引用条目总数。
  - 通过标准：引用正确率 ≥ 90%；低依据/无依据转人工 100%。
- **B. 留出集泛化评测（观察项，第十轮降级：单独报告，不作为一期验收门槛、不作为交付阻塞项，防恒定拒答刷分）**：
  - 从一期实际纳入检索库的合成 SOP/案例语料中留出 **20% 不建索引**（CFDK/OSHA 在 `review_required` 期间不参与）；按文档/案例划分，与索引内语料不交叉。
  - 固定 **10 道不可答题**（标准答案只在未建索引的留出文档中，期望 `no_evidence`/`manual_review_required` 且不编造索引外引用）+ **10 道可答对照题**（答案在索引内 confirmed+external_ok 语料中，期望正常带索引内引用回答）；不混入 50 题主指标。
  - 观察指标：**无依据识别率** = 正确拒答不可答题 ÷ 10；**有效回答覆盖率** = 正确引用回答的对照题 ÷ 10；**拒答精确率** = 正确拒答不可答题 ÷（正确拒答不可答题 + 被误拒对照题）；**不可答题编造索引外引用必须为 0**（此项为硬约束）；三项比例目标 ≥ 90% 仅作报告参考。
  - 结果单独出报告，不进入引用正确率分母，不影响 A 组 50 题通过标准，也不作为一期验收门槛。
- **本地手册检索测试**：单独测鑫磊手册等 `local_only` 的本地检索/展示（如 E057 → 页码/片段），**不计入 AI 引用正确率**。
- 问题人工改写；评测报告记录：模型名/版本、提示词哈希、语料版本/索引版本、文档/块哈希、评测脚本版本、固定随机种子、依赖版本、Docker 镜像 digest、A/B 两组各自题数与指标。
- 合成数据：固定随机种子，保存生成脚本版本（如 `generator v1.0 + seed 20261217`）。

## 七、禁止事项

- 不把版权手册提交到公开仓库；不把版权手册整本/片段发给外部模型（检索片段中的 `local_only` 永不进入模型路；用户粘贴进自由文本的内容在一期可能进入，属已声明接受风险，由前端提示与操作规范兜底）。
- 不使用真实客户/员工隐私数据。
- 不把厂商宣传数字当作自己的实测结果。
- 不让模型生成“证据”；证据必须来自记录或文档。
- 不把 CFDK 数据说成自有数据；确认后使用也要保留署名与同协议。
- 未确认 `license_status` 的语料不得标成 `external_ok`。
