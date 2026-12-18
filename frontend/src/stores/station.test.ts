import { expect, it } from 'vitest'
import { visibleModules, type Snapshot } from './station'

const site: Snapshot = {
  platform: 'windows', state: 'UNCONFIGURED', message: '待配置设备', modules: ['current'],
}

it('仅展示已核对的模块', () => {
  expect(visibleModules(site)).toEqual(['current'])
  expect(visibleModules({ ...site, modules: ['current', 'smoke'] })).toEqual(['smoke', 'current'])
})

it('无快照或配置异常时关闭全部业务入口', () => {
  expect(visibleModules(null)).toEqual([])
  expect(visibleModules({ ...site, state: 'CONFIG_INVALID' })).toEqual([])
})
