# Triage Labels

<!-- doc-meta
summary: 五个规范分诊角色到本仓库本地 issue tracker 标签字符串的映射。
tags: guide, triage, labels, issue-tracker
-->

技能以五个规范分诊角色交流。本文件把这些角色映射到本仓库 issue tracker 实际使用的标签字符串。

| mattpocock/skills 中的标签 | 本仓库 tracker 中的标签 | 含义                                     |
| -------------------------- | ------------------------ | ---------------------------------------- |
| `needs-triage`             | `needs-triage`           | 维护者需要评估此 issue                   |
| `needs-info`               | `needs-info`             | 等待报告人补充信息                       |
| `ready-for-agent`          | `ready-for-agent`        | 已完全明确，可交给 AFK agent             |
| `ready-for-human`          | `ready-for-human`        | 需要人工实现                             |
| `wontfix`                  | `wontfix`                | 不会处理                                 |

当技能提到某个角色（例如“打上 AFK-ready 分诊标签”），使用上表对应的标签字符串。

本仓库当前直接使用上表五个标签，无需改名。Issue tracker 约定见 [issue-tracker.md](issue-tracker.md)。