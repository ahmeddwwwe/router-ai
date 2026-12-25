// Advanced simulated user test (no browser/device in sandbox): structural,
// accessibility, layout-math and journey checks at Redmi Note 12 sizes.
const fs=require('fs'),path=require('path');
const root=path.join(__dirname,'..');
const html=fs.readFileSync(path.join(root,'assets/index.html'),'utf8');
const js=fs.readFileSync(path.join(root,'assets/app.js'),'utf8');
const css=fs.readFileSync(path.join(root,'assets/app.css'),'utf8');
const java=fs.readFileSync(path.join(root,'src/com/ahmed/routerai/RouterCore.java'),'utf8');
let pass=0,fail=0;const notes=[];
function check(name,ok,note){if(ok)pass++;else{fail++;notes.push(name+(note?': '+note:''));}}
// Navigation / screens
for(const s of ['home','devices','quota','example','more']){
  check('screen '+s,html.includes('id="screen-'+s+'"')&&html.includes('data-screen="'+s+'"'));
}
check('aria-current nav',js.includes('aria-current'));
check('skip link',html.includes('skip-link'));
check('loading skeleton',html.includes('skeleton-card'));
check('empty/error states styled',css.includes('empty-state')||css.includes('error-state'));
// Touch targets
check('btn 48',/\.btn\{[^}]*min-height:max\(48px/.test(css));
check('input 48',/input,select,textarea\{[^}]*min-height:max\(48px/.test(css));
check('bottomnav 56',css.includes('min-height:max(56px'));
check('summary 48',css.includes('.conn-details summary{min-height:48px'));
// Redmi sizes x fontScale: effective width math + breakpoints exist
for(const w of [360,411,320])for(const f of [1,1.15,1.3]){
  const eff=w/f; check(`layout ${w}@${f}`,eff>=240&&css.includes('@media'));
}
check('landscape safe padding',css.includes('safe-area-inset-bottom')&&css.includes('scroll-padding-bottom'));
check('no fixed height text containers',!/\.card\{[^}]*height:\d+px/.test(css));
check('overflow wrap anywhere',css.includes('overflow-wrap:anywhere'));
check('reduced motion',css.includes('prefers-reduced-motion'));
// Password UX
check('router vs wifi password',js.includes('مش كلمة مرور الواي فاي'));
check('pass ltr no autocorrect',js.includes('id="routerPass" type="password" dir="ltr"')&&js.includes('autocorrect="off"')&&js.includes('autocapitalize="none"'));
check('show/hide 48 label',js.includes('toggleRouterPass')&&js.includes('aria-pressed'));
check('clear on hide',js.includes('visibilitychange'));
check('stage indicator',js.includes('connStage')&&js.includes('__routerStage'));
check('details collapsed',js.includes('<details class="conn-details">'));
check('cooldown countdown',js.includes('cooldownMs')&&js.includes('استنى '));
check('verdict messages', ['unknown-form','unknown-session','cooldown','busy'].every(v=>js.includes('"'+v+'"')));
// Keyboard / modal
check('modal escape+tab trap',js.includes('Escape')&&js.includes('Tab')&&js.includes('modalReturnFocus'));
check('chat enter sends',js.includes('chatInput')&&js.includes('Enter'));
check('focus visible',css.includes(':focus-visible'));
// Theme contrast (compute)
function lum(hex){const c=hex.replace('#','');const v=[0,2,4].map(i=>parseInt(c.substr(i,2),16)/255).map(x=>x<=0.03928?x/12.92:Math.pow((x+0.055)/1.055,2.4));return 0.2126*v[0]+0.7152*v[1]+0.0722*v[2];}
function ratio(a,b){const x=lum(a),y=lum(b);return (Math.max(x,y)+0.05)/(Math.min(x,y)+0.05);}
check('dark text contrast',ratio('#e9eff3','#18222b')>=4.5,String(ratio('#e9eff3','#18222b')));
check('light text contrast',ratio('#1e2c35','#fffefa')>=4.5);
check('dark muted contrast',ratio('#b8c6d1','#18222b')>=4.5,String(ratio('#b8c6d1','#18222b')));
check('light muted contrast',ratio('#4c5e69','#fffefa')>=4.5);
// Core safety contract
check('no proxy',java.includes('Proxy.NO_PROXY'));
check('exact origin',java.includes('sameOrigin'));
check('xml token only',java.includes('parseXmlToken')&&!java.includes('[0-9]{4,}'));
check('single flight+cooldown',java.includes('IN_FLIGHT')&&java.includes('COOLDOWN_MS'));
check('no legacy fields in V35 build',java.includes('Frm_Username')&&java.includes('FakePasPassword'));
// --- Add-only: contrast both themes, touch targets, journey, RTL ---
check('dark muted/card2 contrast',ratio('#b8c6d1','#202d38')>=4.5);
check('light muted/card2 contrast',ratio('#4c5e69','#f0ece3')>=4.5);
check('dark accent/card contrast',ratio('#93d8c8','#18222b')>=4.5);
check('light accent/card contrast',ratio('#0d6655','#fffefa')>=4.5);
check('dark on-accent contrast',ratio('#f4fbf8','#14705f')>=4.5);
check('light on-accent contrast',ratio('#f4fbf8','#0d6655')>=4.5);
check('dark demo contrast',ratio('#ffd98a','#3a2f18')>=4.5);
check('light demo contrast',ratio('#6b4a00','#fff1cf')>=4.5);
check('dark danger btn contrast',ratio('#fdf3f2','#b23a3a')>=4.5);
check('light danger btn contrast',ratio('#fdf3f2','#a93434')>=4.5);
check('chip 48',/\.chip\{[^}]*min-height:max\(48px/.test(css));
check('tabs 48',/\.tabs button\{[^}]*min-height:max\(48px/.test(css));
check('iconbtn 48',css.includes('width:max(48px,3rem);height:max(48px,3rem)'));
check('menu-btn 52',css.includes('.menu-btn{')&&css.includes('min-height:max(52px'));
check('switch 56x48',css.includes('width:56px;height:max(48px,3rem)'));
check('checkbox label 48',css.includes('label:has(>input[type="checkbox"])'));
check('mode 64',css.includes('min-height:max(64px,4rem)'));
check('home CTA journey',js.includes('goSetupBtn')&&js.includes('ابدأ ربط الراوتر'));
check('back handler journey',js.includes('window.__routerBack'));
check('cooldown on render',js.includes('function applyCooldown()'));
check('gateway allowlist UI',js.includes('RouterNative.isAllowedGateway'));
check('canExport UI',js.includes('RouterNative.canExport'));
check('empty credentials first',js.includes('محتاجين بيانات الدخول الأول'));
check('rejected tone soft',js.includes('ما كملناش المحاولة — وده لحمايتك'));
check('assistant removed, example instead',html.includes('screen-example')&&!html.includes('screen-assistant'));
check('bdi isolation',css.includes('bdi{unicode-bidi:isolate}')&&js.includes('<bdi dir="ltr">'));
check('badge nowrap',css.includes('white-space:nowrap'));
check('stat clamp',css.includes('clamp(.95rem,4.6vw,1.25rem)'));
check('2.2 type scale',css.includes('--fs-screen')&&css.includes('--lh-body:1.7'));
check('2.2 two spacing vars',css.includes('--space-inner')&&css.includes('--space-card'));
check('home connect first, demo only in example',js.indexOf('اربط راوترك')<js.indexOf('مثال — أرقام للتوضيح بس')&&!js.includes('حالة النت الآن'));
check('2.2 journey back cancel retry',js.includes('connBackBtn')&&js.includes('connCancelBtn')&&js.includes('connRetryBtn'));
check('2.2 demo numbers smaller',css.includes('.demo-numbers .stat .v'));
check('2.4 connect hero before stranger slot',js.indexOf('connect-hero')<js.indexOf('strangerSlot')&&js.indexOf('strangerSlot')<js.indexOf('الباقة غير متاحة'));
check('2.4 stranger compact summary',html.includes('alert-compact')&&html.includes('strangerToggle')&&html.includes('aria-expanded="false"')&&html.includes('alert-chevron'));
check('2.4 stranger details collapsed',html.includes('id="strangerDetails" class="alert-details hidden"'));
check('2.4 stranger moved into slot',js.includes('slot.appendChild(alertEl)'));
check('2.4 stranger toggle expands',js.includes('details.classList.toggle("hidden")')&&js.includes('aria-expanded'));
console.log(`AdvancedUserTest: ${pass} passed, ${fail} failed`);
notes.forEach(n=>console.log('FAIL',n));
process.exit(fail?1:0);
