<script setup lang="ts">
import type {DeviceStatus} from './deviceStatus'

defineProps<{info:DeviceStatus,loop?:number,state?:string,detail?:boolean}>()
defineEmits<{choose:[no:number]}>()
</script>
<template>
<div class="loops" aria-label="六回路总泄漏电流（原始字）">
  <button v-for="c in info.circuits" :key="c.loopNo" class="loop-tile circuit" :data-loop="c.loopNo"
    :class="{selected:loop===c.loopNo,red:c.limit,disabled:!c.enabled}"
    :aria-pressed="detail?loop===c.loopNo:undefined"
    :title="c.loopNo+' 路 · '+(c.alias||'未设别名')+' · '+(c.location||'未定位')+' · '+(detail?'切换回路':'查看详情')"
    @click.stop="$emit('choose',c.loopNo)" @dblclick.stop>
    <span>{{c.loopNo}} 路 <em v-if="c.limit||!c.enabled">{{c.limit?'越限':'停用'}}</em></span>
    <b>{{c.raw??'—'}}</b>
    <small class="install-text" :title="c.location">
      {{c.alias||c.location||'未定位'}}
    </small>
    <small v-if="detail && state && c.enabled && !c.limit" :class="state==='VALID'?'muted':'warning'">
      {{state==='VALID'?'无越限':'待核'}}
    </small>
  </button>
</div>
</template>
