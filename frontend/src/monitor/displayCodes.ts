import {inject, provide, type InjectionKey} from 'vue'

// 查询、选中和写入始终使用内部 ID，仅在展示边界转换编号。
type Lookup = (id:string)=>string
const key:InjectionKey<{deviceCode:Lookup,lineCode:Lookup}>=Symbol('displayCodes')
const identity:Lookup=id=>id
export function provideCodes(deviceCode:Lookup,lineCode:Lookup=identity) {
  const codes={deviceCode,lineCode}
  provide(key,codes)
  return codes
}
export function useCodes() {
  return inject(key,{deviceCode:identity,lineCode:identity})
}
