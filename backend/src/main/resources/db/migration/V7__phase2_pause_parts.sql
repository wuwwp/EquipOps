-- Phase 2: pause waiting-parts detail and per-part issued lookup index.

create table work_order_pause_part (
    id bigint not null auto_increment,
    pause_id bigint not null,
    part_id bigint not null,
    required_quantity decimal(20,2) not null,
    created_at datetime(3) not null default current_timestamp(3),
    primary key (id),
    unique key uk_wo_pause_part_pause_part (pause_id, part_id),
    constraint fk_wo_pause_part_pause foreign key (pause_id)
        references work_order_pause (id) on delete restrict on update restrict,
    constraint fk_wo_pause_part_part foreign key (part_id)
        references spare_part (id) on delete restrict on update restrict,
    constraint chk_wo_pause_part_required check (required_quantity > 0),
    key idx_wo_pause_part_part (part_id)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

alter table stock_movement
    add key idx_stock_movement_work_order_part (work_order_id, part_id, id);