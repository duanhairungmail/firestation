import {h} from 'vue'
const pad=n=>('0'+n).slice(-2)
const fmt=t=>{let d=new Date(t);return d.getFullYear()+'-'+pad(d.getMonth()+1)+'-'+pad(d.getDate())+' '+[d.getHours(),d.getMinutes(),d.getSeconds()].map(pad).join(':')}
const icons={
pin:'M12 22S4 14 4 9a8 8 0 0 1 16 0c0 5-8 13-8 13M15 9a3 3 0 1 1-6 0 3 3 0 1 1 6 0',
settings:'M3 6h8m4 0h6M3 12h2m4 0h12M3 18h12m4 0h2M11 4h4v4h-4zM5 10h4v4H5zM15 16h4v4h-4z',
grid:'M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z',
bell:'M5 10a7 7 0 0 1 14 0v4l2 3H3l2-3zM10 21h4M12 2v1',
chart:'M3 3v18h18M6 15l5-6 4 3 6-8M16 4h5v5',
server:'M3 3h18v7H3zM3 14h18v7H3zM7 6.5h1M7 17.5h1M15 6.5h2M15 17.5h2',
full:'M3 9V3h6M15 3h6v6M3 15v6h6M15 21h6v-6',
wind:'M3 8h10a3 3 0 1 0-3-3M3 12h16a2.5 2.5 0 1 0-2.5-2.5M3 16h11a3 3 0 1 1-3 3',
bolt:'M14 2 4 14h7l-1 8 10-12h-7z',search:'M17 10a7 7 0 1 1-14 0 7 7 0 1 1 14 0M15 15l6 6',
offline:'M2 3l19 19M3 9l2-1M9 6q7-2 13 3M6 13l3-2M14 11l4 2M10 17q2-2 4 0M12 20h.1',
temp:'M9 13V5a3 3 0 0 1 6 0v8a5 5 0 1 1-6 0M12 9v9',
water:'M12 2Q5 11 5 14a7 7 0 0 0 14 0Q19 11 12 2M9 14q0 3 3 3',
right:'M9 5l7 7-7 7',warning:'M12 3 1 21h22zM12 10v4M12 17h.1',
download:'M3 15v6h18v-6M12 2v14M6 10l6 6 6-6',refresh:'M20 10a8 8 0 1 0-1 6M20 4v6h-6',
close:'M5 5l14 14M19 5 5 19',online:'M22 12a10 10 0 1 1-20 0 10 10 0 1 1 20 0M7 12l3 3 7-7'}

export function register(app){
app.component('ico',{props:['n'],render(){return h('svg',{width:18,height:18,viewBox:'0 0 24 24',fill:'none',stroke:'currentColor','stroke-width':1.8,'stroke-linejoin':'round','stroke-linecap':'round','aria-hidden':true},[h('path',{d:icons[this.n]})])}})
let gid=0
app.component('spark',{props:['values'],data:()=>({id:'s'+(++gid)}),render(){
let a=this.values,lo=Math.min(...a),r=Math.max(...a)-lo||1,line=a.map((v,i)=>(i?'L':'M')+i*3+','+(36-(v-lo)/r*28)).join('')
return h('svg',{viewBox:'0 0 100 48',class:'spark',preserveAspectRatio:'none'},[h('defs',[h('linearGradient',{id:this.id,x2:0,y2:1},[h('stop',{offset:0,'stop-color':'currentColor','stop-opacity':.36}),h('stop',{offset:1,'stop-color':'currentColor','stop-opacity':0})])]),h('path',{d:line+'V48H0Z',fill:'url(#'+this.id+')'}),h('path',{d:line,fill:'none',stroke:'currentColor','stroke-width':1.5,'stroke-linejoin':'round'})])
}})
app.component('plot',{props:{points:Array,tone:String,limit:Number,wide:Boolean},data:()=>({hover:-1,w:360,height:170,id:'p'+(++gid)}),
mounted(){this.ro=new ResizeObserver(([e])=>{this.w=e.contentRect.width;this.height=e.contentRect.height});this.ro.observe(this.$el)},unmounted(){this.ro.disconnect()},
render(){
const a=this.points,w=this.w,H=this.height,L=40,R=w-19,T=14,B=H-25,vals=a.filter(p=>p.v!=null).map(p=>p.v)
let mark=this.limit&&Math.max(...vals)>this.limit*.7?this.limit:null
let lo=Math.min(...vals,mark??Infinity),hi=Math.max(...vals,mark??-Infinity)
if(!vals.length)return h('div',{class:'plot empty'},'该时段没有采样值')
let pad=(hi-lo)*.16||1;lo=Math.max(0,lo-pad);hi+=pad
const X=i=>L+(R-L)*i/(a.length-1),Y=v=>B-(B-T)*(v-lo)/(hi-lo)
const label=(x,y,t,align='end',color='#8ea8c5')=>h('text',{x,y,fill:color,'font-size':11.5,'text-anchor':align},t)
const path=(d,stroke,extra={})=>h('path',{d,stroke,fill:'none',...extra})
let out=[h('defs',[h('linearGradient',{id:this.id,x2:0,y2:1},[h('stop',{offset:0,'stop-color':'currentColor','stop-opacity':.31}),h('stop',{offset:1,'stop-color':'currentColor','stop-opacity':.01})])])]
for(let i=0;i<5;i++){let y=T+(B-T)*i/4;out.push(path('M'+L+' '+y+'H'+R,'#27415e',{'stroke-dasharray':'3 4'}),label(L-9,y+4,''+ +(hi-(hi-lo)*i/4).toFixed(hi-lo>10?0:hi-lo>1?1:2)))}
for(let i=0;i<=60;i+=w<330?20:w<600?15:6)out.push(label(X(i),H-4,fmt(a[i].t).slice(11,16),'middle'))
let line='',first=0
a.forEach((p,i)=>{if(p.v!=null){if(!line)first=i;line+=(line?'L':'M')+X(i)+' '+Y(p.v);if(a[i+1]?.v==null){out.push(path(line+'V'+B+'H'+X(first)+'Z','none',{fill:'url(#'+this.id+')'}),path(line,'currentColor',{'stroke-width':2,'stroke-linejoin':'round'}),h('circle',{cx:X(i),cy:Y(p.v),r:3,fill:'currentColor',stroke:'#fff'}));line=''}}})
if(mark)out.push(path('M'+L+' '+Y(mark)+'H'+R,'#ffad58',{'stroke-dasharray':'5 4'}),label(L+5,Y(mark)-6,'阈值 '+mark,'start','#ffc16f'))
if(this.hover>=0){const i=this.hover,x=X(i),p=a[i],u=Math.max(L,Math.min(x-65,R-130));out.push(path('M'+x+' '+T+'V'+B,'#91bfe5'),h('rect',{x:u,y:0,width:130,height:25,rx:4,fill:'#234769'}),label(u+65,17,fmt(p.t).slice(11)+'   '+(p.v??'缺测'),'middle','#fff'))}
return h('div',{class:'plot '+(this.tone==='green'?'blue':this.tone),onPointermove:e=>this.hover=Math.max(0,Math.min(60,Math.round((e.clientX-e.currentTarget.getBoundingClientRect().left-L)/(R-L)*60))),onPointerleave:()=>this.hover=-1},[h('svg',{width:'100%',height:'100%'},out)])
}})

}
