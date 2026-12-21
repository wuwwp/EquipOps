-- Phase 1 third-audit fix (MySQL 8.4):
-- Correct legacy downtime rows that stored a future started_at (from the old
-- occurred_at up to now+5min flow) or an ended_at before started_at. The source
-- event's occurred_at in equipment_event / work_order_source_event is kept
-- unchanged as historical evidence; only the effective downtime interval is
-- clamped to non-negative order.

update downtime
set started_at = created_at
where started_at > created_at;

update downtime
set ended_at = greatest(ended_at, started_at)
where ended_at is not null
  and ended_at < started_at;
