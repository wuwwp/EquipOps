-- EquipOps phase 1 core schema (24 tables).
-- All timestamps store UTC in datetime(3); quantities are decimal(12,2).
-- SQL keywords are lowercase by project convention.

create table workshop (
    code varchar(32) not null,
    name varchar(64) not null,
    primary key (code)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

create table equipment_type (
    code varchar(32) not null,
    name varchar(64) not null,
    primary key (code)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

create table fault_type (
    code varchar(32) not null,
    name varchar(64) not null,
    aliases json not null,
    equipment_type varchar(32) not null,
    default_priority varchar(16) not null,
    active tinyint(1) not null default 1,
    primary key (code),
    constraint fk_fault_type_equipment_type foreign key (equipment_type)
        references equipment_type (code) on delete restrict on update restrict,
    constraint chk_fault_type_priority check (default_priority in ('urgent', 'high', 'medium', 'low')),
    constraint chk_fault_type_active check (active in (0, 1)),
    key idx_fault_type_equipment_type (equipment_type)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

create table `user` (
    id bigint not null auto_increment,
    username varchar(32) not null,
    password_hash varchar(255) not null,
    display_name varchar(64) not null,
    role varchar(16) not null,
    workshop varchar(32) null,
    enabled tinyint(1) not null default 1,
    failed_login_count int not null default 0,
    locked_until datetime(3) null,
    last_login_at datetime(3) null,
    created_at datetime(3) not null default current_timestamp(3),
    updated_at datetime(3) not null default current_timestamp(3) on update current_timestamp(3),
    primary key (id),
    unique key uk_user_username (username),
    constraint fk_user_workshop foreign key (workshop)
        references workshop (code) on delete restrict on update restrict,
    constraint chk_user_role check (role in ('operator', 'technician', 'supervisor', 'storekeeper')),
    constraint chk_user_enabled check (enabled in (0, 1)),
    constraint chk_user_failed_login_count check (failed_login_count >= 0),
    constraint chk_user_operator_workshop check (role <> 'operator' or workshop is not null),
    key idx_user_workshop (workshop)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

create table equipment (
    id bigint not null auto_increment,
    asset_code varchar(32) not null,
    name varchar(64) not null,
    equipment_type varchar(32) not null,
    workshop varchar(32) not null,
    location varchar(128) not null,
    criticality char(1) not null,
    status varchar(16) not null default 'running',
    qr_token_id bigint null,
    commissioned_on date null,
    created_at datetime(3) not null default current_timestamp(3),
    updated_at datetime(3) not null default current_timestamp(3) on update current_timestamp(3),
    primary key (id),
    unique key uk_equipment_asset_code (asset_code),
    constraint fk_equipment_type foreign key (equipment_type)
        references equipment_type (code) on delete restrict on update restrict,
    constraint fk_equipment_workshop foreign key (workshop)
        references workshop (code) on delete restrict on update restrict,
    constraint chk_equipment_criticality check (criticality in ('A', 'B', 'C')),
    constraint chk_equipment_status check (status in ('running', 'down', 'maintenance', 'retired')),
    key idx_equipment_equipment_type (equipment_type),
    key idx_equipment_workshop (workshop),
    key idx_equipment_status (status),
    key idx_equipment_qr_token (qr_token_id)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

create table qr_token (
    id bigint not null auto_increment,
    equipment_id bigint not null,
    token varchar(255) not null,
    status varchar(16) not null default 'active',
    created_at datetime(3) not null default current_timestamp(3),
    revoked_at datetime(3) null,
    active_equipment_id bigint generated always as (
        case when status = 'active' then equipment_id else null end
    ) virtual,
    primary key (id),
    unique key uk_qr_token_token (token),
    unique key uk_qr_token_active_equipment (active_equipment_id),
    constraint fk_qr_token_equipment foreign key (equipment_id)
        references equipment (id) on delete restrict on update restrict,
    constraint chk_qr_token_status check (status in ('active', 'revoked')),
    key idx_qr_token_equipment (equipment_id)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

alter table equipment
    add constraint fk_equipment_qr_token foreign key (qr_token_id)
        references qr_token (id) on delete restrict on update restrict;

create table equipment_event (
    id bigint not null auto_increment,
    equipment_id bigint not null,
    source_type varchar(20) not null,
    source_event_id char(36) not null,
    event_type varchar(16) not null,
    occurred_at datetime(3) not null,
    payload json not null,
    payload_hash char(64) not null,
    received_at datetime(3) not null,
    created_at datetime(3) not null default current_timestamp(3),
    primary key (id),
    unique key uk_equipment_event_source (source_type, source_event_id),
    constraint fk_equipment_event_equipment foreign key (equipment_id)
        references equipment (id) on delete restrict on update restrict,
    constraint chk_equipment_event_source_type check (source_type in ('alarm', 'telemetry', 'manual_report')),
    constraint chk_equipment_event_type check (event_type in ('alarm', 'telemetry', 'report')),
    constraint chk_equipment_event_payload_hash check (char_length(payload_hash) = 64),
    key idx_equipment_event_equipment (equipment_id),
    key idx_equipment_event_occurred_at (occurred_at)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

create table work_order (
    id bigint not null auto_increment,
    order_no varchar(32) not null,
    equipment_id bigint not null,
    equipment_type varchar(32) not null,
    sla_class char(1) not null,
    source_type varchar(20) not null,
    fault_type_code varchar(32) not null,
    source_fault_code varchar(64) null,
    priority varchar(16) not null,
    status varchar(32) not null,
    title varchar(255) not null,
    description text null,
    is_downtime tinyint(1) not null default 0,
    reporter_id bigint null,
    assigned_to bigint null,
    assigned_by bigint null,
    assigned_at datetime(3) null,
    accepted_at datetime(3) null,
    start_repair_at datetime(3) null,
    submit_acceptance_at datetime(3) null,
    first_submitted_at datetime(3) null,
    accepted_acceptance_at datetime(3) null,
    closed_at datetime(3) null,
    closed_by bigint null,
    due_response_at datetime(3) null,
    due_resolve_at datetime(3) null,
    response_sla_result varchar(16) not null default 'pending',
    resolve_sla_result varchar(16) not null default 'pending',
    dedup_key varchar(128) not null,
    active_dedup_key varchar(128) generated always as (
        case when status in (
            'pending_dispatch', 'assigned', 'accepted', 'in_progress',
            'paused', 'pending_acceptance', 'returned'
        ) then dedup_key else null end
    ) virtual,
    paused_from_status varchar(32) null,
    pause_reason varchar(32) null,
    pause_note varchar(200) null,
    pause_started_at datetime(3) null,
    pause_ended_at datetime(3) null,
    cancel_reason varchar(500) null,
    created_at datetime(3) not null default current_timestamp(3),
    updated_at datetime(3) not null default current_timestamp(3) on update current_timestamp(3),
    primary key (id),
    unique key uk_work_order_order_no (order_no),
    unique key uk_work_order_active_dedup_key (active_dedup_key),
    constraint fk_work_order_equipment foreign key (equipment_id)
        references equipment (id) on delete restrict on update restrict,
    constraint fk_work_order_equipment_type foreign key (equipment_type)
        references equipment_type (code) on delete restrict on update restrict,
    constraint fk_work_order_fault_type foreign key (fault_type_code)
        references fault_type (code) on delete restrict on update restrict,
    constraint fk_work_order_reporter foreign key (reporter_id)
        references `user` (id) on delete restrict on update restrict,
    constraint fk_work_order_assigned_to foreign key (assigned_to)
        references `user` (id) on delete restrict on update restrict,
    constraint fk_work_order_assigned_by foreign key (assigned_by)
        references `user` (id) on delete restrict on update restrict,
    constraint fk_work_order_closed_by foreign key (closed_by)
        references `user` (id) on delete restrict on update restrict,
    constraint chk_work_order_sla_class check (sla_class in ('A', 'B', 'C')),
    constraint chk_work_order_source_type check (source_type in ('alarm', 'manual_report')),
    constraint chk_work_order_priority check (priority in ('urgent', 'high', 'medium', 'low')),
    constraint chk_work_order_status check (status in (
        'pending_dispatch', 'assigned', 'accepted', 'in_progress', 'paused',
        'pending_acceptance', 'returned', 'pending_close', 'completed', 'cancelled'
    )),
    constraint chk_work_order_is_downtime check (is_downtime in (0, 1)),
    constraint chk_work_order_sla_response check (response_sla_result in ('pending', 'met', 'breached')),
    constraint chk_work_order_sla_resolve check (resolve_sla_result in ('pending', 'met', 'breached')),
    constraint chk_work_order_paused_from check (paused_from_status is null or paused_from_status in ('accepted', 'in_progress')),
    constraint chk_work_order_pause_reason check (pause_reason is null or pause_reason = 'waiting_parts'),
    key idx_work_order_status (status),
    key idx_work_order_equipment (equipment_id),
    key idx_work_order_assigned_to (assigned_to),
    key idx_work_order_created_at (created_at),
    key idx_work_order_fault_type (fault_type_code),
    key idx_work_order_equipment_type (equipment_type)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

create table work_order_source_event (
    id bigint not null auto_increment,
    work_order_id bigint not null,
    equipment_event_id bigint not null,
    source_type varchar(20) not null,
    source_event_id char(36) not null,
    event_type varchar(16) not null,
    event_time datetime(3) not null,
    payload_hash char(64) not null,
    dedup_review_status varchar(24) not null default 'none',
    dedup_review_reason varchar(32) null,
    reviewed_by bigint null,
    reviewed_at datetime(3) null,
    review_comment varchar(500) null,
    created_at datetime(3) not null default current_timestamp(3),
    primary key (id),
    unique key uk_wo_source_event_event (equipment_event_id),
    unique key uk_wo_source_event_source (source_type, source_event_id),
    constraint fk_wo_source_event_work_order foreign key (work_order_id)
        references work_order (id) on delete restrict on update restrict,
    constraint fk_wo_source_event_equipment_event foreign key (equipment_event_id)
        references equipment_event (id) on delete restrict on update restrict,
    constraint fk_wo_source_event_reviewed_by foreign key (reviewed_by)
        references `user` (id) on delete restrict on update restrict,
    constraint chk_wo_source_event_source_type check (source_type in ('alarm', 'manual_report')),
    constraint chk_wo_source_event_type check (event_type in ('alarm', 'report')),
    constraint chk_wo_source_event_review_status check (dedup_review_status in (
        'none', 'pending', 'resolved_merged', 'resolved_separate'
    )),
    constraint chk_wo_source_event_review_reason check (
        dedup_review_reason is null or dedup_review_reason in ('over_300s', 'content_conflict')
    ),
    constraint chk_wo_source_event_payload_hash check (char_length(payload_hash) = 64),
    key idx_wo_source_event_work_order (work_order_id),
    key idx_wo_source_event_review_status (dedup_review_status),
    key idx_wo_source_event_reviewed_by (reviewed_by)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

create table work_order_status_history (
    id bigint not null auto_increment,
    work_order_id bigint not null,
    from_status varchar(32) null,
    to_status varchar(32) not null,
    operator_id bigint null,
    reason varchar(500) null,
    entered_at datetime(3) not null,
    left_at datetime(3) null,
    primary key (id),
    constraint fk_wo_status_history_work_order foreign key (work_order_id)
        references work_order (id) on delete restrict on update restrict,
    constraint fk_wo_status_history_operator foreign key (operator_id)
        references `user` (id) on delete restrict on update restrict,
    constraint chk_wo_status_history_from check (from_status is null or from_status in (
        'pending_dispatch', 'assigned', 'accepted', 'in_progress', 'paused',
        'pending_acceptance', 'returned', 'pending_close', 'completed', 'cancelled'
    )),
    constraint chk_wo_status_history_to check (to_status in (
        'pending_dispatch', 'assigned', 'accepted', 'in_progress', 'paused',
        'pending_acceptance', 'returned', 'pending_close', 'completed', 'cancelled'
    )),
    key idx_wo_status_history_work_order (work_order_id, entered_at),
    key idx_wo_status_history_open (work_order_id, left_at),
    key idx_wo_status_history_operator (operator_id)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

create table work_order_pause (
    id bigint not null auto_increment,
    work_order_id bigint not null,
    paused_from_status varchar(32) not null,
    reason varchar(32) not null,
    note varchar(200) null,
    started_at datetime(3) not null,
    ended_at datetime(3) null,
    duration_seconds bigint null,
    created_at datetime(3) not null default current_timestamp(3),
    primary key (id),
    constraint fk_wo_pause_work_order foreign key (work_order_id)
        references work_order (id) on delete restrict on update restrict,
    constraint chk_wo_pause_from check (paused_from_status in ('accepted', 'in_progress')),
    constraint chk_wo_pause_reason check (reason in ('waiting_parts')),
    constraint chk_wo_pause_duration check (duration_seconds is null or duration_seconds >= 0),
    key idx_wo_pause_work_order (work_order_id, started_at),
    key idx_wo_pause_open (work_order_id, ended_at)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

create table repair_cycle (
    id bigint not null auto_increment,
    work_order_id bigint not null,
    cycle_no int not null,
    started_at datetime(3) not null,
    ended_at datetime(3) null,
    pause_seconds bigint not null default 0,
    is_rework tinyint(1) not null default 0,
    created_at datetime(3) not null default current_timestamp(3),
    primary key (id),
    unique key uk_repair_cycle_work_order_cycle (work_order_id, cycle_no),
    constraint fk_repair_cycle_work_order foreign key (work_order_id)
        references work_order (id) on delete restrict on update restrict,
    constraint chk_repair_cycle_no check (cycle_no >= 1),
    constraint chk_repair_cycle_pause_seconds check (pause_seconds >= 0),
    constraint chk_repair_cycle_is_rework check (is_rework in (0, 1)),
    key idx_repair_cycle_work_order (work_order_id)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

create table repair_record (
    id bigint not null auto_increment,
    work_order_id bigint not null,
    repair_cycle_id bigint not null,
    cause text not null,
    measures text not null,
    test_result text not null,
    labor_hours decimal(6,2) not null,
    submitted_by bigint not null,
    submitted_at datetime(3) not null,
    created_at datetime(3) not null default current_timestamp(3),
    updated_at datetime(3) not null default current_timestamp(3) on update current_timestamp(3),
    primary key (id),
    unique key uk_repair_record_cycle (repair_cycle_id),
    constraint fk_repair_record_work_order foreign key (work_order_id)
        references work_order (id) on delete restrict on update restrict,
    constraint fk_repair_record_cycle foreign key (repair_cycle_id)
        references repair_cycle (id) on delete restrict on update restrict,
    constraint fk_repair_record_submitted_by foreign key (submitted_by)
        references `user` (id) on delete restrict on update restrict,
    constraint chk_repair_record_labor_hours check (labor_hours >= 0),
    key idx_repair_record_work_order (work_order_id),
    key idx_repair_record_submitted_by (submitted_by)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

create table acceptance_record (
    id bigint not null auto_increment,
    work_order_id bigint not null,
    repair_cycle_id bigint not null,
    result varchar(16) not null,
    comment text null,
    rework_reason text null,
    accepted_by bigint not null,
    accepted_at datetime(3) not null,
    created_at datetime(3) not null default current_timestamp(3),
    primary key (id),
    unique key uk_acceptance_record_cycle (repair_cycle_id),
    constraint fk_acceptance_record_work_order foreign key (work_order_id)
        references work_order (id) on delete restrict on update restrict,
    constraint fk_acceptance_record_cycle foreign key (repair_cycle_id)
        references repair_cycle (id) on delete restrict on update restrict,
    constraint fk_acceptance_record_accepted_by foreign key (accepted_by)
        references `user` (id) on delete restrict on update restrict,
    constraint chk_acceptance_record_result check (result in ('passed', 'rejected')),
    constraint chk_acceptance_record_rework_reason check (
        result <> 'rejected' or (rework_reason is not null and rework_reason <> '')
    ),
    key idx_acceptance_record_work_order (work_order_id),
    key idx_acceptance_record_accepted_by (accepted_by)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

create table work_order_no_seq (
    biz_date char(8) not null,
    last_seq int not null default 0,
    primary key (biz_date),
    constraint chk_work_order_no_seq_last_seq check (last_seq >= 0)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

create table safety_permit (
    id bigint not null auto_increment,
    work_order_id bigint not null,
    version int not null,
    risk_level varchar(16) not null,
    result varchar(24) not null,
    evaluated_at datetime(3) not null,
    created_by bigint null,
    created_at datetime(3) not null default current_timestamp(3),
    primary key (id),
    unique key uk_safety_permit_work_order_version (work_order_id, version),
    constraint fk_safety_permit_work_order foreign key (work_order_id)
        references work_order (id) on delete restrict on update restrict,
    constraint fk_safety_permit_created_by foreign key (created_by)
        references `user` (id) on delete restrict on update restrict,
    constraint chk_safety_permit_version check (version >= 1),
    constraint chk_safety_permit_risk_level check (risk_level in ('simplified', 'full')),
    constraint chk_safety_permit_result check (result in ('HOLD', 'APPROVAL_REQUIRED', 'RELEASE')),
    key idx_safety_permit_work_order (work_order_id),
    key idx_safety_permit_created_by (created_by)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

create table safety_permit_check (
    id bigint not null auto_increment,
    permit_id bigint not null,
    check_code varchar(32) not null,
    check_type varchar(16) not null,
    required tinyint(1) not null default 1,
    status varchar(16) not null,
    evidence text null,
    submitted_by bigint null,
    submitted_at datetime(3) null,
    reviewed_by bigint null,
    reviewed_at datetime(3) null,
    review_comment varchar(500) null,
    created_at datetime(3) not null default current_timestamp(3),
    updated_at datetime(3) not null default current_timestamp(3) on update current_timestamp(3),
    primary key (id),
    unique key uk_safety_permit_check_code (permit_id, check_code),
    constraint fk_safety_permit_check_permit foreign key (permit_id)
        references safety_permit (id) on delete restrict on update restrict,
    constraint fk_safety_permit_check_submitted_by foreign key (submitted_by)
        references `user` (id) on delete restrict on update restrict,
    constraint fk_safety_permit_check_reviewed_by foreign key (reviewed_by)
        references `user` (id) on delete restrict on update restrict,
    constraint chk_safety_permit_check_type check (check_type in ('blocking', 'approval')),
    constraint chk_safety_permit_check_required check (required in (0, 1)),
    constraint chk_safety_permit_check_status check (status in ('pending', 'satisfied', 'failed', 'approved', 'rejected')),
    key idx_safety_permit_check_permit (permit_id),
    key idx_safety_permit_check_submitted_by (submitted_by),
    key idx_safety_permit_check_reviewed_by (reviewed_by)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

create table spare_part (
    id bigint not null auto_increment,
    part_code varchar(32) not null,
    name varchar(128) not null,
    specification varchar(255) null,
    unit varchar(16) not null,
    warehouse varchar(64) null,
    on_hand_quantity decimal(12,2) not null default 0,
    reserved_quantity decimal(12,2) not null default 0,
    available_quantity decimal(12,2) generated always as (
        on_hand_quantity - reserved_quantity
    ) virtual,
    issued_quantity decimal(12,2) not null default 0,
    returned_quantity decimal(12,2) not null default 0,
    safety_stock decimal(12,2) not null default 0,
    currency varchar(3) null,
    unit_price decimal(14,2) null,
    created_at datetime(3) not null default current_timestamp(3),
    updated_at datetime(3) not null default current_timestamp(3) on update current_timestamp(3),
    primary key (id),
    unique key uk_spare_part_code (part_code),
    constraint chk_spare_part_on_hand check (on_hand_quantity >= 0),
    constraint chk_spare_part_reserved check (reserved_quantity >= 0),
    constraint chk_spare_part_available check (on_hand_quantity >= reserved_quantity),
    constraint chk_spare_part_issued check (issued_quantity >= 0),
    constraint chk_spare_part_returned check (returned_quantity >= 0),
    constraint chk_spare_part_safety_stock check (safety_stock >= 0),
    constraint chk_spare_part_returned_le_issued check (returned_quantity <= issued_quantity)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

create table spare_part_reservation (
    id bigint not null auto_increment,
    work_order_id bigint not null,
    part_id bigint not null,
    quantity decimal(12,2) not null,
    issued_quantity decimal(12,2) not null default 0,
    released_quantity decimal(12,2) not null default 0,
    returned_quantity decimal(12,2) not null default 0,
    status varchar(24) not null,
    created_by bigint not null,
    created_at datetime(3) not null default current_timestamp(3),
    updated_at datetime(3) not null default current_timestamp(3) on update current_timestamp(3),
    primary key (id),
    constraint fk_reservation_work_order foreign key (work_order_id)
        references work_order (id) on delete restrict on update restrict,
    constraint fk_reservation_part foreign key (part_id)
        references spare_part (id) on delete restrict on update restrict,
    constraint fk_reservation_created_by foreign key (created_by)
        references `user` (id) on delete restrict on update restrict,
    constraint chk_reservation_quantity check (quantity > 0),
    constraint chk_reservation_issued check (issued_quantity >= 0),
    constraint chk_reservation_released check (released_quantity >= 0),
    constraint chk_reservation_returned check (returned_quantity >= 0),
    constraint chk_reservation_issued_released check (issued_quantity + released_quantity <= quantity),
    constraint chk_reservation_returned_le_issued check (returned_quantity <= issued_quantity),
    constraint chk_reservation_status check (status in ('active', 'partially_issued', 'issued', 'released', 'returned')),
    key idx_reservation_work_order (work_order_id),
    key idx_reservation_work_order_status (work_order_id, status),
    key idx_reservation_part (part_id),
    key idx_reservation_created_by (created_by)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

create table stock_movement (
    id bigint not null auto_increment,
    part_id bigint not null,
    work_order_id bigint null,
    reservation_id bigint null,
    `type` varchar(16) not null,
    quantity decimal(12,2) not null,
    operator_id bigint not null,
    note varchar(255) null,
    created_at datetime(3) not null default current_timestamp(3),
    primary key (id),
    constraint fk_stock_movement_part foreign key (part_id)
        references spare_part (id) on delete restrict on update restrict,
    constraint fk_stock_movement_work_order foreign key (work_order_id)
        references work_order (id) on delete restrict on update restrict,
    constraint fk_stock_movement_reservation foreign key (reservation_id)
        references spare_part_reservation (id) on delete restrict on update restrict,
    constraint fk_stock_movement_operator foreign key (operator_id)
        references `user` (id) on delete restrict on update restrict,
    constraint chk_stock_movement_type check (`type` in ('receive', 'issue', 'return')),
    constraint chk_stock_movement_quantity check (quantity > 0),
    key idx_stock_movement_work_order (work_order_id, `type`, created_at),
    key idx_stock_movement_reservation (reservation_id),
    key idx_stock_movement_part (part_id),
    key idx_stock_movement_operator (operator_id)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

create table downtime (
    id bigint not null auto_increment,
    equipment_id bigint not null,
    started_at datetime(3) not null,
    ended_at datetime(3) null,
    reason varchar(255) null,
    source varchar(20) not null,
    status varchar(16) not null default 'active',
    created_at datetime(3) not null default current_timestamp(3),
    active_equipment_id bigint generated always as (
        case when status = 'active' then equipment_id else null end
    ) virtual,
    primary key (id),
    unique key uk_downtime_active_equipment (active_equipment_id),
    constraint fk_downtime_equipment foreign key (equipment_id)
        references equipment (id) on delete restrict on update restrict,
    constraint chk_downtime_source check (source in ('alarm', 'manual_report')),
    constraint chk_downtime_status check (status in ('active', 'ended')),
    key idx_downtime_equipment (equipment_id),
    key idx_downtime_equipment_started (equipment_id, started_at)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

create table downtime_work_order (
    id bigint not null auto_increment,
    downtime_id bigint not null,
    work_order_id bigint not null,
    relation_type varchar(16) not null,
    created_at datetime(3) not null default current_timestamp(3),
    active_primary_downtime_id bigint generated always as (
        case when relation_type = 'primary' then downtime_id else null end
    ) virtual,
    primary key (id),
    unique key uk_downtime_work_order (downtime_id, work_order_id),
    unique key uk_downtime_work_order_primary (active_primary_downtime_id),
    constraint fk_downtime_work_order_downtime foreign key (downtime_id)
        references downtime (id) on delete restrict on update restrict,
    constraint fk_downtime_work_order_work_order foreign key (work_order_id)
        references work_order (id) on delete restrict on update restrict,
    constraint chk_downtime_work_order_relation check (relation_type in ('primary', 'linked')),
    key idx_downtime_work_order_work_order (work_order_id)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

create table idempotency_record (
    id bigint not null auto_increment,
    actor_id bigint not null,
    endpoint varchar(255) not null,
    idempotency_key varchar(64) not null,
    request_hash char(64) not null,
    state varchar(16) not null default 'processing',
    owner_token varchar(64) not null,
    lease_expires_at datetime(3) not null,
    response_status int null,
    response_body json null,
    resource_id bigint null,
    created_at datetime(3) not null default current_timestamp(3),
    completed_at datetime(3) null,
    expires_at datetime(3) not null,
    primary key (id),
    unique key uk_idempotency_scope (actor_id, endpoint, idempotency_key),
    constraint fk_idempotency_actor foreign key (actor_id)
        references `user` (id) on delete restrict on update restrict,
    constraint chk_idempotency_state check (state in ('processing', 'completed')),
    constraint chk_idempotency_request_hash check (char_length(request_hash) = 64),
    constraint chk_idempotency_response_status check (response_status is null or response_status between 100 and 599),
    key idx_idempotency_expires_at (expires_at),
    key idx_idempotency_processing (state, lease_expires_at)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;

create table audit_log (
    id bigint not null auto_increment,
    actor_id bigint null,
    actor_role varchar(16) null,
    action varchar(64) not null,
    object_type varchar(64) not null,
    object_id bigint null,
    `before` json null,
    `after` json null,
    trace_id varchar(64) null,
    ip varchar(45) null,
    created_at datetime(3) not null default current_timestamp(3),
    primary key (id),
    constraint fk_audit_log_actor foreign key (actor_id)
        references `user` (id) on delete restrict on update restrict,
    key idx_audit_log_object (object_type, object_id, created_at),
    key idx_audit_log_actor (actor_id, created_at),
    key idx_audit_log_action (action, created_at)
) engine=innodb default charset=utf8mb4 collate=utf8mb4_0900_ai_ci;
