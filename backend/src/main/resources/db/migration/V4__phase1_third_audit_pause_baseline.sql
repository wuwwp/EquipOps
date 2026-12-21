-- Phase 1 third-audit fix (MySQL 8.4):
-- Rebuild historical work_order_pause.issue_baseline_movement_id from reliable
-- audit evidence instead of wall-clock timestamps (V3's timestamp backfill can
-- be wrong under lock waits or same-millisecond pause/issue ordering).
--
-- Reliable evidence for a pause row p:
--   1) exactly one audit_log row with action='work_order.paused',
--      object_type='work_order', object_id=p.work_order_id and after.pause_id=p.id;
--   2) every stock_movement(type='issue') of the same work order has exactly one
--      audit_log row with action='spare_part.issued', object_type='work_order',
--      object_id=work_order_id and after.movement_id=movement.id.
-- The baseline is the largest issue movement id whose audit_log.id precedes the
-- pause's audit_log.id.
--
-- Audit IDs are validated strictly before matching: the JSON value must be a
-- JSON integer (json_type = 'INTEGER', so JSON null, strings such as
-- "1001abc", floats and booleans are rejected) inside the positive signed
-- BIGINT range [1, 9223372036854775807]. Invalid evidence never participates
-- in matching and never triggers a strict-mode conversion error; it simply
-- makes the evidence unreliable and sends the pause to the conservative
-- fallback below.
--
-- Conservative fallback (documented in docs/contracts/phase1-decisions.md §8):
-- when either condition is not met, the pause is not reliably reconstructable
-- and receives the work order's current maximum issue movement id (or 0 when
-- none exists). For an open pause this blocks /continue-repair until a new
-- issue movement with a larger id occurs, so it is never silently released.

update work_order_pause p
set p.issue_baseline_movement_id = case
        when (
            select count(*)
            from audit_log pa
            where pa.action = 'work_order.paused'
              and pa.object_type = 'work_order'
              and pa.object_id = p.work_order_id
              and (
                  case
                      when json_type(json_extract(pa.`after`, '$.pause_id')) = 'INTEGER' then
                          case
                              when cast(json_unquote(json_extract(pa.`after`, '$.pause_id'))
                                        as decimal(20,0)) between 1 and 9223372036854775807
                              then cast(json_unquote(json_extract(pa.`after`, '$.pause_id')) as unsigned)
                              else null
                          end
                      else null
                  end
              ) = p.id
        ) = 1
        and not exists (
            select 1
            from stock_movement m
            where m.`type` = 'issue'
              and m.work_order_id = p.work_order_id
              and (
                  select count(*)
                  from audit_log ia
                  where ia.action = 'spare_part.issued'
                    and ia.object_type = 'work_order'
                    and ia.object_id = m.work_order_id
                    and (
                        case
                            when json_type(json_extract(ia.`after`, '$.movement_id')) = 'INTEGER' then
                                case
                                    when cast(json_unquote(json_extract(ia.`after`, '$.movement_id'))
                                              as decimal(20,0)) between 1 and 9223372036854775807
                                    then cast(json_unquote(json_extract(ia.`after`, '$.movement_id')) as unsigned)
                                    else null
                                end
                            else null
                        end
                    ) = m.id
              ) <> 1
        )
        then coalesce((
            select max(m.id)
            from stock_movement m
            join audit_log ia
              on ia.action = 'spare_part.issued'
             and ia.object_type = 'work_order'
             and ia.object_id = m.work_order_id
             and (
                 case
                     when json_type(json_extract(ia.`after`, '$.movement_id')) = 'INTEGER' then
                         case
                             when cast(json_unquote(json_extract(ia.`after`, '$.movement_id'))
                                       as decimal(20,0)) between 1 and 9223372036854775807
                             then cast(json_unquote(json_extract(ia.`after`, '$.movement_id')) as unsigned)
                             else null
                         end
                     else null
                 end
             ) = m.id
            where m.`type` = 'issue'
              and m.work_order_id = p.work_order_id
              and ia.id < (
                  select max(pa.id)
                  from audit_log pa
                  where pa.action = 'work_order.paused'
                    and pa.object_type = 'work_order'
                    and pa.object_id = p.work_order_id
                    and (
                        case
                            when json_type(json_extract(pa.`after`, '$.pause_id')) = 'INTEGER' then
                                case
                                    when cast(json_unquote(json_extract(pa.`after`, '$.pause_id'))
                                              as decimal(20,0)) between 1 and 9223372036854775807
                                    then cast(json_unquote(json_extract(pa.`after`, '$.pause_id')) as unsigned)
                                    else null
                                end
                            else null
                        end
                    ) = p.id
              )
        ), 0)
        else coalesce((
            select max(m.id)
            from stock_movement m
            where m.`type` = 'issue'
              and m.work_order_id = p.work_order_id
        ), 0)
    end;
