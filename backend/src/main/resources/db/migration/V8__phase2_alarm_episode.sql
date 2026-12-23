-- Phase 2: continuous alarm episodes, recovery events and window aggregation.

create table alarm_episode (
    id bigint not null auto_increment,
    equipment_id bigint not null,
    fault_type_code varchar(32) not null,
    work_order_id bigint not null,
    status varchar(16) not null,
    active_key varchar(160) generated always as (
        case when status = 'active' then concat(equipment_id, ':', fault_type_code) else null end
    ) stored,
    started_at datetime(3) not null,
    last_seen_at datetime(3) not null,
    recovered_at datetime(3) null,
    window_started_at datetime(3) not null,
    window_count int not null default 1,
    occurrence_count int not null default 1,
    recovery_event_id varchar(128) null,
    created_at datetime(3) not null,
    updated_at datetime(3) not null,
    primary key (id),
    unique key uk_alarm_episode_active_key (active_key),
    constraint fk_alarm_episode_equipment foreign key (equipment_id)
        references equipment (id) on delete restrict on update restrict,
    constraint fk_alarm_episode_fault_type foreign key (fault_type_code)
        references fault_type (code) on delete restrict on update restrict,
    constraint fk_alarm_episode_work_order foreign key (work_order_id)
        references work_order (id) on delete restrict on update restrict,
    constraint chk_alarm_episode_status check (status in ('active', 'recovered')),
    constraint chk_alarm_episode_window_count check (window_count >= 1),
    constraint chk_alarm_episode_occurrence_count check (occurrence_count >= 1),
    key idx_alarm_episode_equipment_status (equipment_id, status),
    key idx_alarm_episode_work_order (work_order_id)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

alter table equipment_event
    drop check chk_equipment_event_type,
    add column alarm_episode_id bigint null after equipment_id,
    add column result_work_order_id bigint null after alarm_episode_id,
    add column aggregated tinyint(1) not null default 0 after event_type,
    add constraint fk_equipment_event_episode foreign key (alarm_episode_id)
        references alarm_episode (id) on delete restrict on update restrict,
    add constraint fk_equipment_event_result_work_order foreign key (result_work_order_id)
        references work_order (id) on delete restrict on update restrict,
    add constraint chk_equipment_event_type check (
        event_type in ('alarm', 'telemetry', 'report', 'recovery')
    ),
    add constraint chk_equipment_event_aggregated check (aggregated in (0, 1)),
    add key idx_equipment_event_episode (alarm_episode_id);