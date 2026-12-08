const t=new Map,o={getItem:e=>t.has(e)?t.get(e):null,setItem:(e,s)=>{t.set(e,String(s))},removeItem:e=>{t.delete(e)},clear:()=>t.clear()};export{o as s};
