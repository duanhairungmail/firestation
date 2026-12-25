<script setup lang="ts">
import {ref} from 'vue'
import PowerPanel from './PowerPanel.vue'
import {usePeripherals} from './peripherals'
defineProps<{serverOffset:number}>()
const emit=defineEmits<{back:[]}>()
// 只在极早期电源页挂载期间轮询，服务端只返回电表。
const {items,error,update}=usePeripherals(true,ref('smoke'),true)
</script>
<template>
<section class="panel">
  <p v-if="error" role="alert">{{error}}</p>
  <PowerPanel operator :items="items" initial="ac" module="smoke" :server-offset="serverOffset" @refresh="update" @back="emit('back')"/>
</section>
</template>
