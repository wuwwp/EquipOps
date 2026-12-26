import { ref } from 'vue'
import type { IdempotencyOptions } from '@/api/client'
import { useExpectedActorId } from '@/composables/useExpectedActorId'
import { createIdempotencyKey } from '@/utils/idempotency'

export function useIdempotentAction() {
  const pending = ref(false)
  const expectedActorId = useExpectedActorId()
  let currentKey: string | null = null

  function options(idempotencyKey: string): IdempotencyOptions {
    return { idempotencyKey, expectedActorId }
  }

  async function run<T>(
    action: (idempotencyKey: string, requestOptions: IdempotencyOptions) => Promise<T>,
  ): Promise<T> {
    if (pending.value) {
      throw new Error('操作正在处理中，请勿重复提交')
    }
    if (!currentKey) currentKey = createIdempotencyKey()
    pending.value = true
    try {
      const result = await action(currentKey, options(currentKey))
      currentKey = null
      return result
    } catch (error) {
      // Keep the key so an explicit retry of the same command reuses it.
      throw error
    } finally {
      pending.value = false
    }
  }

  function resetKey(): void {
    currentKey = null
  }

  return { pending, run, resetKey, options, expectedActorId }
}