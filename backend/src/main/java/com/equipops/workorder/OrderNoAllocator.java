package com.equipops.workorder;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

import org.springframework.stereotype.Component;

/**
 * Allocates WO-yyyyMMdd-NNNN order numbers. The sequence row is locked and
 * incremented inside the caller's creation transaction (never REQUIRES_NEW).
 */
@Component
public class OrderNoAllocator {

    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DATE_PART = DateTimeFormatter.ofPattern("yyyyMMdd", Locale.ROOT);

    private final WorkOrderRepository workOrderRepository;

    public OrderNoAllocator(WorkOrderRepository workOrderRepository) {
        this.workOrderRepository = workOrderRepository;
    }

    public String next(Instant now) {
        LocalDate businessDate = now.atZone(BUSINESS_ZONE).toLocalDate();
        String bizDate = DATE_PART.format(businessDate);
        int sequence = workOrderRepository.nextOrderNoSequence(bizDate);
        return "WO-" + bizDate + "-" + String.format(Locale.ROOT, "%04d", sequence);
    }
}
