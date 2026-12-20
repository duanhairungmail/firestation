// 示意图只使用内置的静态房间名称。用户上传的图仍按 PNG / JPG 流程处理。
export function sampleFloor(){
 const names=['1号主变室','2号主变室','高压开关室','继保室','低压配电室','电缆夹层','蓄电池室','通信机房']
 const rooms=names.map((name,i)=>{
  const x=20+(i%4)*200, y=i<4?18:244
  return '<g transform="translate('+x+' '+y+')">'+
   '<rect width="200" height="142" fill="#12304a" stroke="#6084a2" stroke-width="2"/>'+
   '<path d="M14 16H186M14 125H186" stroke="#294c69" stroke-dasharray="5 5"/>'+
   '<text x="100" y="49" text-anchor="middle" fill="#c7e8ff" font-size="16">'+name+'</text>'+
   '<g transform="translate(0,'+(i<4?'142)':'0) scale(1 -1)')+'">'+
   '<path d="M78 0H120" stroke="#0c233b" stroke-width="4"/><path d="M78 0v-38a38 38 0 0 1 38 38" fill="none" stroke="#7199bc"/></g></g>'
 }).join('')
 const svg='<svg xmlns="http://www.w3.org/2000/svg" width="840" height="404" viewBox="0 0 840 404">'+
  '<rect width="840" height="404" rx="6" fill="#0c233b"/>'+rooms+
  '<path d="M28 202H305 M535 202H810" stroke="#437096" stroke-dasharray="12 6"/>'+
  '<text x="420" y="208" fill="#8eafce" text-anchor="middle" font-size="15">中央通道　·　模拟布局</text></svg>'
 return {id:'sample-floor',name:'主楼 · 模拟布局',url:'data:image/svg+xml;charset=utf-8,'+encodeURIComponent(svg)}
}
