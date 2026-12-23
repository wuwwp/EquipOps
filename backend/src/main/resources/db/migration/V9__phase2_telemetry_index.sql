-- Phase 2 industrial telemetry: fast latest/history queries for equipment_event.

create index idx_equipment_event_telemetry_latest
    on equipment_event (equipment_id, source_type, event_type, occurred_at, id);