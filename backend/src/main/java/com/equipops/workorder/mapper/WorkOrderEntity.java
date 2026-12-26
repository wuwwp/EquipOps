package com.equipops.workorder.mapper;

import java.time.LocalDateTime;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

@TableName("work_order")
public class WorkOrderEntity {

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField("order_no")
    private String orderNo;

    @TableField("equipment_id")
    private Long equipmentId;

    @TableField("equipment_type")
    private String equipmentType;

    @TableField("sla_class")
    private String slaClass;

    @TableField("source_type")
    private String sourceType;

    @TableField("fault_type_code")
    private String faultTypeCode;

    @TableField("source_fault_code")
    private String sourceFaultCode;

    @TableField("priority")
    private String priority;

    @TableField("status")
    private String status;

    @TableField("title")
    private String title;

    @TableField("description")
    private String description;

    @TableField("is_downtime")
    private Boolean downtime;

    @TableField("reporter_id")
    private Long reporterId;

    @TableField("dedup_key")
    private String dedupKey;

    @TableField("due_response_at")
    private LocalDateTime dueResponseAt;

    @TableField("due_resolve_at")
    private LocalDateTime dueResolveAt;

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableField("updated_at")
    private LocalDateTime updatedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getOrderNo() {
        return orderNo;
    }

    public void setOrderNo(String orderNo) {
        this.orderNo = orderNo;
    }

    public Long getEquipmentId() {
        return equipmentId;
    }

    public void setEquipmentId(Long equipmentId) {
        this.equipmentId = equipmentId;
    }

    public String getEquipmentType() {
        return equipmentType;
    }

    public void setEquipmentType(String equipmentType) {
        this.equipmentType = equipmentType;
    }

    public String getSlaClass() {
        return slaClass;
    }

    public void setSlaClass(String slaClass) {
        this.slaClass = slaClass;
    }

    public String getSourceType() {
        return sourceType;
    }

    public void setSourceType(String sourceType) {
        this.sourceType = sourceType;
    }

    public String getFaultTypeCode() {
        return faultTypeCode;
    }

    public void setFaultTypeCode(String faultTypeCode) {
        this.faultTypeCode = faultTypeCode;
    }

    public String getSourceFaultCode() {
        return sourceFaultCode;
    }

    public void setSourceFaultCode(String sourceFaultCode) {
        this.sourceFaultCode = sourceFaultCode;
    }

    public String getPriority() {
        return priority;
    }

    public void setPriority(String priority) {
        this.priority = priority;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public Boolean getDowntime() {
        return downtime;
    }

    public void setDowntime(Boolean downtime) {
        this.downtime = downtime;
    }

    public Long getReporterId() {
        return reporterId;
    }

    public void setReporterId(Long reporterId) {
        this.reporterId = reporterId;
    }

    public String getDedupKey() {
        return dedupKey;
    }

    public void setDedupKey(String dedupKey) {
        this.dedupKey = dedupKey;
    }

    public LocalDateTime getDueResponseAt() {
        return dueResponseAt;
    }

    public void setDueResponseAt(LocalDateTime dueResponseAt) {
        this.dueResponseAt = dueResponseAt;
    }

    public LocalDateTime getDueResolveAt() {
        return dueResolveAt;
    }

    public void setDueResolveAt(LocalDateTime dueResolveAt) {
        this.dueResolveAt = dueResolveAt;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}