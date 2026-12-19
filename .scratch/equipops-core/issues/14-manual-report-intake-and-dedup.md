# 14: 人工报修建单、重复并入与单号/停机关联

**What to build:** `POST /api/work-orders` 人工报修端到端切片：校验操作工/维修工/维修主管角色与设备数据范围；`fault_type_code` 必填并解析默认 `title`/`priority`；`occurred_at` 缺省 now、带偏移 ISO-8601 转 UTC，合法窗口 `[now-24h, now+5min]` 越界 400 `EVENT_TIME_OUT_OF_RANGE` 且不落库；同事务写 `equipment_event(manual_report)`、`work_order_source_event`（服务端生成 UUID `source_event_id`）与工单（新建或并入同设备同故障开放工单），返回 201 新建 / 200 并入标记与 `source_event_id`。建单与 `work_order_no_seq` 在同一事务内单号自增（**不使用 `REQUIRES_NEW`**），单号格式 `WO-yyyyMMdd-序号`（Asia/Shanghai，至少 4 位零填充）。`active_dedup_key` 唯一索引处理并发建单与并入；同事务创建或关联停机（`primary`/`linked`、开始时间回拨规则、设备 `down`），写初始状态历史与审计；接入 #13 幂等执行器。

**Blocked by:** #12 设备目录、扫码与选人只读接口; #13 幂等执行器

**Status:** ready-for-agent

- [ ] 人工报修新建返回 201，同设备同故障开放工单并入返回 200；`equipment_event`、`work_order_source_event`、工单同事务落库且内容/哈希正确
- [ ] 单号与 `work_order_no_seq` 在同一建单事务内行锁自增（非 `REQUIRES_NEW`），格式与日界线正确；并发创建同设备同故障只建一张开放工单（C-06）
- [ ] 事件时间窗口越界返回 400 且无任何落库副作用，边界值允许
- [ ] 停机关联正确：无活跃停机且勾选停机时新建 `primary` 停机并置设备 `down`；已有活跃停机时一律 `linked` 且按规则回拨开始时间
- [ ] 初始 `work_order_status_history` 当前行与审计记录（按 #3）正确落库
- [ ] 幂等同 key 回放/冲突、角色 401/403、设备数据范围 404 测试通过
