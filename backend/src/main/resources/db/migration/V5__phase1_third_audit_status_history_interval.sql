-- Phase 1 third-audit fix (MySQL 8.4):
-- Status history intervals must never be negative. Repair existing anomalous
-- rows conservatively (zero-length interval at entered_at) before adding the
-- database check constraint, and enforce entered_at <= left_at at the database.

update work_order_status_history
set left_at = entered_at
where left_at is not null
  and left_at < entered_at;

alter table work_order_status_history
    add constraint chk_wo_status_history_non_negative
        check (left_at is null or left_at >= entered_at);
