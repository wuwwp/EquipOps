<script setup lang="ts">
import { computed, ref } from 'vue'
import { isAxiosError } from 'axios'
import { createWorkOrderAdvice } from '@/api/endpoints'
import { normalizeApiError } from '@/api/client'
import type { AgentAdviceResponse, AgentCitation, AgentLocalExcerpt } from '@/api/types'
import { createIdempotencyKey } from '@/utils/idempotency'
import { useExpectedActorId } from '@/composables/useExpectedActorId'
import { formatDateTime } from '@/utils/format'
import { AGENT_DISPLAY_REASON_LABELS, AGENT_EVIDENCE_LABELS } from '@/utils/labels'

const props = defineProps<{
  workOrderId: number
}>()

const expectedActorId = useExpectedActorId()

const query = ref('')
const loading = ref(false)
const errorMessage = ref('')
const result = ref<AgentAdviceResponse | null>(null)
const replay = ref(false)
const retryKey = ref<string | null>(null)
const selectedCitationId = ref<string | null>(null)

const queryLength = computed(() => Array.from(query.value).length)
const displayMessage = computed(() => {
  if (!result.value) return ''
  return AGENT_DISPLAY_REASON_LABELS[result.value.display_reason] ?? '请结合手册原文与现场情况人工判断。'
})
const allEmpty = computed(() => {
  const r = result.value
  if (!r) return true
  return (
    r.causes.length === 0 &&
    r.steps.length === 0 &&
    r.part_suggestions.length === 0 &&
    r.citations.length === 0 &&
    r.local_excerpts.length === 0
  )
})

function citationById(id: string): AgentCitation | undefined {
  return result.value?.citations.find((item) => item.citation_id === id)
}

function toggleCitation(id: string): void {
  selectedCitationId.value = selectedCitationId.value === id ? null : id
}

function citationLabel(id: string): string {
  const citation = citationById(id)
  if (!citation) return id
  return `${id} · ${citation.title}${citation.page ? ` P${citation.page}` : ''}`
}

function excerptKey(excerpt: AgentLocalExcerpt): string {
  return `${excerpt.chunk_id}:${excerpt.excerpt_hash}`
}

async function runAdvice(): Promise<void> {
  if (loading.value) return
  if (queryLength.value > 500) {
    errorMessage.value = '补充说明不能超过 500 字'
    return
  }
  loading.value = true
  errorMessage.value = ''
  const key = retryKey.value ?? createIdempotencyKey()
  retryKey.value = key
  try {
    const body = query.value.trim() ? { query: query.value.trim() } : {}
    const response = await createWorkOrderAdvice(props.workOrderId, body, {
      idempotencyKey: key,
      expectedActorId,
    })
    result.value = response.data
    replay.value = response.replay
    selectedCitationId.value = null
    retryKey.value = null
  } catch (error) {
    const normalized = normalizeApiError(error)
    result.value = null
    replay.value = false
    if (isAxiosError(error) && !error.response) {
      errorMessage.value = '网络异常，已保留本次请求编号；可点击重试，不会重复计费。'
    } else {
      retryKey.value = null
      errorMessage.value = normalized.message
    }
  } finally {
    loading.value = false
  }
}

function resetForNewAdvice(): void {
  result.value = null
  errorMessage.value = ''
  replay.value = false
  retryKey.value = null
  selectedCitationId.value = null
}
</script>

<template>
  <section class="agent-card">
    <div class="agent-head">
      <div>
        <h2 class="agent-title">AI 辅助诊断</h2>
        <p class="agent-sub">只读参考：不修改工单状态、库存或安全许可。</p>
      </div>
      <span class="agent-badge">参考建议</span>
    </div>

    <div class="agent-form">
      <label class="agent-label" for="agent-query">补充症状说明（可选，最多 500 字）</label>
      <textarea
        id="agent-query"
        v-model="query"
        class="agent-textarea"
        rows="2"
        maxlength="500"
        placeholder="例如：排气温度报警前刚更换过油滤，现场油位偏低……"
        :disabled="loading"
      />
      <div class="agent-form-foot">
        <span class="agent-count">{{ queryLength }} / 500</span>
        <button v-if="result" type="button" class="agent-btn ghost" :disabled="loading" @click="resetForNewAdvice">
          清空本次结果
        </button>
        <button type="button" class="agent-btn" :disabled="loading" @click="runAdvice">
          {{ loading ? '正在生成…' : result ? '重新诊断（新请求）' : '发起 AI 诊断' }}
        </button>
      </div>
      <p v-if="loading" class="agent-loading" role="status">
        正在检索资料/生成建议，最坏可能等待较长时间，请勿重复提交…
      </p>
      <p v-if="errorMessage" class="agent-error" role="alert">{{ errorMessage }}</p>
    </div>

    <p class="agent-disclaimer">仅供参考、非操作指令，以手册原文与安全许可为准。高风险操作请查阅获批规程。</p>

    <template v-if="result">
      <div v-if="replay" class="agent-banner info" role="status">
        以上为同一请求编号的历史结果，可能已过期；如需当前建议请使用“重新诊断（新请求）”。
      </div>
      <div v-if="result.snapshot_stale || result.display_reason === 'STALE_SNAPSHOT'" class="agent-banner danger" role="alert">
        {{ AGENT_DISPLAY_REASON_LABELS.STALE_SNAPSHOT }}
      </div>
      <div
        v-if="!result.snapshot_stale && result.display_reason !== 'STALE_SNAPSHOT'"
        class="agent-banner"
        :class="{ danger: result.display_reason !== 'OK', info: result.display_reason === 'OK' }"
      >
        <div class="agent-status-row">
          <span class="agent-chip">依据：{{ AGENT_EVIDENCE_LABELS[result.evidence_label] ?? result.evidence_label }}</span>
          <span class="agent-chip">运行状态：{{ result.status }}</span>
          <span class="agent-chip">运行 #{{ result.agent_run_id }}</span>
        </div>
        <p class="agent-reason">{{ displayMessage }}</p>
        <p v-if="result.review_required" class="agent-review">此结果需人工判断/复核，请勿直接照做。</p>
      </div>

      <div v-if="result.context_summary && !result.snapshot_stale" class="agent-block">
        <h3 class="agent-block-title">本次诊断上下文</h3>
        <div class="agent-context-grid">
          <div class="agent-context-item">
            <div class="agent-kv"><span>工单状态</span><strong>{{ result.context_summary.work_order.status }}</strong></div>
            <div class="agent-kv"><span>采集时间</span><strong>{{ formatDateTime(result.context_summary.work_order.captured_at) }}</strong></div>
            <div class="agent-kv"><span>维修周期 ID</span><strong>{{ result.context_summary.work_order.repair_cycle_id ?? '—' }}</strong></div>
            <div class="agent-kv"><span>许可版本</span><strong>{{ result.context_summary.work_order.permit_version ?? '—' }}</strong></div>
          </div>
          <div class="agent-context-item">
            <div class="agent-kv">
              <span>遥测</span>
              <strong v-if="!result.context_summary.telemetry.available">暂无实时遥测</strong>
              <strong v-else>
                {{ result.context_summary.telemetry.online ? '在线' : '离线' }}
                <template v-if="result.context_summary.telemetry.simulated"> · 模拟遥测</template>
                <template v-if="result.context_summary.telemetry.stale"> · 已过期</template>
              </strong>
            </div>
            <div v-if="result.context_summary.telemetry.latest_at" class="agent-kv">
              <span>采样时间</span><strong>{{ formatDateTime(result.context_summary.telemetry.latest_at) }}</strong>
            </div>
            <ul v-if="result.context_summary.telemetry.metrics.length" class="agent-metrics">
              <li v-for="metric in result.context_summary.telemetry.metrics" :key="metric.code">
                {{ metric.name }}：{{ metric.value }} {{ metric.unit }}
              </li>
            </ul>
            <p v-if="result.context_summary.telemetry.note" class="agent-note">{{ result.context_summary.telemetry.note }}</p>
          </div>
        </div>
        <div v-if="result.context_summary.similar_work_orders.length" class="agent-history">
          <h4>相似历史工单（本次获权、脱敏摘要）</h4>
          <ul>
            <li v-for="item in result.context_summary.similar_work_orders" :key="item.source_work_order_no">
              <strong>{{ item.source_work_order_no }}</strong>
              <span v-if="item.completed_at"> · {{ formatDateTime(item.completed_at) }}</span>
              <div>原因：{{ item.cause || '—' }}</div>
              <div>措施：{{ item.measures || '—' }}</div>
              <div>测试：{{ item.test_result || '—' }}</div>
            </li>
          </ul>
        </div>
      </div>

      <div v-if="!result.snapshot_stale" class="agent-two-col">
        <div class="agent-block">
          <h3 class="agent-block-title">手册原文（本地检索）</h3>
          <p v-if="result.local_excerpts.length === 0" class="agent-empty">本次无本地手册摘录。</p>
          <article v-for="excerpt in result.local_excerpts" :key="excerptKey(excerpt)" class="agent-excerpt">
            <div class="agent-excerpt-meta">
              <strong>{{ excerpt.title }}</strong>
              <span v-if="excerpt.page">P{{ excerpt.page }}</span>
              <span v-if="excerpt.section">{{ excerpt.section }}</span>
              <span class="agent-tag">{{ excerpt.license_tag }}</span>
            </div>
            <p class="agent-excerpt-text">{{ excerpt.excerpt }}</p>
          </article>
        </div>

        <div class="agent-block">
          <h3 class="agent-block-title">AI 建议（仅基于可外发语料的参考建议）</h3>
          <p v-if="allEmpty" class="agent-empty">本次无可展示的 AI 建议或手册摘录，请人工处理。</p>
          <template v-else>
            <div v-if="result.causes.length" class="agent-subblock">
              <h4>可能原因</h4>
              <ol>
                <li v-for="(cause, index) in result.causes" :key="`cause-${index}`">
                  <span>{{ cause.text }}</span>
                  <button
                    v-for="id in cause.citation_ids"
                    :key="id"
                    type="button"
                    class="agent-cite"
                    @click="toggleCitation(id)"
                  >
                    {{ id }}
                  </button>
                </li>
              </ol>
            </div>
            <div v-if="result.steps.length" class="agent-subblock">
              <h4>排查步骤</h4>
              <ol>
                <li v-for="(step, index) in result.steps" :key="`step-${index}`">
                  <span>{{ step.text }}</span>
                  <button
                    v-for="id in step.citation_ids"
                    :key="id"
                    type="button"
                    class="agent-cite"
                    @click="toggleCitation(id)"
                  >
                    {{ id }}
                  </button>
                </li>
              </ol>
            </div>
            <div v-if="result.part_suggestions.length" class="agent-subblock">
              <h4>备件建议（不自动预占/发料）</h4>
              <ul>
                <li v-for="part in result.part_suggestions" :key="part.part_code">
                  <span class="mono-num">{{ part.part_code }}</span> × {{ part.quantity }}
                  <span v-if="part.note"> — {{ part.note }}</span>
                  <button
                    v-for="id in part.citation_ids"
                    :key="id"
                    type="button"
                    class="agent-cite"
                    @click="toggleCitation(id)"
                  >
                    {{ id }}
                  </button>
                </li>
              </ul>
            </div>
            <div v-if="result.citations.length" class="agent-citations">
              <h4>引用来源</h4>
              <div v-for="citation in result.citations" :key="citation.citation_id" class="agent-citation">
                <button type="button" class="agent-citation-head" @click="toggleCitation(citation.citation_id)">
                  <strong>{{ citation.citation_id }}</strong>
                  <span>{{ citation.title }}<template v-if="citation.page"> · P{{ citation.page }}</template></span>
                  <span v-if="citation.section"> · {{ citation.section }}</span>
                </button>
                <p v-if="selectedCitationId === citation.citation_id" class="agent-citation-text">
                  {{ citation.excerpt }}
                </p>
              </div>
            </div>
            <p v-if="selectedCitationId && citationById(selectedCitationId)" class="agent-note">
              当前展开：{{ citationLabel(selectedCitationId) }}
            </p>
          </template>
        </div>
      </div>
    </template>
  </section>
</template>

<style scoped>
.agent-card {
  border: 1px solid var(--eq-line, #d9dee7);
  border-radius: 12px;
  background: var(--eq-surface, #fff);
  padding: 16px;
  display: grid;
  gap: 12px;
}

.agent-head {
  display: flex;
  justify-content: space-between;
  gap: 12px;
  align-items: flex-start;
}

.agent-title {
  margin: 0;
  font-size: 16px;
}

.agent-sub {
  margin: 4px 0 0;
  color: var(--eq-muted, #6b7280);
  font-size: 12px;
}

.agent-badge {
  font-size: 11px;
  padding: 2px 8px;
  border-radius: 999px;
  background: #eef4ff;
  color: #1d4ed8;
  white-space: nowrap;
}

.agent-form {
  display: grid;
  gap: 8px;
}

.agent-label {
  font-size: 12px;
  color: var(--eq-ink-soft, #374151);
}

.agent-textarea {
  width: 100%;
  box-sizing: border-box;
  border: 1px solid var(--eq-line, #d9dee7);
  border-radius: 8px;
  padding: 8px 10px;
  font: inherit;
  font-size: 13px;
  resize: vertical;
}

.agent-form-foot {
  display: flex;
  align-items: center;
  gap: 8px;
  justify-content: flex-end;
  flex-wrap: wrap;
}

.agent-count {
  margin-right: auto;
  color: var(--eq-muted, #6b7280);
  font-size: 12px;
}

.agent-btn {
  border: 1px solid #1d4ed8;
  background: #1d4ed8;
  color: #fff;
  border-radius: 8px;
  padding: 7px 14px;
  font-size: 13px;
  cursor: pointer;
}

.agent-btn:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}

.agent-btn.ghost {
  background: transparent;
  color: #1d4ed8;
}

.agent-loading {
  margin: 0;
  font-size: 12px;
  color: #1d4ed8;
}

.agent-error {
  margin: 0;
  font-size: 12px;
  color: #b91c1c;
}

.agent-disclaimer {
  margin: 0;
  font-size: 12px;
  color: var(--eq-muted, #6b7280);
  border-top: 1px dashed var(--eq-line, #d9dee7);
  padding-top: 10px;
}

.agent-banner {
  border-radius: 8px;
  padding: 10px 12px;
  font-size: 13px;
  background: #fff7ed;
  border: 1px solid #fed7aa;
  color: #9a3412;
}

.agent-banner.info {
  background: #eff6ff;
  border-color: #bfdbfe;
  color: #1e40af;
}

.agent-banner.danger {
  background: #fef2f2;
  border-color: #fecaca;
  color: #991b1b;
}

.agent-status-row {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
  margin-bottom: 6px;
}

.agent-chip {
  font-size: 11px;
  border: 1px solid currentColor;
  border-radius: 999px;
  padding: 1px 8px;
}

.agent-reason {
  margin: 0;
  font-weight: 600;
}

.agent-review {
  margin: 4px 0 0;
  font-size: 12px;
}

.agent-two-col {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}

.agent-block {
  border: 1px solid var(--eq-line, #d9dee7);
  border-radius: 10px;
  padding: 12px;
  display: grid;
  gap: 8px;
  align-content: start;
}

.agent-block-title {
  margin: 0;
  font-size: 14px;
}

.agent-empty {
  margin: 0;
  font-size: 12px;
  color: var(--eq-muted, #6b7280);
}

.agent-excerpt {
  border-top: 1px solid var(--eq-line, #e5e7eb);
  padding-top: 8px;
}

.agent-excerpt-meta {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
  font-size: 12px;
  color: var(--eq-ink-soft, #374151);
  align-items: center;
}

.agent-tag {
  font-size: 10px;
  border-radius: 4px;
  background: #f3f4f6;
  padding: 1px 5px;
}

.agent-excerpt-text {
  margin: 6px 0 0;
  font-size: 13px;
  line-height: 1.65;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.agent-subblock h4,
.agent-citations h4,
.agent-history h4 {
  margin: 0 0 4px;
  font-size: 12px;
  color: var(--eq-ink-soft, #374151);
}

.agent-subblock ol,
.agent-subblock ul,
.agent-history ul {
  margin: 0;
  padding-left: 18px;
  display: grid;
  gap: 6px;
  font-size: 13px;
  line-height: 1.6;
}

.agent-cite {
  margin-left: 6px;
  border: 1px solid #bfdbfe;
  background: #eff6ff;
  color: #1d4ed8;
  border-radius: 4px;
  font-size: 11px;
  padding: 1px 5px;
  cursor: pointer;
}

.agent-citation {
  border-top: 1px solid var(--eq-line, #e5e7eb);
  padding-top: 6px;
}

.agent-citation-head {
  width: 100%;
  text-align: left;
  border: 0;
  background: transparent;
  padding: 0;
  font: inherit;
  font-size: 12px;
  cursor: pointer;
  color: var(--eq-ink-soft, #374151);
}

.agent-citation-text {
  margin: 6px 0 0;
  font-size: 12px;
  line-height: 1.65;
  white-space: pre-wrap;
  background: #f8fafc;
  border-radius: 6px;
  padding: 8px;
}

.agent-context-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}

.agent-context-item {
  display: grid;
  gap: 4px;
  font-size: 12px;
}

.agent-kv {
  display: flex;
  gap: 6px;
}

.agent-kv span {
  color: var(--eq-muted, #6b7280);
  min-width: 68px;
}

.agent-metrics {
  margin: 0;
  padding-left: 16px;
  display: grid;
  gap: 2px;
}

.agent-note {
  margin: 0;
  font-size: 12px;
  color: var(--eq-muted, #6b7280);
}

.agent-history li {
  font-size: 12px;
}

@media (max-width: 760px) {
  .agent-two-col,
  .agent-context-grid {
    grid-template-columns: 1fr;
  }
}
</style>