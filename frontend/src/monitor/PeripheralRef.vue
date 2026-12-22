<script setup lang="ts">
import {ref} from 'vue'
import {labels, message, request, type Module} from './api'
import type {Peripheral} from './peripherals'

const props=defineProps<{item:Peripheral,module:Module}>()
const emit=defineEmits<{refresh:[]}>()
const busy=ref(false)
const error=ref('')
async function change(e:Event) {
  const select=e.target as HTMLSelectElement
  const {type,revision,view}=props.item
  const next=select.value
  select.value=view
  busy.value=true
  error.value=''
  try {
    await request('peripherals/'+type,undefined,'PUT',{module:props.module,revision,view:next})
  } catch(err) {error.value=message(err)}
  finally {busy.value=false;emit('refresh')}
}
</script>
<template>
<label>{{labels[module]}}首页
  <select aria-label="模块引用" :value="item.view" :disabled="busy" @change="change">
    <option value="bound">引用 {{item.deviceId}}</option><option value="unbound">解除引用</option><option value="off">隐藏此栏</option>
  </select>
</label>
<span v-if="error" role="alert">{{error}}</span>
</template>
