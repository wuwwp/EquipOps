<script setup lang="ts">
import { reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { triggerSimulatedAlarm } from '@/api/endpoints'
import { normalizeApiError } from '@/api/client'
import type {
  IntakeResult,
  SimulatedAlarmRequest,
  WorkOrderPriority,
} from '@/api/types'
import { useIdempotentAction } from '@/composables/useIdempotentAction'
import { localInputValue, toOffsetIsoString } from '@/utils/format'
import { PRIORITY_LABELS } from '@/utils/labels'
import { useDictionaryStore } from '@/stores/dictionary'

const props = defineProps<{
  modelValue: boolean
  equipmentId: number
  equipmentLabel: string
}>()

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  created: [result: IntakeResult]
}>()

const dictionary = useDictionaryStore()
const action = useIdempotentAction()

const formError = ref('')
const optionsError = ref('')

const form = reactive<{
  occurredLocal: string
  alarm_code: string
  fault_type_code: string
  raw_fault_text: string
  temperature_c: string
  vibration_mm_s: string
  current_a: string
  is_downtime: boolean
  priority: WorkOrderPriority | ''
  title: string
}>({
  occurredLocal: '',
  alarm_code: '',
  fault_type_code: '',
  raw_fault_text: '',
  temperature_c: '',
  vibration_mm_s: '',
  current_a: '',
  is_downtime: false,
  priority: '',
  title: '',
})

function resetForm(): void {
  formError.value = ''
  optionsError.value = ''
  form.occurredLocal = localInputValue()
  form.alarm_code = ''
  form.fault_type_code = ''
  form.raw_fault_text = ''
  form.temperature_c = ''
  form.vibration_mm_s = ''
  form.current_a = ''
  form.is_downtime = false
  form.priority = ''
  form.title = ''
  action.resetKey()
}

watch(
  () => props.modelValue,
  (open) => {
    if (!open) return
    resetForm()
    dictionary.loadFaultTypes().catch((error: unknown) => {
      optionsError.value = normalizeApiError(error).message
    })
  },
)

watch(form, () => action.resetKey(), { deep: true })

function validDecimal(value: string): boolean {
  return /^-?\d+(\.\d+)?$/.test(value.trim())
}

function buildPayload(): SimulatedAlarmRequest | null {
  if (!form.occurredLocal) {
    formError.value = '请选择告警发生时间'
    return null
  }
  const occurredAt = toOffsetIsoString(form.occurredLocal)
  if (!occurredAt) {
    formError.value = '告警发生时间格式无效'
    return null
  }
  const alarmCode = form.alarm_code.trim()
  const rawText = form.raw_fault_text.trim()
  if (!form.fault_type_code && !alarmCode && !rawText) {
    formError.value = '请至少填写故障类型、告警编码或原始故障文本之一'
    return null
  }
  if (rawText.length > 500) {
    formError.value = '原始故障文本不能超过 500 字'
    return null
  }
  const payload: SimulatedAlarmRequest = {
    occurred_at: occurredAt,
    is_downtime: form.is_downtime,
  }
  if (alarmCode) payload.alarm_code = alarmCode
  if (form.fault_type_code) payload.fault_type_code = form.fault_type_code
  if (rawText) payload.raw_fault_text = rawText
  if (form.priority) payload.priority = form.priority
  if (form.title.trim()) payload.title = form.title.trim()

  const numericFields: Array<['temperature_c' | 'vibration_mm_s' | 'current_a', string]> = [
    ['temperature_c', form.temperature_c],
    ['vibration_mm_s', form.vibration_mm_s],
    ['current_a', form.current_a],
  ]
  for (const [field, value] of numericFields) {
    const trimmed = value.trim()
    if (!trimmed) {
      delete payload[field]
      continue
    }
    if (!validDecimal(trimmed)) {
      formError.value = '温度、振动、电流必须为十进制数字字符串'
      return null
    }
    payload[field] = trimmed
  }
  return payload
}

async function submit(): Promise<void> {
  if (action.pending.value) return
  formError.value = ''
  const payload = buildPayload()
  if (!payload) return
  try {
    const result = await action.run((key) =>
      triggerSimulatedAlarm(props.equipmentId, payload, { idempotencyKey: key }),
    )
    ElMessage.success(`模拟告警已处理：工单 ${result.order_no}`)
    emit('update:modelValue', false)
    emit('created', result)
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
    title="创建模拟告警"
    width="640px"
    :close-on-click-modal="!action.pending.value"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <p class="alarm-target">目标设备：{{ equipmentLabel }}</p>
    <div v-if="optionsError" class="error-banner" role="alert">{{ optionsError }}</div>

    <form class="alarm-form" @submit.prevent="submit">
      <div class="form-grid">
        <div class="form-row">
          <label>告警发生时间</label>
          <el-date-picker
            v-model="form.occurredLocal"
            type="datetime"
            value-format="YYYY-MM-DDTHH:mm:ss"
            placeholder="发生时间"
            style="width: 100%"
          />
        </div>
        <div class="form-row">
          <label>告警编码（可选）</label>
          <el-input v-model="form.alarm_code" maxlength="64" placeholder="例如 TEMP_HIGH" />
        </div>
      </div>

      <div class="form-grid">
        <div class="form-row">
          <label>故障类型（可选）</label>
          <el-select v-model="form.fault_type_code" clearable filterable placeholder="选择标准故障类型" style="width: 100%">
            <el-option
              v-for="item in dictionary.faultTypes"
              :key="item.code"
              :label="`${item.name}（${item.code}）`"
              :value="item.code"
            />
          </el-select>
        </div>
        <div class="form-row">
          <label>优先级（可选）</label>
          <el-select v-model="form.priority" clearable placeholder="按后端规则" style="width: 100%">
            <el-option
              v-for="(label, value) in PRIORITY_LABELS"
              :key="value"
              :label="label"
              :value="value"
            />
          </el-select>
        </div>
      </div>

      <div class="form-row">
        <label>原始故障文本（可选）</label>
        <el-input
          v-model="form.raw_fault_text"
          type="textarea"
          :rows="2"
          maxlength="500"
          show-word-limit
          placeholder="模拟设备侧上报的原始故障描述"
        />
      </div>

      <div class="sensor-grid">
        <div class="form-row">
          <label>温度 ℃（可选）</label>
          <el-input v-model="form.temperature_c" placeholder="例如 86.5" />
        </div>
        <div class="form-row">
          <label>振动 mm/s（可选）</label>
          <el-input v-model="form.vibration_mm_s" placeholder="例如 7.2" />
        </div>
        <div class="form-row">
          <label>电流 A（可选）</label>
          <el-input v-model="form.current_a" placeholder="例如 31.4" />
        </div>
      </div>

      <div class="form-grid">
        <div class="form-row">
          <label>工单标题（可选）</label>
          <el-input v-model="form.title" maxlength="255" placeholder="不填则由后端生成" />
        </div>
        <div class="form-row">
          <label>是否造成停机</label>
          <el-switch v-model="form.is_downtime" active-text="停机" inactive-text="未停机" />
        </div>
      </div>

      <p class="alarm-tip">发生时间限制在当前时间前 24 小时到后 5 分钟内；同一设备的重复告警可能被并入现有工单或进入主管复核队列。</p>
      <div v-if="formError" class="error-banner" role="alert">{{ formError }}</div>
    </form>

    <template #footer>
      <el-button :disabled="action.pending.value" @click="emit('update:modelValue', false)">取消</el-button>
      <el-button type="primary" :loading="action.pending.value" @click="submit">发送模拟告警</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.alarm-target {
  margin: 0 0 12px;
  font-size: 13px;
  color: var(--eq-ink-soft);
  font-weight: 600;
}

.alarm-form {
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

.sensor-grid {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 10px;
}

.alarm-tip {
  margin: 0;
  color: var(--eq-muted);
  font-size: 11px;
  line-height: 1.55;
}

@media (max-width: 560px) {
  .form-grid,
  .sensor-grid {
    grid-template-columns: 1fr;
  }
}
</style>