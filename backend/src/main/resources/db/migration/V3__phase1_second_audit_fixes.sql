-- Phase 1 second-audit fixes (MySQL 8.4):
-- 1) pause issue baseline movement id for continue-repair gating
-- 2) widen cumulative spare_part columns and rebuild available_quantity

alter table work_order_pause
    add column issue_baseline_movement_id bigint not null default 0 after duration_seconds;

update work_order_pause p
set p.issue_baseline_movement_id = coalesce((
    select max(m.id)
    from stock_movement m
    where m.work_order_id = p.work_order_id
      and m.`type` = 'issue'
      and m.created_at <= p.started_at
), 0);

alter table spare_part
    drop column available_quantity;

alter table spare_part
    modify column on_hand_quantity decimal(20,2) not null default 0,
    modify column reserved_quantity decimal(20,2) not null default 0,
    modify column issued_quantity decimal(20,2) not null default 0,
    modify column returned_quantity decimal(20,2) not null default 0;

alter table spare_part
    add column available_quantity decimal(20,2) generated always as (
        on_hand_quantity - reserved_quantity
    ) virtual after reserved_quantity;
