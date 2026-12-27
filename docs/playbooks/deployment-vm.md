# Playbook：部署与 VM 运行环境

<!-- doc-meta
summary: 部署 Compose 栈、切换本机/VM 环境、更新演示栈或排查运行问题时读本文的 Context Pack 与操作约束。
tags: playbook, deployment, vm, docker, compose, environment
-->

## 适用任务

修改 `compose.yaml`/Dockerfile/`.env.example`、在 `user-center-vm` 部署或重建服务、配置监控隧道、排查演示栈运行环境问题。

## Context Pack

### 必读

- `docs/deployment.md#3. 启动顺序`
- `docs/deployment.md#10. 本机与 VM 开发环境`
- `docs/deployment.md#8. 常见问题`

### 按需

- `docs/deployment.md#2. 容器清单`
- `docs/deployment.md#5. 日常操作`
- `docs/deployment.md#6. 监控三件套访问`
- `docs/deployment.md#7. 验收检查清单`
- `docs/deployment.md#9. 边界`

### 明确不读

- `docs/archive/` 历史部署/审计记录。
- `.env` 真实凭证、模型 Key 与数据库密码（只在 VM 本地按需读取，绝不写入回复或仓库）。
- 业务领域、AI 评测与许可文档。

## 执行要点

- 项目完整环境固定为 `ssh user-center-vm`（仓库 `/home/wwp/equipops-ai`，Compose 项目 `equipops-ai`）；不要用代理环境列表里的 `vm` 云主机替代。
- 本机 Windows 无 Docker/MySQL；纯编译/单测在本机，真实 MySQL/全量集成/演示栈/E2E 在 VM。
- 同步源码排除 `.git`、`.scratch`、`backend/target`、`frontend/node_modules`、`frontend/dist`、`frontend/test-results`；绝不覆盖 VM `.env`、`backups/` 与语料原始字节；保持语料 LF 换行（否则 `rag-index` 报 `file_hash mismatch`）。
- 演示栈重建/重置、监控隧道、端口绑定与账号见 `docs/deployment.md#10. 本机与 VM 开发环境`；部署时不要默认重建卷，除非明确需要干净库。
- 部署相关配置矩阵以 `.env.example` 与 `docs/deployment.md` 为准；不在文档/仓库记录真实密钥。

## 验证

```bash
# 在 VM /home/wwp/equipops-ai（或临时验收目录）
docker compose -p equipops-ai config -q
docker compose -p equipops-ai ps
curl -fsS http://127.0.0.1:18080/actuator/health
# 监控隧道建立后在本机验证
curl -fsS http://127.0.0.1:13000/-/ready
```

- 部署后按 [observability.md](observability.md) 的验证段落复核监控；全量测试与 E2E 按 [testing-verification.md](testing-verification.md) 执行；测试/契约基线只看 [status.md](../status.md)。