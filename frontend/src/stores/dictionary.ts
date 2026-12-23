import { defineStore } from 'pinia'
import { ref } from 'vue'
import { listFaultTypes } from '@/api/endpoints'
import type { FaultType } from '@/api/types'

export const useDictionaryStore = defineStore('dictionary', () => {
  const faultTypes = ref<FaultType[]>([])
  const faultTypesLoaded = ref(false)
  let inflight: Promise<FaultType[]> | null = null

  async function loadFaultTypes(force = false): Promise<FaultType[]> {
    if (faultTypesLoaded.value && !force) return faultTypes.value
    if (!inflight) {
      inflight = listFaultTypes()
        .then((response) => {
          faultTypes.value = response.items
          faultTypesLoaded.value = true
          return response.items
        })
        .finally(() => {
          inflight = null
        })
    }
    return inflight
  }

  function reset(): void {
    faultTypes.value = []
    faultTypesLoaded.value = false
  }

  return { faultTypes, faultTypesLoaded, loadFaultTypes, reset }
})