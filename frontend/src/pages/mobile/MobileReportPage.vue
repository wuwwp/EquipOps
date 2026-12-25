<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { createManualWorkOrder, listAllEquipment } from '@/api/endpoints'
import { normalizeApiError } from '@/api/client'
import type { CreateWorkOrderRequest, Equipment, IntakeResult } from '@/api/types'
import StatusPill from '@/components/StatusPill.vue'
import { useIdempotentAction } from '@/composables/useIdempotentAction'
import { useAuthStore } from '@/stores/auth'
import { useDictionaryStore } from '@/stores/dictionary'
import { formatDateTime, localInputValue, toOffsetIsoString } from '@/utils/format'
import {
  EQUIPMENT_STATUS_LABELS,
  EQUIPMENT_STATUS_TONES,
} from '@/utils/labels'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const dictionary = useDictionaryStore()
const action = useIdempotentAction()

const equipmentOptions = ref<Equipment[]>([])
const loadingOptions = ref(false)
const errorMessage = ref('')
const formError = ref('')

// 与后端 IntakeService.requireEquipmentScope 一致：操作工仅可为本车间设备报修
const visibleEquipmentOptions = computed(() => {
  if (auth.role !== 'operator') return equipmentOptions.value
  const workshop = auth.user?.workshop
  if (!workshop) return []
  return equipmentOptions.value.filter((item) => item.workshop === workshop)
})

const form = reactive<{
  equipment_id: number | undefined
  fault_type_code: string
  description: string
  is_downtime: boolean
  occurredLocal: string
}>({
  equipment_id: undefined,
  fault_type_code: '',
  description: '',
  is_downtime: false,
  occurredLocal: localInputValue(),
})

const selectedEquipment = computed(
  () => visibleEquipmentOptions.value.find((item) => item.id === form.equipment_id) ?? null,
)

watch(form, () => action.resetKey(), { deep: true })

async function loadOptions(): Promise<void> {
  loadingOptions.value = true
  errorMessage.value = ''
  try {
    const [equipment] = await Promise.all([listAllEquipment(), dictionary.loadFaultTypes()])
    equipmentOptions.value = equipment
    const preset = Number(route.query.equipment_id)
    if (Number.isInteger(preset) && preset > 0 && visibleEquipmentOptions.value.some((item) => item.id === preset)) {
      form.equipment_id = preset
    }
  } catch (error) {
    errorMessage.value = normalizeApiError(error).message
  } finally {
    loadingOptions.value = false
  }
}

function normalizeLocalInput(value: string): string {
  return value.length === 16 ? `${value}:00` : value
}

function validateOccurredAt(occurredAt: string): boolean {
  const time = new Date(occurredAt).getTime()
  if (Number.isNaN(time)) return false
  const now = Date.now()
  return time >= now - 24 * 60 * 60 * 1000 && time <= now + 5 * 60 * 1000
}

function buildPayload(): CreateWorkOrderRequest | null {
  if (!form.equipment_id) {
    formError.value = '请选择报修设备'
    return null
  }
  if (!form.fault_type_code) {
    formError.value = '请选择故障类型'
    return null
  }
  const description = form.description.trim()
  if (!description) {
    formError.value = '请填写故障描述'
    return null
  }
  if (description.length > 500) {
    formError.value = '故障描述不能超过 500 字'
    return null
  }
  if (!form.occurredLocal) {
    formError.value = '请选择发生时间'
    return null
  }
  const occurredAt = toOffsetIsoString(normalizeLocalInput(form.occurredLocal))
  if (!occurredAt || !validateOccurredAt(occurredAt)) {
    formError.value = '发生时间必须在当前时间前 24 小时到后 5 分钟内'
    return null
  }
  return {
    equipment_id: form.equipment_id,
    fault_type_code: form.fault_type_code,
    description,
    is_downtime: form.is_downtime,
    occurred_at: occurredAt,
  }
}

function intakeMessage(result: IntakeResult): string {
  if (result.merged) return `已并入现有工单 ${result.order_no}`
  if (result.duplicate) return `已存在开放工单 ${result.order_no}`
  if (result.dedup_review_status === 'pending') return `工单 ${result.order_no} 已创建，疑似重复待主管复核`
  return `报修成功：工单 ${result.order_no}`
}

async function submit(): Promise<void> {
  if (action.pending.value) return
  formError.value = ''
  const payload = buildPayload()
  if (!payload) return
  try {
    const result = await action.run((key) => createManualWorkOrder(payload, { idempotencyKey: key }))
    ElMessage.success(intakeMessage(result))
    router.replace({ name: 'mobile-work-order-detail', params: { id: result.work_order_id } })
  } catch (error) {
    const apiError = normalizeApiError(error)
    formError.value = apiError.traceId
      ? `${apiError.message}（追踪号 ${apiError.traceId}）`
      : apiError.message
  }
}

onMounted(loadOptions)
</script>

<template>
  <div class="mobile-page has-dock">
    <div v-if="errorMessage" class="mobile-error" role="alert">
      {{ errorMessage }}
      <el-button text type="primary" @click="loadOptions">重试</el-button>
    </div>

    <section class="mobile-card mobile-card-pad">
      <div class="mobile-field">
        <label for="report-equipment">报修设备</label>
        <el-select
          id="report-equipment"
          v-model="form.equipment_id"
          size="large"
          placeholder="选择车间设备"
          filterable
          :loading="loadingOptions"
        >
          <el-option
            v-for="item in visibleEquipmentOptions"
            :key="item.id"
            :label="`${item.asset_code} · ${item.name}`"
            :value="item.id"
          />
        </el-select>
      </div>

      <div v-if="selectedEquipment" class="equipment-preview">
        <div class="preview-top">
          <div>
            <strong>{{ selectedEquipment.name }}</strong>
            <div class="mono-num preview-code">{{ selectedEquipment.asset_code }}</div>
          </div>
          <StatusPill
            :label="EQUIPMENT_STATUS_LABELS[selectedEquipment.status]"
            :tone="EQUIPMENT_STATUS_TONES[selectedEquipment.status]"
          />
        </div>
        <div class="preview-meta">
          {{ selectedEquipment.equipment_type }} · {{ selectedEquipment.workshop }}
          <template v-if="selectedEquipment.location"> · {{ selectedEquipment.location }}</template>
        </div>
      </div>
      <p v-if="!loadingOptions && visibleEquipmentOptions.length === 0" class="mobile-hint">
        当前数据范围内没有可选择设备，请联系维修主管确认设备档案。
      </p>
    </section>

    <section class="mobile-card mobile-card-pad">
      <div class="mobile-field">
        <label for="report-fault">故障类型</label>
        <el-select
          id="report-fault"
          v-model="form.fault_type_code"
          size="large"
          placeholder="选择标准故障类型"
          filterable
        >
          <el-option
            v-for="item in dictionary.faultTypes"
            :key="item.code"
            :label="item.name"
            :value="item.code"
          />
        </el-select>
      </div>

      <div class="mobile-field">
        <label for="report-desc">故障描述</label>
        <el-input
          id="report-desc"
          v-model="form.description"
          type="textarea"
          :rows="4"
          maxlength="500"
          show-word-limit
          placeholder="描述现场现象、异响、报警显示等情况"
        />
      </div>

      <div class="mobile-field">
        <label for="report-time">发生时间</label>
        <el-date-picker
          id="report-time"
          v-model="form.occurredLocal"
          type="datetime"
          value-format="YYYY-MM-DDTHH:mm"
          placeholder="选择发生时间"
          size="large"
        />
        <span class="mobile-hint">
          允许范围为当前时间前 24 小时到后 5 分钟；默认填入打开页面的时间。
        </span>
      </div>

      <div class="downtime-row">
        <div>
          <div class="mobile-field-label">是否造成停机</div>
          <div class="mobile-hint">停机将影响设备可用状态和后续处置优先级。</div>
        </div>
        <el-switch v-model="form.is_downtime" size="large" active-text="停机" inactive-text="未停机" inline-prompt />
      </div>
    </section>

    <div v-if="formError" class="mobile-error" role="alert">{{ formError }}</div>

    <div class="mobile-dock">
      <el-button size="large" :disabled="action.pending.value" @click="router.back()">返回</el-button>
      <el-button size="large" type="primary" :loading="action.pending.value" @click="submit">
        提交报修
      </el-button>
    </div>
  </div>
</template>

<style scoped>
.equipment-preview {
  margin-top: 12px;
  padding: 11px 12px;
  border: 1px solid var(--eq-line);
  border-left: 3px solid var(--eq-primary);
  border-radius: 4px;
  background: #f8faf9;
}

.preview-top {
  display: flex;
  justify-content: space-between;
  gap: 10px;
  align-items: flex-start;
}

.preview-top strong {
  font-size: 14px;
}

.preview-code {
  margin-top: 2px;
  color: var(--eq-primary);
  font-size: 11px;
  font-weight: 700;
}

.preview-meta {
  margin-top: 6px;
  color: var(--eq-muted);
  font-size: 12px;
}

.downtime-row {
  display: flex;
  justify-content: space-between;
  gap: 14px;
  align-items: center;
  padding-top: 12px;
  border-top: 1px dashed var(--eq-line);
}

.downtime-row > div {
  min-width: 0;
}
</style>