<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { listSourceEvents } from '@/api/endpoints'
import { normalizeApiError } from '@/api/client'
import type { SourceEventFull } from '@/api/types'
import DedupReviewRow from '@/components/DedupReviewRow.vue'

const events = ref<SourceEventFull[]>([])
const loading = ref(false)
const errorMessage = ref('')

async function load(): Promise<void> {
  loading.value = true
  errorMessage.value = ''
  try {
    const response = await listSourceEvents({ dedup_review_status: 'pending', page: 1, size: 20 })
    events.value = response.items
  } catch (error) {
    errorMessage.value = normalizeApiError(error).message
  } finally {
    loading.value = false
  }
}

function handleDone(eventRowId: number): void {
  events.value = events.value.filter((event) => event.event_row_id !== eventRowId)
}

onMounted(load)
</script>

<template>
  <section class="panel dedup-panel">
    <div class="panel-head">
      <div>
        <h2 class="panel-title">疑似重复待复核</h2>
        <p class="panel-desc">超过 300 秒或内容冲突的重复来源会进入此队列，主管需明确并入原工单或判定为不同问题。</p>
      </div>
      <div class="head-actions">
        <span class="count">{{ events.length }} 条待处理</span>
        <el-button size="small" @click="load">刷新</el-button>
      </div>
    </div>
    <div v-if="errorMessage" class="error-banner" role="alert">
      {{ errorMessage }}
      <el-button text type="primary" @click="load">重试</el-button>
    </div>
    <div class="panel-body no-pad" v-loading="loading">
      <DedupReviewRow
        v-for="event in events"
        :key="event.event_row_id"
        :event="event"
        @done="handleDone"
      />
      <div v-if="!loading && events.length === 0" class="empty-queue">当前没有待复核的来源事件。</div>
    </div>
  </section>
</template>

<style scoped>
.dedup-panel {
  margin-top: 16px;
}

.panel-desc {
  margin: 4px 0 0;
  color: var(--eq-muted);
  font-size: 12px;
  line-height: 1.5;
}

.head-actions {
  display: flex;
  align-items: center;
  gap: 10px;
}

.count {
  color: var(--eq-muted);
  font-size: 12px;
}

.no-pad {
  padding: 0;
}

.empty-queue {
  padding: 22px 16px;
  color: var(--eq-muted);
  font-size: 13px;
}
</style>