<script setup lang="ts">
import {onMounted,onBeforeUnmount,ref,watch} from 'vue'
import {init,use,type ECharts} from 'echarts/core'
import {LineChart} from 'echarts/charts'
import {DataZoomComponent,TooltipComponent,LegendComponent,GridComponent,TitleComponent} from 'echarts/components'
import {CanvasRenderer} from 'echarts/renderers'
use([DataZoomComponent,LineChart,TooltipComponent,LegendComponent,GridComponent,TitleComponent,CanvasRenderer])
const p=defineProps<{labels:string[],rows:(string|number|null)[][],title?:string,unit:string,samples?:boolean,
 details?:{id:string,quality:string[]}[]}>()
// 历史横轴按实际时间定位，统一显示站端 UTC+8 和秒级时间。
const stamp=(value:number)=>new Date(Math.floor(value/1000)*1000+28800000).toISOString().slice(0,19).replace('T',' ')
function sampleTip(item:{seriesName:string,seriesIndex:number,dataIndex:number,value:number[]}) {
 const detail=p.details?.[item.dataIndex]
 return [item.seriesName+'  '+item.value[1]+' '+p.unit+'  '+detail?.quality[item.seriesIndex],
  stamp(item.value[0]),detail?.id].join('\n')
}
const host=ref<HTMLElement>()
let chart:ECharts
const observer=new ResizeObserver(()=>chart?.resize())
function draw(){
 const pf=p.labels.length>1 && p.labels.includes('功率因数')
 chart.setOption({
  animation:false,color:['#24e9ff','#ffb950','#64e299','#ff747d','#c39bff','#5f89ff'],
  title:{text:p.title||'',left:'center',textStyle:{color:'#fff',fontSize:15}},
  tooltip:{trigger:p.details?'item':'axis',formatter:p.details?sampleTip:undefined,renderMode:'richText',confine:true},
  legend:{top:p.title?32:4,textStyle:{color:'#deefff'},type:'scroll',pageTextStyle:{color:'#fff'}},
  dataZoom:[{type:"inside",filterMode:"none"},{type:"slider",height:14,bottom:6,showDetail:false,borderColor:"#32557b",fillerColor:"#3683c63b",brushSelect:false}],
  grid:{top:p.title?90:64,bottom:53,left:55,right:pf?54:26},
  xAxis:p.details?{type:'time',axisLabel:{color:'#b9d5ed',hideOverlap:true,
   formatter:(v:number)=>stamp(v).slice(5,19).replace(' ','\n')}}:
   {type:'category',boundaryGap:false,data:p.rows.map(r=>r[0]),axisLabel:{color:'#b9d5ed',hideOverlap:true}},
  yAxis:[p.unit,...(pf?[p.samples?'因数原字':'功率因数']:[])].map((name,i)=>({
   name,type:'value',scale:!!p.details,max:i&&!p.samples?1:undefined,minInterval:p.details&&p.unit==='原始字'?1:undefined,
   nameTextStyle:{color:'#bbdaf2'},axisLabel:{color:'#bbdaf2'},splitLine:{show:!i,lineStyle:{color:'#354d71'}}})),
  series:p.labels.map((name,i)=>({
   // 联网历史只绘制实际采集点，缺测区间不补线。
   name,type:'line',smooth:!p.samples,showSymbol:!!p.samples,showAllSymbol:!!p.samples,
   lineStyle:{width:p.samples?0:i===0?2.5:1.8},
   areaStyle:!p.samples&&p.labels.length===1?{color:{type:'linear',x:0,y:0,x2:0,y2:1,
    colorStops:[{offset:0,color:'#24e9ff44'},{offset:1,color:'#24e9ff00'}]}}:undefined,
   yAxisIndex:pf&&name==='功率因数'?1:0,data:p.rows.map(r=>p.details?[r[0],r[i+1]??'-']:r[i+1]??'-')
  }))
 },{replaceMerge:['series','yAxis']})
}
onMounted(()=>{chart=init(host.value!);observer.observe(host.value!);draw()})
watch(()=>p.rows,draw)
onBeforeUnmount(()=>{observer.disconnect();chart.dispose()})
</script>
<template><div ref="host" class="trend"></div></template>
