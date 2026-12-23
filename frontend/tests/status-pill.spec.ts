import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import StatusPill from '@/components/StatusPill.vue'
import {
  EQUIPMENT_STATUS_LABELS,
  EQUIPMENT_STATUS_TONES,
  ROLE_HOME,
  ROLE_LABELS,
  WORK_ORDER_STATUS_LABELS,
  WORK_ORDER_STATUS_TONES,
} from '@/utils/labels'

describe('StatusPill', () => {
  it('渲染文案与指定 tone', () => {
    const wrapper = mount(StatusPill, { props: { label: '维修中', tone: 'active' } })
    expect(wrapper.text()).toBe('维修中')
    expect(wrapper.attributes('data-tone')).toBe('active')
  })

  it('未指定 tone 时默认为 neutral', () => {
    const wrapper = mount(StatusPill, { props: { label: '已完成' } })
    expect(wrapper.attributes('data-tone')).toBe('neutral')
  })
})

describe('角色与状态标签映射', () => {
  it('四个角色均有文案与默认入口', () => {
    expect(Object.keys(ROLE_LABELS).sort()).toEqual(['operator', 'storekeeper', 'supervisor', 'technician'])
    expect(ROLE_HOME.operator).toBe('/m/home')
    expect(ROLE_HOME.technician).toBe('/m/home')
    expect(ROLE_HOME.supervisor).toBe('/dashboard')
    expect(ROLE_HOME.storekeeper).toBe('/spare-parts')
  })

  it('工单与设备状态标签/色调无遗漏', () => {
    const workOrderStatuses = [
      'pending_dispatch',
      'assigned',
      'accepted',
      'in_progress',
      'paused',
      'pending_acceptance',
      'returned',
      'pending_close',
      'completed',
      'cancelled',
    ] as const
    for (const status of workOrderStatuses) {
      expect(WORK_ORDER_STATUS_LABELS[status]).toBeTruthy()
      expect(WORK_ORDER_STATUS_TONES[status]).toBeTruthy()
    }
    for (const status of ['running', 'down', 'maintenance', 'retired'] as const) {
      expect(EQUIPMENT_STATUS_LABELS[status]).toBeTruthy()
      expect(EQUIPMENT_STATUS_TONES[status]).toBeTruthy()
    }
  })
})