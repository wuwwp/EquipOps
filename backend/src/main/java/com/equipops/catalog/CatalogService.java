package com.equipops.catalog;

import java.util.List;

import org.springframework.stereotype.Service;

import com.equipops.catalog.CatalogRepository.ActiveDowntimeRecord;
import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.catalog.CatalogRepository.FaultTypeRecord;
import com.equipops.catalog.CatalogRepository.OpenWorkOrderRecord;
import com.equipops.shared.security.WorkOrderAccessPolicy;
import com.equipops.shared.security.WorkOrderScope;
import com.equipops.shared.web.ApiException;

@Service
public class CatalogService {

    private static final int MAX_PAGE_SIZE = 100;

    private final CatalogRepository catalogRepository;

    public CatalogService(CatalogRepository catalogRepository) {
        this.catalogRepository = catalogRepository;
    }

    public ScanResult scan(String token, String role, long actorId, String actorWorkshop) {
        if (token == null || token.isBlank()) {
            throw ApiException.notFound("设备不存在或二维码无效");
        }
        EquipmentRecord equipment = catalogRepository.findEquipmentByActiveQrToken(token)
                .orElseThrow(() -> ApiException.notFound("设备不存在或二维码无效"));
        ActiveDowntimeRecord activeDowntime = catalogRepository.findActiveDowntime(equipment.id()).orElse(null);
        WorkOrderScope scope = WorkOrderAccessPolicy.scopeFor(role, actorId, actorWorkshop);
        List<OpenWorkOrderRecord> openWorkOrders = catalogRepository.findOpenWorkOrders(equipment.id())
                .stream()
                .filter(order -> WorkOrderAccessPolicy.canView(
                        scope, equipment.workshop(),
                        order.reporterId(), order.assignedTo(), order.sparePartLinked()))
                .toList();
        return new ScanResult(equipment, activeDowntime, openWorkOrders);
    }

    public EquipmentPage listEquipment(int page, int size) {
        if (page < 1 || size < 1 || size > MAX_PAGE_SIZE) {
            throw ApiException.badRequest("分页参数不合法");
        }
        List<EquipmentRecord> items = catalogRepository.findEquipment(page, size);
        long total = catalogRepository.countEquipment();
        return new EquipmentPage(items, page, size, total);
    }

    public EquipmentRecord getEquipment(long id) {
        if (id < 1) {
            throw ApiException.badRequest("设备 ID 不合法");
        }
        return catalogRepository.findEquipmentById(id)
                .orElseThrow(() -> ApiException.notFound("设备不存在"));
    }

    public List<FaultTypeRecord> listFaultTypes() {
        return catalogRepository.findActiveFaultTypes();
    }

    public record ScanResult(EquipmentRecord equipment,
                             ActiveDowntimeRecord activeDowntime,
                             List<OpenWorkOrderRecord> openWorkOrders) {
    }

    public record EquipmentPage(List<EquipmentRecord> items, int page, int size, long total) {
    }
}
