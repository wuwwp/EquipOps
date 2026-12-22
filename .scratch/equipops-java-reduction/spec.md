# EquipOps 生产与测试代码精简实施说明

**交接给 Claude Code**　用户已确定目标和边界。规划阶段只完成了调研和交接文档，尚未精简 Java 代码或重跑项目测试。请在用户指定的 EquipOps 工作区直接实施。仓库根目录的 `CLAUDE.md` 通过 `@AGENTS.md` 引入项目规则，无需访问原聊天或在线简报。

## 交接约定

**Claude Code 续做方式**　每批结束时在 `.scratch/equipops-java-reduction/execution-report.md` 记录已验证的改动、待验项、回退情况和下一步。完成基线后继续实施后续工单。若会话中断，先对照执行记录、当前工单和 `git status` 确认实际进度，避免重做已验证的批次。

在 EquipOps 仓库根目录工作，遵循 `AGENTS.md`。第一次从 [工单 01](issues/01-baseline.md) 的 `## Context Pack` 开始，按顺序执行至 07。每次进入下一单都先读该单的 Context Pack，按标题定位文档小节。若接手时已有执行记录，先核实当前差异和证据，从第一项未完成的工作继续。

**用户已确认的要求**

- 以生产和测试 Java 代码合计净减少 **50%** 为目标。两部分没有各自的减幅配额。质量优先，不能承诺安全减半。若继续删减会破坏现有功能、测试有效性或可维护性，保留相关实现并说明原因。
- 生产代码可以深度精简。保留现有业务模块的职责、对外接口、数据语义和运行行为。可以删除经核实无用的逻辑、合并等价实现和多余的转发层。不要重新划分业务职责。
- 测试允许深度重构。可以参数化、共用准备数据、构造请求、合并相同流程。每个场景仍要可追溯、能定位失败，保留有效断言、隔离性、故障注入、并发和真实数据库验证。
- 文档、配置、迁移、脚本、生成物和依赖不计入目标。禁止靠挤压排版、删有价值的注释、搬移逻辑到其他文件类型、放宽断言、减少输入组合或跳过测试取得减幅。

**实施原则**

1. 工单中的类和方法是有证据的候选。先核对当前实现和依赖。已有等价改动就验证并跳过，发现行为不同就缩小范围。候选没有清晰收益时可以直接保留并记录理由，继续下一项。
2. 先在同一生产版本比较新旧测试，再用已核实的测试验证生产改动。不要同时改生产行为和测试期望来消除失败。保留真实 MySQL、内存 HTTP、单元及契约验证各自的独立证据。
3. 每批保存独立差异和验证结果。先查工作区已有修改，保护用户工作。行为偏差、漏测、共享状态污染或代码更难理解时停止推广，复查基线，撤回本批相关差异，重跑受影响场景。不要重置整个工作区。
4. 缺少环境时记录具体缺口和受影响范围，继续可独立验证的工作。不得把跳过当通过。未验证的依赖项不能作为下一批已通过的依据。

## 执行顺序

工单编号从 01 开始，批次编号沿用原计划的 0 至 6。各路径相对仓库根目录。Java 类默认位于 `backend/src/main/java/com/equipops/` 或 `backend/src/test/java/com/equipops/`，可按类名检索。

| 工单 | 批次与范围 | 交付证据 |
| --- | --- | --- |
| [01](issues/01-baseline.md) | 0　固定起点和验收基准 | 版本、原始差异、行数、测试环境及原始结果 |
| [02](issues/02-inventory-pilot.md) | 1　库存幂等测试试点 | 发料、退库、释放三例的新旧对照和净减量 |
| [03](issues/03-test-support.md) | 2　测试工具与数据准备 | 调用方隔离、时间转换与两次回滚证据 |
| [04](issues/04-scenario-refactor.md) | 3　按模块重构测试 | 场景映射、组合完整性、原生产版本的回归结果 |
| [05](issues/05-shared-production.md) | 4　共用响应组装和限流逻辑 | HTTP、审计、并发与重放结果不变 |
| [06](issues/06-module-cleanup.md) | 5　模块内清理 | 已证实的依赖关系、保留理由和分模块回归 |
| [07](issues/07-acceptance.md) | 6　全量验收 | 完整测试证据、差异检查、最终净减量及限制 |

## 计量口径

规划基线为 `070833b66ce05820b7f8f5b9189b3e600d9f0f02`。按受版本控制的 Java 源码物理行计数，含空行和注释。原版生产 210 个文件、16,352 行，测试 81 个文件、40,501 行，合计 291 个文件、**56,853 行**。达到 50% 需净减至少 28,427 行，剩余不超过 28,426 行。此数只用于衡量成效。

- 用 `git grep -c '^' 070833b -- '*.java'` 逐文件复核历史行数。若是浅克隆或无该提交，保留上述历史值作参考，并明确当前实际起点。
- 实施前后在相同目录用下面的 PowerShell 命令按工作区文件计数。包含新增但尚未跟踪且未被忽略的 Java 文件，排除已经删除的文件。核对所有新增文件，防止漏算公共代码。对源码目录外出现的 Java 文件单独查明用途。
- 净减量等于起始行数减最终行数，减幅等于净减量除以起始行数。若起点与历史不同，分别报告本次实际减幅和相对历史基线的差异。不要累加 Git 每次提交显示的删除行数。

```powershell
$rows = git -c core.quotepath=false ls-files --cached --others --exclude-standard -- '*.java' |
    Sort-Object -Unique | ForEach-Object {
        if (Test-Path -LiteralPath $_ -PathType Leaf) {
            $group = switch -Wildcard ($_) {
                'backend/src/main/*.java' { 'production' }
                'backend/src/test/*.java' { 'test' }
                default { 'other' }
            }
            $path = (Resolve-Path -LiteralPath $_).Path
            [pscustomobject]@{ Group = $group; Lines = [IO.File]::ReadAllLines($path).Length }
        }
    }
$rows | Group-Object Group | ForEach-Object {
    [pscustomobject]@{ Group = $_.Name; Files = $_.Count; Lines = ($_.Group | Measure-Object Lines -Sum).Sum }
}
[pscustomobject]@{ Group = 'total'; Files = $rows.Count; Lines = ($rows | Measure-Object Lines -Sum).Sum }
```

## 验证命令

前提为 JDK 21、Maven、Node.js 和 npm。建议用独立的测试环境，完整 Java 验收需要 Docker、Testcontainers 和 `mysql:8.4` 镜像。规划时 Windows 的 PATH 未找到 Docker。接手后重新探测当前环境，能使用已有的合适环境就执行全量验证。记录实际镜像版本、命令、退出码和报告位置。

在 `backend/` 执行。首行用于库存定向验证，第二行用于快速核对路由，第三行用于基线、测试重构完成和最终验收。Linux 使用 `mvn`。每次清理构建目录前先另存上一轮报告，避免覆盖证据。

```powershell
mvn.cmd -B -ntp '-Dtest=ReservationConflictHttpIntegrationTest' test
mvn.cmd -B -ntp '-Dtest=OpenApiContractConsistencyTest' '-Dcontract.strict=true' test
mvn.cmd -B -ntp '-Dcontract.strict=true' clean test
```

在仓库根目录逐项执行以下检查。若契约工具依赖尚未就绪，按 `scripts/check-openapi` 在 `tooling/contract-check/` 用锁文件安装，Linux 用 `npm`。每条检查单独核对结果。

```powershell
node scripts/verify_hash_vectors.mjs
node tooling/context-check/check.mjs
node tooling/contract-check/check.mjs
npm.cmd --prefix tooling/contract-check run lint
git diff --check
git diff --cached --check
```

工作区检查之外，若实施期间已有提交，还要对比实施起点到最终版本的完整差异，检查新增文件。普通 Maven 测试允许部分路由缺失，最终必须开启 `contract.strict=true`。

## 验收与交付

历史证据在 `.scratch/equipops-core/phase1-core-loop-acceptance-report.md` 第 4–8、16.3、17 节。第 16.3 节运行的是 `b33b0be` 的快照，至规划基线间相关实现和测试未变。历史 367 个用例中，80 个真实 MySQL、157 个内存 HTTP 或过滤器、130 个其他测试。重构后用例数可因参数化改变，必须逐项解释差异。一个测试可能含多个输入组合，单比总数无法证明等价。

**完整通过**要求原有场景、业务副作用和关键断言保留，严格路由、契约与静态检查通过，全量运行无失败、错误或跳过。曾在 Windows 上出现 287 通过、80 跳过，不能据此宣称实库通过。历史全量也未在实库触发 `JdbcIntakeRepository.updateEquipmentEventTimes` 的唯一键冲突分支。若要改动这条路径，须先补足对应实库证据，无法验证则保留现状。

在本目录的 `execution-report.md` 或等价交付报告中逐批记录以下信息，便于另一位接手者续做。不要将规划数据填作新执行结果。

- **进度**　当前工单、完成与待验项、修改文件、已回退的尝试、下一步及未解决限制。
- **场景对应**　原类名与方法、角色及输入组合、预期结果与副作用、新类名与用例参数、验证证据。记录已变更测试，未改部分可按套件汇总。
- **验证**　运行环境、命令、通过数、失败数、错误数、跳过数及原因，区分历史和本轮结果。标明真实 MySQL 证据。
- **结果**　生产、测试、合计各自的起始行数、结束行数、净减量与百分比。给出保留代码的位置和理由，明确是否完成全量验收及是否达到 50%。
