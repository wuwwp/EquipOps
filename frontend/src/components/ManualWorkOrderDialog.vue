<script setup lang="ts">
import { reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { createManualWorkOrder, listAllEquipment } from '@/api/endpoints'
import { normalizeApiError } from '@/api/client'
import type {
  CreateWorkOrderRequest,
  Equipment,
  IntakeResult,
  WorkOrderPriority,
} from '@/api/types'
import { useIdempotentAction } from '@/composables/useIdempotentAction'
import { toOffsetIsoString } from '@/utils/format'
import { PRIORITY_LABELS } from '@/utils/labels'
import { useDictionaryStore } from '@/stores/dictionary'

const props = defineProps<{ modelValue: boolean }>()
const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  created: [result: IntakeResult]
}>()

const dictionary = useDictionaryStore()
const action = useIdempotentAction()

const equipmentOptions = ref<Equipment[]>([])
const optionsError = ref('')
const formError = ref('')
const loadingOptions = ref(false)

const form = reactive<{
  equipment_id: number | undefined
  fault_type_code: string
  description: string
  is_downtime: boolean
  occurredLocal: string
  priority: WorkOrderPriority | ''
  title: string
}>({
  equipment_id: undefined,
  fault_type_code: '',
  description: '',
  is_downtime: false,
  occurredLocal: '',
  priority: '',
  title: '',
})

watch(
  () => props.modelValue,
  (open) => {
    if (!open) return
    formError.value = ''
    optionsError.value = ''
    action.resetKey()
    void ensureOptions()
  },
)

watch(form, () => action.resetKey(), { deep: true })

async function ensureOptions(): Promise<void> {
  if (equipmentOptions.value.length > 0) return
  loadingOptions.value = true
  try {
    const [equipment] = await Promise.all([listAllEquipment(), dictionary.loadFaultTypes()])
    equipmentOptions.value = equipment
  } catch (error) {
    optionsError.value = normalizeApiError(error).message
  } finally {
    loadingOptions.value = false
  }
}

function close(): void {
  emit('update:modelValue', false)
}

function buildPayload(): CreateWorkOrderRequest | null {
  const description = form.description.trim()
  if (!form.equipment_id) {
    formError.value = '请选择设备'
    return null
  }
  if (!form.fault_type_code) {
    formError.value = '请选择故障类型'
    return null
  }
  if (!description) {
    formError.value = '请填写故障描述'
    return null
  }
  if (description.length > 500) {
    formError.value = '故障描述不能超过 500 字'
    return null
  }
  const payload: CreateWorkOrderRequest = {
    equipment_id: form.equipment_id,
    fault_type_code: form.fault_type_code,
    description,
    is_downtime: form.is_downtime,
  }
  if (form.occurredLocal) {
    const occurredAt = toOffsetIsoString(form.occurredLocal)
    if (!occurredAt) {
      formError.value = '发生时间格式无效'
      return null
    }
    payload.occurred_at = occurredAt
  }
  if (form.priority) payload.priority = form.priority
  const title = form.title.trim()
  if (title) payload.title = title
  return payload
}

function handleIntakeMessage(result: IntakeResult): string {
  if (result.merged) return `已并入现有工单 ${result.order_no}`
  if (result.dedup_review_status === 'pending') return `已创建工单 ${result.order_no}，同时进入疑似重复复核队列`
  if (result.duplicate) return `已存在开放工单 ${result.order_no}`
  return `工单 ${result.order_no} 已创建`
}

async function submit(): Promise<void> {
  if (action.pending.value) return
  formError.value = ''
  const payload = buildPayload()
  if (!payload) return
  try {
    const result = await action.run((key) => createManualWorkOrder(payload, { idempotencyKey: key }))
    ElMessage.success(handleIntakeMessage(result))
    emit('update:modelValue', false)
    emit('created', result)
    form.equipment_id = undefined
    form.fault_type_code = ''
    form.description = ''
    form.is_downtime = false
    form.occurredLocal = ''
    form.priority = ''
    form.title = ''
  } catch (error) {
    const apiError = normalizeApiError(error)
    formError.value = apiError.traceId
      ? `${apiError.message}（追踪号 ${apiError.traceId}）`
      : apiError.message
  }
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    title="新建报修工单"
    width="580px"
    :close-on-click-modal="!action.pending.value"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <div v-if="optionsError" class="error-banner" role="alert">
      {{ optionsError }}
      <el-button text type="primary" @click="ensureOptions">重试</el-button>
    </div>

    <form class="report-form" @submit.prevent="submit">
      <div class="form-row">
        <label>设备</label>
        <el-select
          v-model="form.equipment_id"
          placeholder="选择报修设备"
          filterable
          :loading="loadingOptions"
          style="width: 100%"
        >
          <el-option
            v-for="item in equipmentOptions"
            :key="item.id"
            :label="`${item.asset_code} · ${item.name}（${item.workshop}）`"
            :value="item.id"
          />
        </el-select>
      </div>

      <div class="form-row">
        <label>故障类型</label>
        <el-select
          v-model="form.fault_type_code"
          placeholder="选择标准故障类型"
          filterable
          style="width: 100%"
        >
          <el-option
            v-for="item in dictionary.faultTypes"
            :key="item.code"
            :label="`${item.name}（${item.code}）`"
            :value="item.code"
          />
        </el-select>
      </div>

      <div class="form-row">
        <label>故障描述</label>
        <el-input
          v-model="form.description"
          type="textarea"
          :rows="3"
          maxlength="500"
          show-word-limit
          placeholder="描述现场现象、异常声音、报警显示等信息"
        />
      </div>

      <div class="form-grid">
        <div class="form-row">
          <label>发生时间（可选）</label>
          <el-date-picker
            v-model="form.occurredLocal"
            type="datetime"
            value-format="YYYY-MM-DDTHH:mm:ss"
            placeholder="默认当前时间"
            style="width: 100%"
          />
        </div>
        <div class="form-row">
          <label>优先级（可选）</label>
          <el-select v-model="form.priority" clearable placeholder="按故障类型默认" style="width: 100%">
            <el-option
              v-for="(label, value) in PRIORITY_LABELS"
              :key="value"
              :label="label"
              :value="value"
            />
          </el-select>
        </div>
      </div>

      <div class="form-grid">
        <div class="form-row">
          <label>工单标题（可选）</label>
          <el-input v-model="form.title" maxlength="100" placeholder="简要标题" />
        </div>
        <div class="form-row switch-row">
          <label>是否造成停机</label>
          <el-switch v-model="form.is_downtime" active-text="停机" inactive-text="未停机" />
        </div>
      </div>

      <div v-if="formError" class="error-banner" role="alert">{{ formError }}</div>
    </form>

    <template #footer>
      <el-button :disabled="action.pending.value" @click="close">取消</el-button>
      <el-button type="primary" :loading="action.pending.value" @click="submit">提交报修</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.report-form {
  display: grid;
  gap: 12px;
}

.form-row {
  display: grid;
  gap: 5px;
}

.form-row label {
  color: var(--eq-ink-soft);
  font-size: 12px;
  font-weight: 600;
}

.form-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
}

.switch-row {
  align-content: start;
}

@media (max-width: 520px) {
  .form-grid {
    grid-template-columns: 1fr;
  }
}
</style>