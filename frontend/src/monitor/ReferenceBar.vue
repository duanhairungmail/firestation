<script setup lang="ts">
import {ref} from 'vue'
import {smokeLevels} from './operations'

const levels = defineModel<number[]>({required:true})
const dialog = ref<HTMLDialogElement>()
const draft = ref<(number|string)[]>([])
function edit(){
  draft.value = smokeLevels.map((_,i)=>levels.value[i]??'')
  dialog.value?.showModal()
}
function apply() {
  levels.value = draft.value.map(Number)
  dialog.value?.close()
}
</script>
<template>
<div class="refrow">
  <button class="link" @click="edit">五级参考值 <ico n="right"/></button>
  <span v-for="(name,i) in smokeLevels" :key="name" :class="'level'+i">{{name}} {{levels[i]??'—'}}</span>
  <small>{{levels.length?'本次会话 · 万颗/cc':'未设置'}}</small>
  <dialog ref="dialog" aria-label="五级参考值">
    <form class="reference-form" @submit.prevent="apply">
      <h2>趋势参考线 · 万颗/cc</h2>
      <p>仅用于本次会话的极早期趋势对照，刷新后清空。不会修改设备昼夜阈值或参与告警判定。</p>
      <label v-for="(name,i) in smokeLevels" :key="name">{{name}}
        <input required type="number" step="1" min="0" max="65535" v-model.number="draft[i]">
      </label>
      <div class="bar">
        <button type="button" @click="levels=[];dialog?.close()">清空参考线</button><span class="fill"></span>
        <button type="button" @click="dialog?.close()">取消</button><button class="active">应用</button>
      </div>
    </form>
  </dialog>
</div>
</template>
