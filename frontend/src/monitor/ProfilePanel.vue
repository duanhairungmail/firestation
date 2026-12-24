<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'
import StationMqtt from './StationMqtt.vue'
import { labels, message, request, RequestError, time, type Station, type StationProfile } from './api'

const props = defineProps<{station: Station}>()
const mqttPanel=ref<InstanceType<typeof StationMqtt>>()
const emit = defineEmits<{profile: [StationProfile]}>()
const fields = [
  {key:'name', label:'站点名称', max:100, hint:'请输入站点名称'},
  {key:'code', label:'站点标识', max:64, hint:'业务标识，与安装编号独立'},
  {key:'address', label:'站点地址', max:256, hint:'填写实际安装地址'},
  {key:'user', label:'平台用户名', max:64, hint:'仅登记用户名'},
  {key:'server', label:'平台服务器地址', max:256, hint:'https://example.com:443'},
  {key:'mqtt', label:'平台 MQTT 地址', max:256, hint:'tcp://example.com:1883'},
] as const
const profile = ref<StationProfile>()
const draft = ref<StationProfile['fields']>()
const latest = ref<StationProfile>()
const busy = ref(false)
const error = ref('')
const validation = ref('')
const notice = ref('')
const controller = new AbortController()
onUnmounted(() => controller.abort())
const dirty = computed(() => fields.some(({key}) => draft.value && draft.value[key] !== profile.value?.fields[key]))
const invalid = computed(() => draft.value && (!draft.value.name.trim() || !draft.value.code.trim()))

function canLeave() {
  if (mqttPanel.value?.canLeave()===false) return false
  return !(busy.value && draft.value) && (!dirty.value || window.confirm('站点资料尚未保存，确定放弃修改吗？'))
}
defineExpose({canLeave})

function checkStation(data: StationProfile) {
  if (data.stationId !== props.station.stationId) throw new Error('站点编号不一致，请重新登录')
  if (!Number.isSafeInteger(data.revision) || data.revision < 0 ||
      fields.some(({key})=>typeof data.fields?.[key] !== 'string') || !data.fields.name.trim() || !data.fields.code.trim())
    throw new Error('站点资料不完整，请重新读取')
}
function accept(data: StationProfile) {
  checkStation(data)
  profile.value = data
  draft.value = undefined
  latest.value = undefined
  validation.value = error.value = ''
  emit('profile', data)
}
async function load() {
  if (busy.value) return
  busy.value = true
  notice.value = error.value = ''
  try {
    const data = await request<StationProfile>('station/profile', controller.signal)
    // 轮询只更新正式资料。编辑中的表单保留原始版本，供用户逐项核对。
    if (!draft.value) accept(data)
    else if (data.revision !== profile.value?.revision) {
      checkStation(data)
      latest.value = data
      emit('profile', data)
    }
  } catch (e) { error.value = message(e) }
  finally { busy.value = false }
}
watch([() => props.station.profileRevision, busy], ([revision, pending]) => {
  if (!pending && !error.value && profile.value && revision > (latest.value ?? profile.value).revision) load()
})
function edit() {
  if (!profile.value) return
  draft.value = {...profile.value.fields}
  notice.value = error.value = ''
}
function cancel() {
  if (latest.value) accept(latest.value)
  draft.value = undefined
  validation.value = error.value = ''
}
function continueEditing() {
  if (!profile.value || !draft.value || !latest.value) return
  // 只保留本次手改的字段，其他字段采用服务器最新值。用户核对后仍需显式保存。
  const merged = {...latest.value.fields}
  for (const {key} of fields) {
    if (draft.value[key] !== profile.value.fields[key]) merged[key] = draft.value[key]
  }
  accept(latest.value)
  draft.value = merged
  notice.value = '已合并最新资料并保留你的修改，请核对后保存。'
}
async function save() {
  if (busy.value || !draft.value || !profile.value || !dirty.value || invalid.value || latest.value) return
  const {stationId, revision} = profile.value
  busy.value = true
  notice.value = validation.value = error.value = ''
  try {
    const data = await request<StationProfile>('station/profile', controller.signal, 'PUT',
      {stationId, revision, fields: draft.value})
    if (data.revision !== revision + 1) throw new Error('保存结果待核对，请重新读取')
    accept(data)
    notice.value = '站点信息已保存'
  } catch (e) {
    if (e instanceof RequestError && e.status === 409) {
      busy.value = false
      await load()
    } else if (e instanceof RequestError && e.status === 400) validation.value = message(e)
    else error.value = message(e)
  } finally { busy.value = false }
}
load()
</script>

<template>
  <StationMqtt v-if="!station.simulation" ref="mqttPanel" :station="station"/>
  <form class="station-profile" @submit.prevent="save" autocomplete="off">
    <div class="bar">
      <h3>站点基本信息</h3>
      <small v-if="profile?.updatedAt">版本 {{profile.revision}} · {{profile.updatedBy}} 更新于 {{time(profile.updatedAt).slice(0,19)}}</small>
      <span class="spacer"></span>
      <template v-if="draft">
        <button v-if="!latest" type="button" :disabled="busy" @click="cancel">取消</button>
        <button class="active" :disabled="busy || !dirty || invalid || !!latest">{{busy?'处理中…':'保存'}}</button>
      </template>
      <button v-else-if="profile" type="button" class="active" :disabled="busy" @click="edit">编辑站点</button>
    </div>
    <div v-if="error" class="bar" role="alert">{{error}}
      <button type="button" @click="load" :disabled="busy">重新读取</button>
    </div>
    <p v-if="notice" class="FRESH" role="status">{{notice}}</p>
    <div v-if="latest" class="bar warning" role="alert">
      <span>资料已更新至版本 {{latest.revision}}。保留修改时，同一字段以你的输入为准。</span>
      <button type="button" :disabled="busy" @click="continueEditing">保留修改并继续编辑</button>
      <button type="button" :disabled="busy" @click="cancel">放弃草稿并加载最新版本</button>
    </div>
    <p v-if="invalid" role="alert">站点名称和站点标识不能为空。</p>
    <p v-else-if="validation" role="alert">{{validation}}</p>
    <div v-if="profile" class="profile-grid" @input="validation='';notice=''">
      <div v-for="field in fields" :key="field.key">
        <label :for="'profile-'+field.key">{{field.label}}<span v-if="draft && ['name','code'].includes(field.key)" class="blue"> *</span></label>
        <input v-if="draft" :id="'profile-'+field.key" v-model="draft[field.key]" :disabled="busy"
          :maxlength="field.max" :placeholder="field.hint" :required="['name','code'].includes(field.key)">
        <div v-else :class="{muted:!profile.fields[field.key]}">{{profile.fields[field.key] || '未填写'}}</div>
        <small v-if="latest && latest.fields[field.key] !== profile.fields[field.key]" class="warning">最新值　{{latest.fields[field.key] || '未填写'}}</small>
      </div>
    </div>
    <p v-else-if="busy" role="status">正在读取站点档案…</p>
    <small>平台资料仅存入本站档案，不改变采集连接。平台地址中请勿填写密码。</small>
  </form>
  <div class="bar"><h3>安装与运行状态</h3><small>只读</small></div>
  <dl class="station-runtime">
    <dt>站点编号</dt><dd>{{station.stationId}}</dd>
    <dt>站端时区</dt><dd>{{station.timeZone}}</dd>
    <dt>已启用模块</dt><dd>{{station.modules.map(m=>labels[m]).join('、')}}</dd>
    <dt>采集 MQTT</dt><dd>{{station.brokerState==='SUBSCRIBED'?'已订阅':'离线'}}</dd>
    <dt>采集存储</dt><dd>{{station.storageState==='PAUSED'?'已暂停 '+station.pausedBuses.join('、'):'未暂停'}}</dd>
  </dl>
</template>

<style scoped>
.station-profile{padding-bottom:16px;margin-bottom:8px;border-bottom:1px solid var(--line)}
.profile-grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:16px 24px;margin:10px 0 16px;overflow-wrap:anywhere}
.profile-grid label{display:block;color:#acc6e2;margin-bottom:6px;font-size:.94em}
.profile-grid input{display:block;width:100%;padding:9px 12px;border:1px solid #345879;background:#0b1d32;border-radius:6px}
.profile-grid input:focus{outline:2px solid #409bf2}
.profile-grid small{display:block;margin-top:5px}
.management-content .station-runtime{grid-template-columns:auto 1fr auto 1fr;gap:12px 18px;margin:6px 0 16px}
@media(max-width:760px){
  .profile-grid{grid-template-columns:1fr}
  .management-content .station-runtime{grid-template-columns:auto 1fr}
}
</style>
