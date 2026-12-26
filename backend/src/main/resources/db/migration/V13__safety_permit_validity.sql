alter table safety_permit
    add column valid_from datetime(3) null after created_at,
    add column valid_until datetime(3) null after valid_from,
    add constraint chk_safety_permit_validity
        check ((valid_from is null and valid_until is null)
            or (valid_from is not null and valid_until is not null and valid_until > valid_from));