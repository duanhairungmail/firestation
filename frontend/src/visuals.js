import {h} from 'vue'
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
}
