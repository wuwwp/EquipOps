<script setup lang="ts">
import { computed } from 'vue'
import type { StatusTone } from '@/utils/labels'

const props = withDefaults(
  defineProps<{
    label: string
    tone?: StatusTone
  }>(),
  { tone: 'neutral' },
)

const resolvedTone = computed(() => props.tone)
</script>

<template>
  <span class="status-pill" :data-tone="resolvedTone">{{ label }}</span>
</template>