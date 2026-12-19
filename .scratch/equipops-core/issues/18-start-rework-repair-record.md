# 18: 开工、返工、维修记录与设备状态

**What to build:** 开工与维修过程纵向切片：`POST /api/work-orders/{id}/start` 处理 `accepted → in_progress`（创建 `repair_cycle`：`cycle_no=1, is_rework=false`）与 `returned → in_progress`（新周期 `cycle_no=当前最大+1, is_rework=true`），请求必须带 `expected_permit_version`，锁工单行后校验最新许可版本一致（否则 409 `PERMIT_VERSION_CONFLICT`）且结果 `RELEASE`（否则 409 `SAFETY_PERMIT_NOT_RELEASED`）；若有活跃停机则将设备置 `maintenance`；更新 `start_repair_at` 等字段按 #4 决策。`PUT /api/work-orders/{id}/repair-record` 支持当前周期维修记录 upsert（`cause`/`measures`/`test_result`/`labor_hours`），仅负责维修工且在 `in_progress` 当前周期可写。全部写状态历史与审计；权限按 own 范围；接入幂等执行器。

**Blocked by:** #17 安全许可提交、审批与版本查询; #4 决定暂停/恢复时间戳字段更新语义

**Status:** ready-for-agent

- [ ] `accepted → in_progress` 创建 `cycle_no=1,is_rework=false` 周期，时间戳符合 #4，设备状态联动正确
- [ ] `returned → in_progress` 创建 `cycle_no=max+1,is_rework=true` 周期（可用夹具或验收后退回路径验证）
- [ ] 许可版本不一致/非 `RELEASE`/缺 `expected_permit_version` 的错误码与状态保持正确；许可变更与开工并发按 C-13 唯一断言
- [ ] 维修记录在 `in_progress` 当前周期可新增/修改，非本人或非 `in_progress` 被拒；`labor_hours` 等字段校验正确
- [ ] 状态历史、审计（按 #3）与幂等回放/冲突测试通过
