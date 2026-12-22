<script setup lang="ts">
import {ref} from 'vue'
import {smokeLevels} from './operations'
import {message} from './api'
import type {ReferenceState} from './alarmConfig'

const props=defineProps<{references:ReferenceState}>()
const error=ref('')
const saving=ref(false)
let revision=0
const dialog = ref<HTMLDialogElement>()
const draft = ref<(number|string)[]>([])
function edit(){
  error.value=''
  revision=props.references.revision
  draft.value = smokeLevels.map((_,i)=>props.references.levels[i]??'')
  dialog.value?.showModal()
}
async function apply(clear=false) {
  if(saving.value) return
  if(clear && props.references.shared && !window.confirm('清空全站五级趋势参考线？')) return
  saving.value=true
  try {
    await props.references.save(revision,clear?[]:draft.value.map(Number))
    dialog.value?.close()
  } catch(e) {
    error.value=message(e)
    await props.references.load()
  } finally { saving.value=false }
}
</script>
<template>
<div class="refrow">
  <button class="link" :disabled="references.revision<0" @click="edit">五级参考值 <ico n="right"/></button>
  <span v-for="(name,i) in smokeLevels" :key="name" :class="'level'+i">{{name}} {{references.levels[i]??'—'}}</span>
  <small v-if="references.error" class="warning" :title="references.error">参考值待核</small>
  <small v-else-if="references.revision<0">读取中…</small>
  <small v-else>{{references.shared?'站端 v'+references.revision:'本次会话'}} · {{references.levels.length?'万颗/cc':'未设置'}}</small>
  <dialog @cancel="saving && $event.preventDefault()" ref="dialog" aria-label="五级参考值">
    <form class="reference-form" @submit.prevent="apply()">
      <h2>趋势参考线 · 万颗/cc</h2>
      <p>{{references.shared?'保存后全站共用。':'刷新页面后清空。'}}仅用于趋势对照，不修改设备昼夜阈值或参与告警判定。</p>
      <label v-for="(name,i) in smokeLevels" :key="name">{{name}}
        <input :disabled="saving" required type="number" step="1" min="0" max="65535" v-model.number="draft[i]">
      </label>
      <p role="alert" v-if="error">{{error}}　请取消后重新打开核对。</p>
      <div class="bar">
        <button type="button" :disabled="saving" @click="apply(true)">清空参考线</button><span class="fill"></span>
        <button type="button" :disabled="saving" @click="dialog?.close()">取消</button><button class="active" :disabled="saving">{{references.shared?'保存参考值':'应用'}}</button>
      </div>
    </form>
  </dialog>
</div>
</template>
