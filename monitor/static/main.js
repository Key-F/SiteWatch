'use strict';
const byId=id=>document.getElementById(id);
const nav=document.querySelector('nav');
const dialog=byId('dialog');
const esc=v=>String(v??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const icon=id=>'<svg aria-hidden="true"><use href="#'+id+'"/></svg>';
const pad=n=>String(n).padStart(2,'0');
const dateKey=ms=>new Date(ms+3*3600000).toISOString().slice(0,10);
const today=()=>dateKey(Date.now());
const stamp=(ms,detail=false)=>ms?new Intl.DateTimeFormat('ru-RU',{
  timeZone:'Europe/Moscow',day:detail?'2-digit':undefined,month:detail?'short':undefined,
  hour:'2-digit',minute:'2-digit',second:detail?'2-digit':undefined
}).format(ms):'—';
const d=byId('date');
d.value=today();
let tab='journal',board=null,ticket=0,invite=null,keepToday=true;
const fragment=new URLSearchParams(location.hash.slice(1));
if(location.hash)history.replaceState(null,'',location.pathname);
window.addEventListener('hashchange',()=>{if(location.hash)location.reload()});
function error(msg){
  const area=byId(dialog.open?'problem':'notice');
  area.hidden=!msg;
  area.textContent=msg||'';
}
function gate(message='',invalid=false){
  if(dialog.open)dialog.close();
  byId('content').hidden=nav.hidden=byId('account').hidden=byId('share').hidden=true;
  byId('gate').hidden=byId('enter').hidden=false;
  byId('gateStatus').textContent=message;
  byId('gateStatus').classList.toggle('invalid',invalid);
  byId('password').value='';
  revealPassword(false);
  board=null;
  ticket++;
  byId('table').replaceChildren();
  byId('warnings').replaceChildren();
}
async function request(path,data){
  const r=await fetch('./api/'+path,data===undefined?{cache:'no-store'}:{
    method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(data)
  });
  if(r.status===401){
    if(path==='login'){
      gate(data.username?'Неверный логин или пароль. Попробуйте ещё раз.':'Ссылка недействительна. Войдите по логину и паролю.',true);
      if(data.username)byId('password').focus();
    }else gate(board?'Сеанс завершён. Войдите снова.':'');
    return null;
  }
  if(!r.ok)throw Error(({429:'Слишком много попыток. Повторите через минуту.',409:'SIM уже подключена. Обновите список.',403:'Это действие доступно только владельцу.',400:'Проверьте заполненные поля.'})[r.status]||'Сервис временно недоступен. Повторите попытку.');
  return await r.json();
}
function modal(title,html){
  byId('modalHeading').textContent=title;
  byId('modalBody').innerHTML=html;
  byId('problem').hidden=true;
  if(!dialog.open)dialog.showModal();
  dialog.scrollTop=0;
}
byId('close').onclick=()=>dialog.close();
dialog.onclose=()=>{invite=null;byId('modalBody').replaceChildren()};
async function action(btn,fn){
  if(btn.disabled)return;
  btn.disabled=true;
  try {error('');await fn()}catch(e){error(e instanceof TypeError?'Нет связи с сервером. Повторите попытку.':e.message)}
  finally{btn.disabled=false}
}
function name(s){
  return '<div class="name"><span class="symbol">'+icon('sim')+'</span><div><strong>'+esc(s.operator)+'</strong><small>'+esc(s.location)+(s.label?' · '+esc(s.label):'')+'</small></div></div>';
}
const full=s=>[s.operator,s.location,s.label].filter(Boolean).join(' · ');
const status=(tone,text)=>'<span class="status '+tone+'">'+esc(text)+'</span>';
function outcome(r){
  if(r.route==='skipped')return status('pending','Нет мобильной сети');
  if(r.ok)return status('good','Доступен · '+r.code);
  if(r.code>=400)return status('bad','Ошибка HTTP '+r.code);
  return status('bad','Не подтверждено');
}
function timing(c){
  if(!c)return 'Конфигурация ещё не получена';
  if(!c.enabled)return 'По расписанию отключено';
  if(!c.sites.length)return 'Нет сайтов для проверки';
  const map=new Map();
  c.days.forEach((v,i)=>{
    const t=v.map(m=>pad(Math.floor(m/60))+':'+pad(m%60)).join(', ');
    if(!t)return;
    const days=map.get(t)||[];
    days.push(['Пн','Вт','Ср','Чт','Пт','Сб','Вс'][i]);
    map.set(t,days);
  });
  return [...map.entries()].map(([t,ds])=>(ds.length===7?'Ежедневно':ds.join(', '))+' · '+t).join(' / ')||'Нет активных дней';
}
function deviceStatus(s){
  if(s.revoked)return status('quiet','Отключена');
  if(s.paired)return status('good','Подключена');
  return status('pending',s.expires<=board.now?'Код истёк':'Ожидает подключения');
}
function display(){
  const sims=board.sims.filter(s=>!s.revoked);
  const active=sims.filter(s=>s.paired);
  const rows=board.results,log=tab==='journal';
  byId('pageTitle').textContent=log?'Проверки':'SIM-карты';
  byId('summary').textContent=log?'Подключено SIM · '+active.length+'     /     Получено результатов · '+rows.length:
    'Расписание и сайты настраиваются на каждом телефоне';
  byId('refresh').textContent='Обновлено в '+stamp(board.now)+' МСК';
  byId('footText').textContent=log?'Время московское · Снимки хранятся 90 дней':'Список обновляется автоматически';
  byId('warnings').innerHTML=active.filter(s=>s.warning).map(s=>
    '<div><b>'+esc(full(s))+'</b> · За '+stamp(s.warning.planned,true)+' МСК нет отчёта более 30 минут. Ожидается ответ по '+s.warning.missing.length+' из '+s.config.sites.length+' адресов.</div>').join('');
  byId('dates').hidden=byId('today').hidden=byId('export').hidden=!log;
  byId('next').disabled=d.value>=today();
  byId('previous').disabled=d.value<='2000-01-01';
  byId('today').disabled=d.value===today();
  nav.querySelectorAll('button').forEach(b=>b.setAttribute('aria-current',tab===b.dataset.tab?'page':'false'));
  const box=byId('table');
  if(!sims.length&&(!log||!rows.length)){
    box.innerHTML='<div class="empty"><div class="mark">'+icon('sim')+'</div><h2>Подключите первую SIM</h2><p>Укажите оператора и локацию. Для подключения откройте QR-код камерой телефона или введите код в приложении.</p><button id="first" class="primary">'+icon('plus')+'Добавить SIM</button></div>';
    byId('first').onclick=newDevice;
  }else if(log&&!rows.length){
    box.innerHTML='<div class="empty"><div class="mark">'+icon('pulse')+'</div><h2>За этот день нет отчётов</h2><p>Здесь появятся результаты после проверки на телефоне. Состояние подключений и расписание можно посмотреть в разделе «SIM-карты».</p><button id="showSims">К SIM-картам</button></div>';
    byId('showSims').onclick=()=>switchTab('devices');
  }else if(log){
    box.innerHTML='<table class="journal"><thead><tr><th class="who">Оператор и локация</th><th class="target">Ресурс</th><th class="slot">Время, МСК</th><th class="value">Результат</th><th class="last"></th></tr></thead><tbody>'+rows.map((r,i)=>{
      let host=r.site;
      try{host=new URL(r.site).host}catch{/* Display the original address as text. */}
      return '<tr data-row="'+i+'"><td>'+name(r)+'</td><td>'+esc(host)+'</td><td>'+stamp(r.started)+'<small>'+(r.planned?'План · '+stamp(r.planned):'Вручную')+'</small></td><td>'+outcome(r)+(r.route==='skipped'?'':'<small>'+r.duration+' мс</small>')+'</td><td><button class="go clean" aria-label="Подробности проверки '+esc(host)+'">'+icon(r.shot?'photo':'arrow')+'</button></td></tr>';
    }).join('')+'</tbody></table>';
  }else{
    box.innerHTML='<table class="devices"><thead><tr><th>Оператор и локация</th><th>Расписание телефона</th><th>Состояние</th><th class="last"></th></tr></thead><tbody>'+sims.map(s=>
      '<tr data-sim="'+s.id+'"><td>'+name(s)+'</td><td>'+esc(timing(s.config))+(s.config?'<small>'+esc(s.config.zone)+'</small>':'')+'</td><td>'+deviceStatus(s)+(s.last_seen?'<small>Связь · '+stamp(s.last_seen,true)+'</small>':'')+'</td><td><button class="go clean" aria-label="Подробнее о SIM">'+icon('arrow')+'</button></td></tr>'
    ).join('')+'</tbody></table>';
  }
}
function switchTab(next){tab=next;display()}
nav.onclick=e=>{const b=e.target.closest('button');if(b)switchTab(b.dataset.tab)};
async function refresh(){
  if(keepToday)d.value=today();
  d.max=today();
  if(!d.value||!d.validity.valid)return;
  const n=++ticket;
  try{
    const reply=await request('board?date='+d.value);
    if(!reply||ticket!==n)return;
    if(board&&board.role!==reply.role&&dialog.open)dialog.close();
    board=reply;
    byId('gate').hidden=true;
    byId('content').hidden=nav.hidden=byId('account').hidden=false;
    byId('role').textContent=board.role==='owner'?'Владелец':'Рабочий аккаунт';
    byId('share').hidden=board.role!=='owner';
    byId('notice').hidden=true;
    if(invite&&board.sims.some(s=>s.id===invite.sim&&s.paired)){
      dialog.close();invite=null;tab='devices';
    }
    display();
  }catch(e){
    if(!board)gate('Не удалось получить данные. Проверьте соединение.');
    error('Нет связи с сервером. Последние данные могут устареть.');
  }
}
const line=(key,value)=>'<div class="line"><span>'+esc(key)+'</span><b>'+esc(value)+'</b></div>';
function detail(r){
  modal('Результат проверки',name(r)+'<p>'+esc(r.site)+'</p>'+outcome(r)+
    (r.ok?'':'<p>'+esc(r.detail)+'</p>')+
    line('По плану',r.planned?stamp(r.planned,true)+' МСК':'Вручную')+
    line('Проверка',stamp(r.started,true)+' МСК')+line('Получено',stamp(r.received,true)+' МСК')+
    (r.route==='mobile'?line('Сеть','Мобильная')+line('Длительность',r.duration+' мс'):'')+
    (r.shot?'<h3>Снимок страницы</h3><img class="shot" alt="Снимок проверенной страницы" src="./api/shot/'+r.sim+'/'+r.id+'">':'')+
    '<p>'+esc(!r.shot&&board.now-r.started>=90*86400000?'Срок хранения снимков истёк.':r.note)+'</p>');
}
function device(s){
  const c=s.config,owner=board.role==='owner';
  modal('SIM-карта',name(s)+deviceStatus(s)+
    (c?'<h3>Расписание</h3><p>'+esc(timing(c))+'</p>'+line('Часовой пояс',c.zone)+
    line('Снимки',c.shots?'Включены':'Выключены')+'<h3>Сайты</h3><ul>'+c.sites.map(u=>'<li>'+esc(u)+'</li>').join('')+'</ul><p>Изменения доступны только на телефоне.</p>':'')+
    (owner&&!s.paired?'<button id="renew" class="primary">Получить новый код</button>':'')+
    (owner?'<button id="revoke" class="danger">'+(s.paired?'Отключить SIM':'Отменить приглашение')+'</button>':
      s.paired?'':'<p>Если нужен новый код для этой SIM, обратитесь к владельцу.</p>'));
  if(!owner)return;
  if(!s.paired)byId('renew').onclick=e=>action(e.currentTarget,()=>issue({sim:s.id},full(s)));
  byId('revoke').onclick=()=>{
    modal(s.paired?'Отключить SIM?':'Отменить приглашение?',name(s)+'<p>Новые данные приниматься не будут. История сохранится. Для повторного подключения понадобится новый код.</p><button class="danger" id="confirm">Подтвердить</button>');
    byId('confirm').onclick=e=>action(e.currentTarget,async()=>{
      if(await request('revoke',{sim:s.id})){dialog.close();await refresh()}
    });
  };
}
byId('table').onclick=e=>{
  const tr=e.target.closest('tr');
  if(!tr)return;
  if(tr.dataset.row!==undefined)detail(board.results[Number(tr.dataset.row)]);
  else if(tr.dataset.sim)device(board.sims.find(s=>s.id===Number(tr.dataset.sim)));
};
function newDevice(){
  modal('Добавить SIM','<form id="add"><label>Оператор<input name="operator" placeholder="Например, МТС" required maxlength="60"></label><label>Локация<input name="location" placeholder="Москва" required maxlength="100"></label><label>Метка <span class="minor">· необязательно</span><input name="label" placeholder="Сергей или телефон № 1" maxlength="80"></label><p>Выберите на телефоне эту SIM для мобильного интернета. Сайты и часы проверок останутся под управлением владельца.</p><button class="primary">Получить QR-код</button></form>');
  byId('add').onsubmit=e=>{
    e.preventDefault();
    const data=Object.fromEntries(new FormData(e.target));
    if(!data.operator.trim()||!data.location.trim())return error('Заполните оператора и локацию.');
    action(e.target.querySelector('button'),()=>issue(data,full(data)));
  };
}
async function issue(data,title){
  const reply=await request('invite',data);
  if(!reply)return;
  tab='devices';
  if(!dialog.open){await refresh();return}
  invite=reply;
  modal('Подключение SIM','<div class="qr"><h3>'+esc(title)+'</h3><p>Одноразовый код · до '+stamp(reply.expires)+' МСК</p><img src="'+reply.qr+'" alt="QR-код для привязки SIM"></div><div class="pair-code"><strong>'+reply.code+'</strong><button id="copy">Копировать код</button></div><p>Откройте QR-код камерой телефона или введите код в «Расписание → Общий мониторинг». Подтвердите подключение в приложении версии 1.5 или новее.</p><button id="copyPair">Скопировать ссылку для привязки SIM</button>');
  const copy=(el,text)=>el.onclick=async()=>{try{await navigator.clipboard.writeText(text);el.textContent='Скопировано'}catch{error('Скопируйте 12 знаков кода вручную.')}};
  copy(byId('copy'),reply.code);copy(byId('copyPair'),reply.link);
  await refresh();
}
byId('new').onclick=newDevice;
function changePassword(username,link){
  const owner=username==='owner';
  modal(owner?'Пароль владельца':'Пароль рабочего аккаунта',
    '<form id="changePassword" method="post" action="./api/password">'+
    '<label>Логин<input name="username" autocomplete="username" readonly value="'+username+'"></label>'+
    '<label>Новый пароль<input type="password" name="password" autocomplete="new-password" minlength="12" maxlength="128" required placeholder="От 12 до 128 знаков"></label>'+
    '<label>Повторите пароль<input type="password" name="repeat" autocomplete="new-password" minlength="12" maxlength="128" required></label>'+
    '<p>'+(owner?'Остальные сеансы владельца завершатся. Личная ссылка останется действительной.':
      'Рабочие сеансы завершатся. Для входа по-прежнему подойдёт рабочая ссылка.')+'</p>'+
    '<div class="actions"><button type="button" id="back">Отмена</button><button type="submit" class="primary">Сохранить</button></div></form>');
  byId('back').onclick=()=>showTeam(link);
  byId('changePassword').onsubmit=e=>{
    e.preventDefault();
    const form=e.target,password=form.elements.password.value;
    if(!password.trim()||[...password].length<12)return error('Укажите пароль длиной от 12 до 128 знаков.');
    if(password!==form.elements.repeat.value)return error('Пароли не совпадают.');
    action(form.querySelector('[type=submit]'),async()=>{
      if(await request('password',{username,password})&&form.isConnected){
        showTeam(link,owner?'Пароль владельца изменён.':'Пароль рабочего аккаунта изменён.');
      }
    });
  };
}
function showTeam(link,message=''){
  modal('Доступ',
    (message?'<strong role="status">'+esc(message)+'</strong>':'')+
    '<div class="login-row"><div><h3>Владелец</h3><small>owner</small></div><button id="ownerPassword" aria-label="Сменить пароль владельца">Сменить пароль</button></div>'+
    '<div class="login-row separate"><div><h3>Рабочий аккаунт</h3><small>work</small></div><button id="workPassword" aria-label="Сменить пароль рабочего аккаунта">Сменить пароль</button></div>'+
    '<p>В рабочем аккаунте можно смотреть отчёты и снимки, скачивать Excel и добавлять SIM. Отключать SIM может только владелец.</p>'+
    '<label>Быстрый вход в рабочий аккаунт<input id="shareLink" readonly></label>'+
    '<button class="primary" id="copyTeam" aria-live="polite">'+icon('link')+'Скопировать ссылку</button>'+
    '<div id="shareOptions"><p>Любой, у кого есть ссылка, сможет войти без пароля.</p>'+
    '<button class="clean" id="rotate">Заменить ссылку</button></div>');
  byId('ownerPassword').onclick=()=>changePassword('owner',link);
  byId('workPassword').onclick=()=>changePassword('work',link);
  const input=byId('shareLink');
  input.value=link;
  input.onclick=()=>input.select();
  byId('copyTeam').onclick=async e=>{
    const btn=e.currentTarget;
    try{await navigator.clipboard.writeText(link);btn.textContent='Ссылка скопирована'}
    catch{input.select();error('Ссылка выделена. Скопируйте её вручную.')}
  };
  byId('rotate').onclick=()=>{
    modal('Заменить рабочую ссылку?',
      '<p>Старая ссылка перестанет работать, рабочие сеансы завершатся. Пароль не изменится. Телефоны продолжат отправлять отчёты.</p>'+
      '<div class="actions"><button id="back">Отмена</button><button class="danger" id="replace">Заменить ссылку</button></div>');
    byId('back').onclick=()=>showTeam(link);
    byId('replace').onclick=e=>action(e.currentTarget,()=>teamLink(true));
  };
}
async function teamLink(rotate){
  const reply=await request('team',{rotate});
  if(reply&&board?.role==='owner'&&(!rotate||byId('replace')))showTeam(reply.link,rotate?'Новая ссылка готова. Старая больше не действует.':'');
}
byId('share').onclick=e=>action(e.currentTarget,()=>teamLink(false));
byId('export').onclick=()=>{
  modal('Отчёт Excel','<form id="period"><label>С какой даты<input type="date" name="date" min="2000-01-01" max="'+today()+'" value="'+d.value+'" required></label><label>По какую дату<input type="date" name="end" min="2000-01-01" max="'+today()+'" value="'+d.value+'" required></label><p>Все SIM за выбранные дни по московскому времени. В файле указаны время телефона и часовой пояс.</p><button class="primary">Скачать .xlsx</button></form>');
  byId('period').onsubmit=e=>{
    e.preventDefault();
    const args=new URLSearchParams(new FormData(e.target));
    if(args.get('date')>args.get('end'))return error('Дата начала позже даты окончания.');
    location.assign('./api/export?'+args);dialog.close();
  };
};
d.onchange=()=>{keepToday=d.value===today();refresh()};
byId('next').onclick=()=>{d.stepUp();d.onchange()};
byId('previous').onclick=()=>{d.stepDown();d.onchange()};
byId('today').onclick=()=>{keepToday=true;refresh()};
byId('reload').onclick=refresh;
byId('leave').onclick=e=>action(e.currentTarget,async()=>{
  if(await request('logout',{}))gate('Вы вышли из аккаунта.');
});
function revealPassword(visible){
  byId('password').type=visible?'text':'password';
  byId('reveal').setAttribute('aria-pressed',String(visible));
  byId('reveal').setAttribute('aria-label',visible?'Скрыть пароль':'Показать пароль');
}
byId('reveal').onclick=()=>revealPassword(byId('password').type==='password');
async function login(params){
  const team=params.get('team'),key=params.get('key');
  if(!team&&!key)throw Error('Для входа нужна ссылка на таблицу.');
  if(await request('login',team?{team}:{key}))await refresh();
}
byId('enter').onsubmit=e=>{
  e.preventDefault();
  const form=e.target;
  const username=form.elements.username.value.trim();
  if(!username)return form.elements.username.focus();
  action(form.querySelector('[type=submit]'),async()=>{
    if(await request('login',{username,password:form.elements.password.value})){
      await refresh();
      form.reset();
      revealPassword(false);
    }
  });
};
async function start(){
  const code=fragment.get('pair');
  if(code&&/^[A-Z2-9]{12}$/.test(code)){
    byId('gate').hidden=true;
    byId('pairing').hidden=false;
    byId('deep').href='sitewatch://pair?code='+code;
    byId('manual').textContent=code;
    return;
  }
  if(fragment.has('key')||fragment.has('team')){
    try{await login(fragment)}catch{gate('Вход недоступен. Откройте ссылку повторно.')}
    finally{fragment.delete('key');fragment.delete('team')}
  }else await refresh();
  setInterval(()=>{if(board&&!document.hidden)refresh()},20000);
  document.addEventListener('visibilitychange',()=>{if(board&&!document.hidden)refresh()});
}
start();
