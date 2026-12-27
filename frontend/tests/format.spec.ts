import { describe, expect, it } from 'vitest'
import {
  centsToDecimalString,
  decimalToCents,
  formatQuantity,
  isDecimalString,
  isLowStock,
  shanghaiInputValue,
  toOffsetIsoString,
} from '@/utils/format'

describe('formatQuantity', () => {
  it('去掉无用尾随零但保留有效小数', () => {
    expect(formatQuantity('10.50')).toBe('10.5')
    expect(formatQuantity('2.00')).toBe('2')
    expect(formatQuantity('0.00')).toBe('0')
    expect(formatQuantity('-0.50')).toBe('-0.5')
  })

  it('空值返回占位符，非数字原样返回', () => {
    expect(formatQuantity(null)).toBe('—')
    expect(formatQuantity(undefined, '-')).toBe('-')
    expect(formatQuantity('abc')).toBe('abc')
  })
})

describe('isDecimalString', () => {
  it('接受大于 0 且最多两位小数的十进制字符串', () => {
    expect(isDecimalString('1')).toBe(true)
    expect(isDecimalString('1.5')).toBe(true)
    expect(isDecimalString('01.50')).toBe(true)
    expect(isDecimalString(' 2.25 ')).toBe(true)
  })

  it('拒绝零、负数、超过两位小数和非法输入', () => {
    expect(isDecimalString('0')).toBe(false)
    expect(isDecimalString('0.00')).toBe(false)
    expect(isDecimalString('-1.5')).toBe(false)
    expect(isDecimalString('1.234')).toBe(false)
    expect(isDecimalString('abc')).toBe(false)
    expect(isDecimalString('')).toBe(false)
  })
})

describe('十进制分换算', () => {
  it('字符串转分并使用 bigint 保持精度', () => {
    expect(decimalToCents('1.5')).toBe(150n)
    expect(decimalToCents('0.01')).toBe(1n)
    expect(decimalToCents('9999999999.99')).toBe(999999999999n)
    expect(decimalToCents('-0.05')).toBe(-5n)
  })

  it('分转固定两位小数字符串', () => {
    expect(centsToDecimalString(150n)).toBe('1.50')
    expect(centsToDecimalString(0n)).toBe('0.00')
    expect(centsToDecimalString(-5n)).toBe('-0.05')
  })

  it('低库存判断使用精确比较', () => {
    expect(isLowStock('3.00', '5.00')).toBe(true)
    expect(isLowStock('5.00', '5.00')).toBe(false)
    expect(isLowStock('5.01', '5.00')).toBe(false)
  })
})

describe('toOffsetIsoString', () => {
  it('输出带本地时区偏移的秒级时间字符串', () => {
    const result = toOffsetIsoString(new Date(2026, 0, 2, 3, 4, 5))
    expect(result).toMatch(/^2026-01-02T03:04:05[+-]\d{2}:\d{2}$/)
  })

  it('非法日期返回空字符串', () => {
    expect(toOffsetIsoString(new Date('invalid'))).toBe('')
  })
})

describe('shanghaiInputValue', () => {
  it('按北京时间输出日期时间输入值，跨日边界正确', () => {
    expect(shanghaiInputValue(new Date('2026-12-17T15:59:00Z'))).toBe('2026-12-17T23:59')
    expect(shanghaiInputValue(new Date('2026-12-17T16:05:00Z'))).toBe('2026-12-18T00:05')
  })

  it('非法日期返回空字符串', () => {
    expect(shanghaiInputValue(new Date('invalid'))).toBe('')
  })
})