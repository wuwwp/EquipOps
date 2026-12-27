# 工单接口：后续未实现设计

<!-- doc-meta
summary: 后续未实现的工单扩展设计：转单、附件、更正；不得按现行接口实现或验收。
tags: api, work-order, future, deferred
-->

> **非现行实现**：本文件只保留 v14 后续设计，当前无对应 OpenAPI operation/Controller/表；不要按现行接口实现或验收。现行接口见 [工单接口（现行实现）](work-orders.md)。

## 4.2 工单（后续未实现设计：转单、附件、更正）

| 方法 | 路径 | 谁 | 幂等 | 说明 |
|---|---|---|---|---|
| POST | `/api/work-orders/{id}/transfers` | 维修工 own | 是 | **（后续未实现）** `{reason, to_technician_id?}`；仅 `assigned`/`accepted`；数据库唯一约束保证同工单最多一条 pending；若给出 `to_technician_id` 必须是启用状态的维修工且 ≠ 原负责维修工，否则 400 `VALIDATION_ERROR` |
| GET | `/api/work-orders/{id}/transfers` | 维修主管（全部）；维修工（仅返回自己发起的与涉及自己的记录；工单不在其数据范围或记录与其无关 → 404） | — | **（后续未实现）** 该工单转单申请列表（id、from/to、reason、status、审批信息），供主管取 `transfer_id` |
| GET | `/api/transfers` | 维修主管 | — | **（后续未实现）** 转单待审批队列：`?status=pending`（缺省默认 `pending`），跨工单返回待审批申请与 `transfer_id`；仅不支持的 status 值 → 400 `VALIDATION_ERROR` |
| POST | `/api/work-orders/{id}/transfers/{transfer_id}/review` | 维修主管 | 是 | **（后续未实现）** `{decision: "approved"|"rejected", to_technician_id?, comment}`；最终接手人必须是启用维修工且 ≠ 原负责维修工，审批后接手人仍为空 → 400 `VALIDATION_ERROR`；批准后改派、状态回 `assigned`、安全许可新建重置版本（HOLD）；**预占不随转单转移**：遗留预占保留在原工单（仍绑定工单），新负责维修工可见并可基于既有预占继续申请发料（`issue` 仍按原规则只校验预占/库存条件），主管可释放剩余预占 |
| POST | `/api/work-orders/{id}/attachments` | 按 `owner_type` 矩阵（见 §4.7）：`report`→操作工（仅自己报的）、维修工（被指派给自己的或自己报的）、维修主管；`repair_record`→仅当前负责维修工（`in_progress` 当前周期）；`acceptance_record`→操作工（本车间设备/自己报的；仅在验收记录生成后，`passed→pending_close` 或 `rejected→returned`） | 是 | **（后续未实现）** `multipart`：`file`、`owner_type`（`report`/`repair_record`/`acceptance_record`）、`owner_id`；`owner_type=report` 时 `owner_id` 必须等于工单 id；`repair_record`/`acceptance_record` 时 `owner_id` 必须是对应记录且属于本工单（否则 400 `ATTACHMENT_OWNER_MISMATCH`）；jpeg/png/webp ≤5MB；每个归属对象 ≤5 张（上传事务先锁 `work_order` 行后计数，计数含 `pending`+`stored`、不含 `missing`，超过返回 409）；临时文件路径含幂等记录 id/随机上传实例，先占位再落盘（详见 §3）；`storage_status=pending` 提交后落盘；成功上传写 `audit_log(action='attachment.uploaded')`；返回 `{id, file_name, mime_type, size_bytes, storage_status}` |
| GET | `/api/attachments/{id}` | 操作工（本车间 + 自己报的）、维修工（own 或自己报的工单）、维修主管；备件员不可 | — | **（后续未实现）** 下载/预览附件；越界 404；`storage_status != stored` 或文件缺失 → 409 `ATTACHMENT_NOT_AVAILABLE`；成功下载写 `audit_log(action='attachment.downloaded')`（读取接口，不需要幂等键） |
| POST | `/api/work-orders/{id}/corrections` | 维修主管 | 是 | **（后续未实现）** 仅 `completed`：`{reason, changes}`；追加 `work_order_correction`，不改原记录 |

