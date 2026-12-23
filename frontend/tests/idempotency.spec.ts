import { describe, expect, it } from 'vitest'
import { createIdempotencyKey, isValidIdempotencyKey } from '@/utils/idempotency'
import { useIdempotentAction } from '@/composables/useIdempotentAction'

describe('幂等键', () => {
  it('生成的幂等键符合契约格式', () => {
    const key = createIdempotencyKey()
    expect(isValidIdempotencyKey(key)).toBe(true)
    expect(key.length).toBeGreaterThanOrEqual(8)
    expect(key.length).toBeLessThanOrEqual(64)
  })

  it('校验非法幂等键', () => {
    expect(isValidIdempotencyKey('short')).toBe(false)
    expect(isValidIdempotencyKey('has space-key')).toBe(false)
    expect(isValidIdempotencyKey('valid_key-123')).toBe(true)
  })
})

describe('useIdempotentAction', () => {
  it('成功后清空 key，下次调用生成新 key', async () => {
    const action = useIdempotentAction()
    const seen: string[] = []
    await action.run(async (key) => {
      seen.push(key)
      return 'ok'
    })
    await action.run(async (key) => {
      seen.push(key)
      return 'ok'
    })
    expect(seen).toHaveLength(2)
    expect(seen[0]).not.toBe(seen[1])
    expect(action.pending.value).toBe(false)
  })

  it('失败保留 key，显式重试复用同一个 key', async () => {
    const action = useIdempotentAction()
    const seen: string[] = []
    await expect(
      action.run(async (key) => {
        seen.push(key)
        throw new Error('boom')
      }),
    ).rejects.toThrow('boom')
    expect(action.pending.value).toBe(false)

    await expect(
      action.run(async (key) => {
        seen.push(key)
        return 'retried'
      }),
    ).resolves.toBe('retried')
    expect(seen[0]).toBe(seen[1])
  })

  it('resetKey 后重新生成 key', async () => {
    const action = useIdempotentAction()
    const seen: string[] = []
    await expect(
      action.run(async (key) => {
        seen.push(key)
        throw new Error('fail')
      }),
    ).rejects.toThrow('fail')
    action.resetKey()
    await action.run(async (key) => {
      seen.push(key)
      return 'ok'
    })
    expect(seen[0]).not.toBe(seen[1])
  })

  it('进行中时拒绝重复提交', async () => {
    const action = useIdempotentAction()
    let resolveFirst!: (value: string) => void
    const firstPromise = action.run(
      (key) =>
        new Promise<string>((resolve) => {
          resolveFirst = resolve
          expect(isValidIdempotencyKey(key)).toBe(true)
        }),
    )
    expect(action.pending.value).toBe(true)
    await expect(action.run(async () => 'second')).rejects.toThrow('操作正在处理中')
    resolveFirst('first')
    await expect(firstPromise).resolves.toBe('first')
    expect(action.pending.value).toBe(false)
  })
})