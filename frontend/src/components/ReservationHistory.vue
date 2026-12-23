<script setup lang="ts">
import type {
  ReservationFull,
  ReservationSummary,
  ReservationTechnician,
} from '@/api/types'
import StatusPill from '@/components/StatusPill.vue'
import { formatDateTime, formatQuantity } from '@/utils/format'
import {
  RESERVATION_STATUS_LABELS,
  RESERVATION_STATUS_TONES,
} from '@/utils/labels'

type ReservationItem = ReservationFull | ReservationTechnician | ReservationSummary

defineProps<{ reservations: ReservationItem[] }>()
</script>

<template>
  <div v-if="reservations.length === 0" class="empty-inline">该工单暂无备件预占记录。</div>
  <div v-else class="reserve-list">
    <article v-for="item in reservations" :key="item.id" class="reserve-card">
      <header>
        <div>
          <strong>{{ item.name }}</strong>
          <span class="mono-num part-code">{{ item.part_code }}</span>
        </div>
        <StatusPill
          :label="RESERVATION_STATUS_LABELS[item.status] ?? item.status"
          :tone="RESERVATION_STATUS_TONES[item.status] ?? 'neutral'"
        />
      </header>
      <dl class="reserve-grid">
        <div>
          <dt>预占</dt>
          <dd>{{ formatQuantity(item.quantity) }} {{ item.unit }}</dd>
        </div>
        <div>
          <dt>已发料</dt>
          <dd>{{ formatQuantity(item.issued_quantity) }} {{ item.unit }}</dd>
        </div>
        <div>
          <dt>已释放</dt>
          <dd>{{ formatQuantity(item.released_quantity) }} {{ item.unit }}</dd>
        </div>
        <div>
          <dt>已退库</dt>
          <dd>{{ formatQuantity(item.returned_quantity) }} {{ item.unit }}</dd>
        </div>
      </dl>
      <div v-if="'created_at' in item" class="reserve-meta">
        创建于 {{ formatDateTime(item.created_at) }}
      </div>
    </article>
  </div>
</template>

<style scoped>
.reserve-list {
  display: grid;
  gap: 10px;
}

.reserve-card {
  border: 1px solid var(--eq-line);
  border-radius: 4px;
  background: #fbfcfb;
  padding: 11px 13px;
}

.reserve-card header {
  display: flex;
  justify-content: space-between;
  gap: 10px;
  align-items: center;
  flex-wrap: wrap;
}

.part-code {
  margin-left: 8px;
  color: var(--eq-muted);
  font-size: 11px;
}

.reserve-grid {
  margin: 10px 0 0;
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 8px;
}

.reserve-grid dt {
  color: var(--eq-muted);
  font-size: 11px;
  margin-bottom: 2px;
}

.reserve-grid dd {
  margin: 0;
  font-size: 13px;
  font-weight: 600;
  font-family: var(--eq-font-num);
}

.reserve-meta {
  margin-top: 8px;
  color: var(--eq-muted);
  font-size: 11px;
}

.empty-inline {
  margin: 0;
  color: var(--eq-muted);
  font-size: 12px;
  padding: 4px 0;
}

@media (max-width: 700px) {
  .reserve-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>