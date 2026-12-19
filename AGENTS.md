# AGENTS.md

## Agent skills

### Issue tracker

Issue 与 spec 以 markdown 文件形式存放在本仓库 `.scratch/<feature-slug>/` 下。见 `docs/agents/issue-tracker.md`。

### Triage labels

沿用默认五类标签（`needs-triage`、`needs-info`、`ready-for-agent`、`ready-for-human`、`wontfix`），以 `Status:` 行记录在每个 issue 文件顶部。见 `docs/agents/triage-labels.md`。

### Domain docs

单上下文（single-context）：仓库根目录一个 `GLOSSARY.md` + `docs/adr/`。见 `docs/agents/domain.md`。

## 文档按需阅读路由（渐进式披露）

- 任何任务先读 `README.md`；禁止整篇通读 `docs/`，按任务只读指定章节；改文件前先用 Grep 定位标题或关键词。
- 工单状态机与业务规则：`docs/design.md` §4.1–§4.4；`docs/domain-model.md` §2.2/§2.4/§2.5；`docs/api.md` §4.2/§4.3
- 权限与认证：`docs/permissions.md` §2/§3/§5；`docs/api.md` §2/§3
- 库存、并发、幂等：`docs/design.md` §4.3/§4.5；`docs/domain-model.md` §2.4/§3；`docs/api.md` §3/§6
- 附件、停机、验收：`docs/design.md` §4.4；`docs/domain-model.md` §2.2/§2.5；`docs/api.md` §4.2
- SLA、通知、报表（后置）：`docs/operations-rules.md`；`docs/design.md` §4.6
- AI 助手（最后做）：`docs/design.md` §5；`docs/data-license.md`；`docs/api.md` §4.5/§5；`docs/testing.md` §7
- 测试：按用例编号查 `docs/testing.md` 对应小节；编码前放行门看 `docs/design.md` §9
