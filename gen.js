// node gen.js out [lang,lang]  -> store pictures for every language in captions.json
const {chromium}=require('playwright'),fs=require('fs'),path=require('path');
const L=JSON.parse(fs.readFileSync(__dirname+'/captions.json')),S=JSON.parse(fs.readFileSync(__dirname+'/scenes.json'));
const out=path.resolve(process.argv[2]),only=process.argv[3]&&process.argv[3].split(',');
const ROOT=require('url').pathToFileURL(__dirname).href;
const FS=['inter','noto-sans-arabic','noto-sans-hebrew','noto-sans-devanagari','noto-sans-bengali','noto-sans-tamil','noto-sans-telugu','noto-sans-thai','noto-sans-jp','noto-sans-kr','noto-sans-sc','noto-sans-tc'];
const fonts=FS.flatMap(f=>['600','700'].map(w=>`<link rel=stylesheet href="${ROOT}/node_modules/@fontsource/${f}/${w}.css">`)).join('');
const fam=l=>`Inter,${({ar:"'Noto Sans Arabic'",fa:"'Noto Sans Arabic'",ur:"'Noto Sans Arabic'",'iw-IL':"'Noto Sans Hebrew'",'hi-IN':"'Noto Sans Devanagari'",'bn-BD':"'Noto Sans Bengali'",'ta-IN':"'Noto Sans Tamil'",'te-IN':"'Noto Sans Telugu'",th:"'Noto Sans Thai'",'ja-JP':"'Noto Sans JP'",'ko-KR':"'Noto Sans KR'",'zh-CN':"'Noto Sans SC'",'zh-TW':"'Noto Sans TC'"})[l]||"'Noto Sans'"},sans-serif`;
const esc=s=>s.replace(/&/g,'&amp;').replace(/</g,'&lt;');
const css=`html{overflow:hidden}*{margin:0;box-sizing:border-box}body{color:#fff;overflow:hidden;background:#05090e;position:relative}
.bg{position:absolute;inset:0;background:radial-gradient(90% 46% at 50% 0,#1a7a5f 0,#0d3a32 42%,#05090e 100%)}
.c{position:absolute;left:0;right:0;display:flex;align-items:center;justify-content:center;text-align:center;font-weight:700;line-height:1.14;letter-spacing:-.018em;text-wrap:balance;white-space:pre-line}
.s{position:absolute;left:50%;transform:translateX(-50%);overflow:hidden}.s img,.x img{display:block;width:100%}.x{position:absolute;overflow:hidden}`;
const phone=(i,t)=>`<div class=bg></div><div class=c data-max=2 style="top:70px;height:250px;padding:0 70px;font-size:86px"><span>${esc(t)}</span></div>
<div class=s style="top:372px;width:880px;border-radius:84px;border:14px solid #141c24;box-shadow:0 0 0 2px #33424f,0 40px 120px #000a"><img src="${ROOT}/in/phone/${i}"></div>`;
const tv=(i,t)=>`<div class=bg></div><div class=c data-max=1 style="top:28px;height:130px;padding:0 90px;font-size:70px"><span>${esc(t)}</span></div>
<div class=s style="top:172px;width:1536px;border-radius:22px;box-shadow:0 0 0 3px #2b3843,0 30px 100px #000c"><img src="${ROOT}/in/tv/${i}"></div>`;
const tablet=(i,t)=>`<div class=bg></div><div class=c data-max=2 style="top:80px;height:260px;padding:0 90px;font-size:98px"><span>${esc(t)}</span></div>
<div class=s style="top:400px;width:1230px;border-radius:52px;border:18px solid #141c24;box-shadow:0 0 0 3px #33424f,0 50px 140px #000a"><img src="${ROOT}/in/tablet/${i}"></div>`;
const fg=(a,b,rtl)=>`<div class=bg style="background:radial-gradient(80% 110% at ${rtl?85:12}% 0,#1a7a5f 0,#0d3a32 45%,#05090e 100%)"></div>
<div style="position:absolute;top:0;bottom:0;${rtl?'right':'left'}:52px;width:392px;display:flex;flex-direction:column;justify-content:center"><img style="height:30px;align-self:flex-start" src="${ROOT}/arvio-wordmark.svg"><h1 data-fit=172 style="font-size:58px;line-height:1.1;letter-spacing:-.02em;margin-top:26px;font-weight:700;text-wrap:balance;white-space:pre-line"><span>${esc(a)}</span></h1><p style="margin-top:20px;font-size:21px;line-height:1.45;color:#a9ecd2;font-weight:600;text-wrap:balance">${b.split(" · ").map((x,i,a)=>`<span style="white-space:nowrap"><bdi>${esc(x)}</bdi>${i<a.length-1?" ·":""}</span>`).join(" ")}</p></div>
<div class=x style="${rtl?'right':'left'}:474px;top:74px;width:600px;border-radius:12px;box-shadow:0 0 0 2px #33424f,0 24px 70px #000c"><img src="${ROOT}/in/tv/${S.fg[0]}"></div>
<div class=x style="${rtl?'right':'left'}:792px;top:150px;width:176px;height:392px;border-radius:26px;border:5px solid #141c24;box-shadow:0 0 0 1px #40505e,0 24px 70px #000"><img src="${ROOT}/in/phone/${S.fg[1]}"></div>`;
(async()=>{const b=await chromium.launch(process.env.CHROME_CHANNEL?{channel:process.env.CHROME_CHANNEL}:{});const jobs=[];
for(const [l,c] of Object.entries(L)){if(only&&!only.includes(l))continue;fs.mkdirSync(path.join(out,l),{recursive:true});
 const rtl=['ar','fa','ur','iw-IL'].includes(l);
 S.phone.forEach(([i,k],n)=>jobs.push([l,`phone-${n+1}`,1080,1920,phone(i,c[k]),rtl]));S.tv.forEach(([i,k],n)=>jobs.push([l,`tv-${n+1}`,1920,1080,tv(i,c[k]),rtl]));(S.tablet||[]).forEach(([i,k],n)=>jobs.push([l,`tablet-${n+1}`,1440,2560,tablet(i,c[k]),rtl]));jobs.push([l,'feature',1024,500,fg(c.fg,c.fgsub,rtl),rtl])}
if(process.argv[4]){const w=process.argv[4].split(',');for(let i=jobs.length;i--;)if(!w.includes(jobs[i][1]))jobs.splice(i,1)}
const bad=[];let q=0;await Promise.all([0,1,2,3].map(async()=>{const p=await b.newPage();while(q<jobs.length){const [l,n,w,h,html,rtl]=jobs[q++];await p.setViewportSize({width:w,height:h});
 const f=path.join(out,l,n+'.html');fs.writeFileSync(f,`<!doctype html><html lang="${l}" dir="${rtl?'rtl':'ltr'}"><meta charset=utf-8>${fonts}<style>${css}</style><body style="width:${w}px;height:${h}px;font-family:${fam(l)};${l=='ja-JP'?'word-break:auto-phrase':l=='ko-KR'?'word-break:keep-all':''}"><div dir=ltr style="position:absolute;inset:0;overflow:hidden"><div dir="${rtl?'rtl':'ltr'}">${html}</div></div>`);
 await p.goto(require('url').pathToFileURL(f).href);
 const r=await p.evaluate(async()=>{await document.fonts.ready;const im=[...document.images].filter(i=>i.isConnected&&!i.naturalWidth).map(i=>i.src);const res=[];
  for(const e of document.querySelectorAll('[data-max],[data-fit]')){const s=e.firstElementChild,z0=parseFloat(getComputedStyle(e).fontSize);let z=z0;const lh=()=>parseFloat(getComputedStyle(e).lineHeight);
   const ok=()=>e.dataset.fit?(s.getClientRects().length<=3&&e.scrollWidth<=e.clientWidth):(Math.round(s.getBoundingClientRect().height/lh()-.2)<=+e.dataset.max&&s.getBoundingClientRect().width<=e.clientWidth);
   while(!ok()&&z>z0*.5){z-=1;e.style.fontSize=z+'px'}res.push(Math.round(z/z0*100))}await document.fonts.ready;return{im,res}});
 if(r.im.length||r.res.some(x=>x<72))bad.push([l,n,r]);
 await p.screenshot({path:path.join(out,l,n+'.jpg'),type:'jpeg',quality:92});fs.unlinkSync(f)}}));
await b.close();console.log(jobs.length,'made; to check:',JSON.stringify(bad))})();
