<script setup lang="ts">
import {useCodes} from './displayCodes'
const {deviceCode,lineCode}=useCodes()
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { devicePath, message, time, type Device } from './api'
import { operation, parameters, settingResults, states, type Receipt, type ResultPage } from './operations'

const props = defineProps<{device:Device, state:string}>()
const emit = defineEmits<{close:[], changed:[]}>()
const actions: Record<string,string> = {
  RESET:'复位', MUTE:'设备消音', UNMUTE:'解除消音', TEST_FIRE:'火警测试', TEST_FAULT:'故障测试', TEST_STOP:'结束测试', CLEAR:'整机清警',
}
const outcomes: Record<string,string> = {
  ...settingResults, ACKNOWLEDGED:'已收到匹配回执',
}
function actionName(action:string) {
  if (!action.startsWith('SET_')) return actions[action] || action
  return '设置 · '+(parameters[props.device.module][action.slice(4)] || action)
}
const supported = props.device.module==='current' ? ['CLEAR'] : Object.keys(actions).filter(k=>k!=='CLEAR')
const dialog = ref<HTMLDialogElement>()
const canSend = computed(()=>props.state==='VALID' && !busy.value)
const selected = ref('')
const busy = ref(false)
const error = ref('')
const requestId = ref('')
const requestedAction = ref('')
const receipt = ref<Receipt>()
const history = ref<ResultPage<Receipt>>()
const historyError = ref('')
const size = 8
let controller: AbortController | undefined

async function list(offset=0) {
  controller?.abort()
  controller = new AbortController()
  const {signal} = controller
  historyError.value = ''
  try {
    history.value = await operation<ResultPage<Receipt>>(devicePath(props.device.deviceId)+'controls?limit='+size+'&offset='+offset,signal)
  } catch (e) {
    if (!signal.aborted) historyError.value = message(e)
  }
}
onMounted(()=>{
  dialog.value?.showModal()
  list()
})
onUnmounted(()=>controller?.abort())
watch(()=>props.state, state=>{
  if (state!=='VALID') selected.value = ''
})
function show(result:Receipt, action:string) {
  if (result.requestId!==requestId.value || result.deviceId!==props.device.deviceId || result.action!==action)
    throw new Error('回执与请求不匹配')
  receipt.value = result
}
// 用户每次明确提交才生成新号。即使 HTTP 响应丢失，也只允许用原号查询结果。
async function send() {
  const action = selected.value
  if (!canSend.value || !supported.includes(action)) return
  busy.value = true
  selected.value = error.value = ''
  receipt.value = undefined
  try {
    requestId.value = crypto.randomUUID()
    requestedAction.value = action
    const reset = action==='RESET' || action==='CLEAR'
    const body = reset ? {requestId:requestId.value} : {requestId:requestId.value,action}
    show(await operation<Receipt>(devicePath(props.device.deviceId)+(reset?'reset':'controls'),undefined,body),action)
  } catch (e) {
    error.value = '未取得可靠结果，请按请求号核对。'+message(e)
  } finally {
    busy.value = false
    emit('changed')
    list()
  }
}
async function query(id:string, action:string) {
  if (busy.value) return
  selected.value = error.value = ''
  requestId.value = id
  requestedAction.value = action
  busy.value = true
  receipt.value = undefined
  try {
    const result = await operation<Receipt>('controls/'+id)
    show(result,action)
    list(history.value?.offset)
  } catch (e) {
    error.value = '查询失败，未重发指令。'+message(e)
  } finally {
    busy.value = false
  }
}
</script>

<template>
<dialog ref="dialog" class="ops-dialog" aria-label="设备控制" @cancel="busy && $event.preventDefault()" @close="emit('close')">
  <div class="bar ops-heading">
    <h2>设备控制</h2><small>仅限模拟站</small><span class="spacer"></span>
    <button autofocus :disabled="busy" @click="dialog?.close()">关闭</button>
  </div>
  <div class="ops-body">
    <div class="bar"><h3>{{device.name}} · {{deviceCode(device.deviceId)}}</h3>{{lineCode(device.busId)}} / 从站 {{device.slaveAddr}}
      <b :class="state==='VALID'?'FRESH':'warning'">{{states[state] || state}}</b>
    </div>
    <small>指令作用于整台模拟设备。设备消音与本机声音独立。回执不代表告警已确认或已恢复。</small>
    <div class="bar">
      <button v-for="k in supported" :key="k" :data-action="k" :disabled="!canSend" :class="{active:selected===k}" @click="selected=k">{{actions[k]}}</button>
    </div>
    <div class="bar review" v-if="selected">
      <strong>确认向 {{deviceCode(device.deviceId)}} 整机发送“{{actions[selected]}}”？</strong>
      <span v-if="selected==='RESET'">将停止测试并解除设备消音。</span>
      <span v-if="selected==='CLEAR'">覆盖全部回路，模拟越限需单独恢复。</span>
      <span v-if="['TEST_FIRE','TEST_FAULT'].includes(selected)">将产生模拟异常。</span>
      <span class="spacer"></span><button @click="selected=''">取消</button><button class="active" :disabled="!canSend" @click="send">确认发送</button>
    </div>
    <div class="review" v-if="requestId">
      <div class="bar"><b role="status" v-if="busy">正在等待站端结果…</b>
        <strong v-else-if="receipt" :data-outcome="receipt.outcome" :class="receipt.outcome==='ACKNOWLEDGED'?'FRESH':'warning'">
          {{actionName(receipt.action)}} · {{outcomes[receipt.outcome] || receipt.outcome}}
        </strong>
        <span v-if="error" role="alert">{{error}}</span><span class="spacer"></span>
        <button :disabled="busy" @click="query(requestId,requestedAction)">查询此请求</button>
      </div>
      <small>请求号　{{requestId}}</small>
      <template v-if="receipt">
        <small>操作人　{{receipt.actor}}　结束时间　{{time(receipt.finishedAt)}}</small>
        <code>请求帧　{{receipt.requestFrame}}　响应帧　{{receipt.responseFrame || '—'}}</code>
      </template>
    </div>
    <div class="bar"><h3>控制流水</h3>UTC+8<span class="spacer"></span><button @click="list()">刷新流水</button></div>
    <p v-if="historyError" role="alert">{{historyError}}</p>
    <template v-if="history">
      <div class="ops-table"><table>
        <thead><tr><th>发起时间</th><th>动作</th><th>操作人</th><th>结果</th><th>请求号</th></tr></thead>
        <tbody><tr v-for="row in history.items" :key="row.requestId">
          <td>{{time(row.startedAt)}}</td><td>{{actionName(row.action)}}</td><td>{{row.actor}}</td>
          <td>{{outcomes[row.outcome] || row.outcome}}</td>
          <td><button :disabled="busy" @click="query(row.requestId,row.action)">{{row.requestId}}</button></td>
        </tr></tbody>
      </table></div>
      <p v-if="!history.items.length && !historyError">暂无控制记录</p>
      <div class="bar"><span class="spacer"></span>
        <button :disabled="!history.offset" @click="list(history.offset-size)">上一页</button>第 {{history.offset/size+1}} 页
        <button :disabled="!history.hasMore" @click="list(history.offset+size)">下一页</button>
      </div>
    </template>
  </div>
</dialog>
</template>
