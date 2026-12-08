'use strict';
const $ = id => document.getElementById(id);
const bridge = window.CaptureApp;
const demo = !bridge;
const dualLive = 'live_imu_ppg';
const initial = {ring:demo?'02:00:00:00:00:01':'',polar:demo?'02:00:00:00:00:02':'',mode:'both',ringTransport:dualLive,participant:'',sport:'试采',ringTargetHz:200};
const blank = {phase:'idle',elapsedSec:0,ringConnected:false,polarConnected:false,imu:0,ppg:0,ecgSamples:0,hr:null,rrMs:null,wave:[],history:[],marker:'',message:''};
let uploadFolder = '未配置云盘目录';
const cloudRequests = new Map();
const tabScroll = {capture:0, history:0};
let sheetOpener = null;
let config = Object.assign({}, initial), state = Object.assign({},blank), tab = 'capture', sheetType = '', pendingMs = 0, toastTimer = null, scanTimer = null;
let archive = [], demoStart = 0, demoBase = 0, demoActive = false, demoMarked = '', demoMode = 'both', demoId = '', demoSessionCfg={}, nativeStateError='';
const path = {
    sliders:'M3 6H10 M14 6H21 M3 17H7 M11 17H21 M10 3V9 M7 14V20',
    pulse:'M2 13H6L9 5L13 20L16 10L18 13H22',
    history:'M6 5H18 Q20 5 20 7V20H6 Q4 20 4 18V7 Q4 5 6 5 M8 10H16 M8 14H14 M8 3V7 M16 3V7',
    right:'M9 5L15 12L9 19', close:'M6 6L18 18 M18 6L6 18',
    form:'M6 5H15L18 8V20H6Z M8 10H15 M8 14H15',
    play:'M7 4L20 12L7 20Z', stop:'M6 6H18V18H6Z', flag:'M5 21V4 M5 5Q9 3 12 5T20 5V13Q16 15 12 13T5 13',
    rest:'M5 17H19 M8 6V14 M15 6V14', download:'M12 3V15 M7 10L12 15L17 10 M4 16V20H20V16'};
function icons(root=document){
    root.querySelectorAll('[data-icon]').forEach(el=>{
        if(el.firstChild) return;
        const c=document.createElement('canvas');c.className='ic';c.width=48;c.height=48;c.setAttribute('aria-hidden','true');el.append(c);
        const ctx=c.getContext('2d');ctx.scale(2,2);ctx.lineWidth=1.8;ctx.lineJoin='round';ctx.lineCap='round';ctx.strokeStyle=getComputedStyle(el).color;
        const p=new Path2D(path[el.dataset.icon]);if(['play','stop'].includes(el.dataset.icon)){ctx.fillStyle=ctx.strokeStyle;ctx.fill(p)}else ctx.stroke(p);
    });
}
function label(node,text){if(node.textContent!==text)node.textContent=text}
function make(tag,cls,txt){const el=document.createElement(tag);if(cls)el.className=cls;if(txt!==undefined)el.textContent=txt;return el}
function glyph(name){const el=make('span');el.dataset.icon=name;return el}
function button(txt,cls,action,icon){const el=make('button',cls);if(icon)el.append(glyph(icon));el.append(document.createTextNode(txt));el.onclick=action;return el}
function valueOrDash(v){return Number.isFinite(v)?String(Math.round(v)):'—'}
function timer(n){const t=Math.max(0,Math.floor(Number(n)||0)),h=Math.floor(t/3600),m=Math.floor(t%3600/60),s=t%60;return(h?String(h)+':':'')+String(m).padStart(2,'0')+':'+String(s).padStart(2,'0')}
function toast(text){const el=$('toast');el.hidden=false;el.textContent=text;clearTimeout(toastTimer);toastTimer=setTimeout(()=>el.hidden=true,3400)}
window.captureNotice=text=>{pendingMs=0;toast(text);paint()};
if(!demo){try{
    const saved=JSON.parse(bridge.config());
    if(saved.uploadFolder)uploadFolder=saved.uploadFolder;
    for(const key of Object.keys(initial))if(Object.prototype.hasOwnProperty.call(saved,key))config[key]=saved[key];
    if(config.mode==='both'&&config.ringTargetHz===200)config.ringTransport=dualLive;
    else if(config.ringTransport===dualLive)config.ringTransport='offline';
}catch(e){nativeStateError='读取已保存的设置失败'}}
else $('localTag').lastChild.nodeValue=' 交互预览';
function save(){if(!demo)bridge.save(JSON.stringify(config))}
const phaseText={idle:'待开始',starting:'正在连接',recording:'采集中',stopping:'正在收尾',complete:'已完成',partial:'数据待核查',error:'采集异常'};
function working(){return ['starting','recording','stopping'].includes(state.phase)}
function isLiveRing(session){return session.mode==='ring'&&session.ringTransport==='live-imu'}
function isDualLive(session){return session.mode==='both'&&session.ringTransport===dualLive}
function modeName(m,transport){
    if(m==='ring'&&transport==='live-imu')return '仅戒指 · 在线六轴 IMU';
    if(m==='both'&&transport===dualLive)return '双设备在线采集';
    return({both:'双设备采集',ring:'仅 R1 戒指',h10:'仅 Polar H10'})[m]||'双设备采集';
}
function projectedWave(){const vals=[];for(let i=0;i<240;i++){
    const t=(i+10)%60, peak=(pos,w,amp)=>amp*Math.exp(-Math.pow((t-pos)/w,2));
    vals.push(peak(25,1.2,790)-peak(23,1.0,155)-peak(28,1.4,205)+peak(12,3,75)+peak(39,4.5,152)+12*Math.sin(i*.22));}return vals}
const sampleWave=demo?projectedWave():[];
const shakePromptFields={opening:'shakeOpenPromptNs',reconnect:'shakeReconnectPromptNs',closing:'shakeClosePromptNs'};
function beginDemo(offset=0){demoActive=true;demoMarked=offset?'运动':'';demoMode=config.mode;demoStart=Date.now();demoBase=offset;demoId='preview-'+Date.now();demoSessionCfg=Object.assign({},config);state=Object.assign({},blank,{phase:'recording',session:demoId,mode:demoMode,ringTransport:config.ringTransport,history:archive});
    if(demoMode==='both')Object.assign(state,{phase:offset?'recording':'starting',shakeProtocol:1,shakeStage:offset?'active':'opening',shakeAttempt:1,shakeReady:true});
    tickDemo()}
function tickDemo(){if(!demoActive)return;
    const elapsed=demoBase+Math.floor((Date.now()-demoStart)/1000),r=demoMode!=='h10',h=demoMode!=='ring';
    const ringHz=demoSessionCfg.ringTargetHz||200;
    Object.assign(state,{elapsedSec:elapsed,ringConnected:r,polarConnected:h,ringImuHz:ringHz,imu:r?elapsed*ringHz:0,ppg:r&&!isLiveRing(demoSessionCfg)?elapsed*25:0,ecgSamples:h?elapsed*130:0,polarAccHz:h?200:0,accSamples:h?elapsed*200:0,
        hr:h?128:null,rrMs:h?469:null,wave:h?sampleWave:[],marker:demoMarked,participant:demoSessionCfg.participant,sport:demoSessionCfg.sport});
    const promptField=shakePromptFields[state.shakeStage];
    if(promptField){
        const at=state[promptField];
        const age=at?(Date.now()-at)/1000:0;state.shakeExpired=age>30;state.shakeCanConfirm=age>=3&&age<=30;
    }
}
function act(action,data={}){
    if((action.startsWith('shake')||action==='stop')&&!currentShake(data))return;
    if(!demo){if(action==='start')pendingMs=Date.now()+3000;bridge.act(action,JSON.stringify(data));paint();return}
    if(action==='start')beginDemo();
    const promptField=shakePromptFields[state.shakeStage];
    if(action==='shakeShown'&&promptField&&!state[promptField])state[promptField]=Date.now();
    if(action==='shakeRetry'&&promptField){state[promptField]=0;state.shakeAttempt++;state.shakeExpired=false;state.shakeCanConfirm=false}
    if(action==='shakeDone'&&state.shakeStage==='opening'){state.shakeStage='active';state.phase='recording';demoBase=0;demoStart=Date.now()}
    else if((action==='shakeDone'||action==='shakeSkip')&&state.shakeStage==='reconnect')state.shakeStage='active';
    else if(action==='shakeDone'&&state.shakeStage==='closing'){state.shakeStage='finishing';setTimeout(()=>act('finishDemo'),1200)}
    if(action==='stop'&&state.shakeProtocol&&!deviceLossMessage()&&!state.ringEnded){
        if(state.shakeStage==='active'||state.shakeStage==='reconnect'){
            state.shakeStage='closing';state.shakeAttempt++;state.shakeExpired=false;state.shakeCanConfirm=false;
        }
    }
    else if(action==='stop'||action==='finishDemo'||action==='shakeAbort'){demoActive=false;const row={id:demoId,time:Date.now(),participant:demoSessionCfg.participant,sport:demoSessionCfg.sport,
        mode:demoMode,ringTransport:demoSessionCfg.ringTransport,phase:'complete',elapsedSec:state.elapsedSec};archive.unshift(row);Object.assign(state,{phase:'complete',history:archive,ringConnected:false,polarConnected:false,wave:[],message:'演示记录已结束'});}
    if(action==='mark'){demoMarked=data.label;state.marker=data.label;toast('已标记'+data.label+'（演示）')}
    if(['export','exportRaw','exportDeviceClock'].includes(action))toast('安装后将导出 ZIP 到手机下载目录');
    if(action==='recover')toast('预览不连接设备');
    if(action==='upload'||action==='cancelUpload'){
        const row=archive.find(s=>s.id===data.session);
        if(row)row.upload={state:action==='upload'?'queued':'none',message:'预览模式'};
    }
    if(action==='delete' && !working()){
        archive=archive.filter(row=>row.id!==data.session);
        if(state.session===data.session)state=Object.assign({},blank);
        state.history=archive;toast('已删除本机记录');
    }
    if(action==='probe')toast('连接测试需使用安卓手机；预览不会操作设备');
    paint();
}
function drawWave(){
    const c=$('trace');if(!c.clientWidth)return;const ratio=window.devicePixelRatio||1,w=c.clientWidth,h=c.clientHeight;
    if(c.width!==Math.round(w*ratio)||c.height!==Math.round(h*ratio)){c.width=Math.round(w*ratio);c.height=Math.round(h*ratio)}
    const ctx=c.getContext('2d');ctx.setTransform(ratio,0,0,ratio,0,0);ctx.clearRect(0,0,w,h);
    const values=state.polarConnected&&Array.isArray(state.wave)?state.wave.slice(-390):[];
    const valid=values.filter(Number.isFinite);$('noTrace').hidden=valid.length>1;
    if(valid.length<2)return;
    const lo=Math.min(...valid),hi=Math.max(...valid),range=Math.max(100,hi-lo),mid=(hi+lo)/2;
    ctx.strokeStyle='#d4f58c';ctx.lineWidth=1.7;ctx.lineJoin='round';ctx.lineCap='round';ctx.beginPath();let connected=false;
    values.forEach((v,i)=>{if(!Number.isFinite(v)){connected=false;return}const x=i*(w-2)/(values.length-1)+1,y=h/2-(v-mid)/range*(h-8);if(connected)ctx.lineTo(x,y);else ctx.moveTo(x,y);connected=true});ctx.stroke();
}
let actionKey='',historyKey='',shakeKey='',announcedShake='',lastShownPing=0;
function shakeArgs(){return {session:state.session,step:state.shakeStage,attempt:state.shakeAttempt||0}}
function currentShake(args){return args.session===state.session&&args.step===state.shakeStage&&args.attempt===(state.shakeAttempt||0)}
function deviceLossMessage(){
    if(!working()||state.phase==='stopping')return '';
    const ring=state.mode!=='h10'&&state.ringDisconnected,polar=state.mode!=='ring'&&state.polarDisconnected;
    if(ring&&polar)return '戒指和 H10 都已断连。会话保持开启，可等待重连或结束并保存。';
    if(ring||polar){
        const other=ring?state.polarConnected:(state.ringConnected&&state.ringRecording);
        return (ring?'戒指':'H10')+'已断连。'+(state.mode==='both'&&other?(ring?'H10':'戒指')+'仍在采集。':'')+'可等待重连或结束并保存。';
    }
    return '';
}
function drawShake(){
    const g=state.shakeStage, panel=$('shakePanel'),newSession=state.shakeProtocol===1&&working()&&state.phase!=='stopping';
    const promptField=shakePromptFields[g];
    panel.hidden=!newSession||(!promptField&&g!=='waiting'&&g!=='finishing');
    if(panel.hidden){shakeKey='';return}
    const args=shakeArgs(),id=state.session+'/'+g+'/'+args.attempt;
    const loss=deviceLossMessage(),ringEnded=Boolean(state.ringEnded),ready=Boolean(state.shakeReady)&&!loss&&!ringEnded,expired=Boolean(state.shakeExpired);
    if(announcedShake!==id&&document.visibilityState==='visible'&&(g!=='reconnect'||ready)){
        announcedShake=id;lastShownPing=0;
        if(sheetType)closeSheet();
        if(tab!=='capture')go('capture');
        panel.scrollIntoView({block:'start'});
    }
    const shown=Boolean(promptField&&state[promptField]);
    const key=[id,ready,expired,shown,state.shakeCanConfirm,loss,ringEnded].join('|');
    if(key!==shakeKey){
        shakeKey=key;
        label($('shakeTitle'),({waiting:'等待双设备采样',opening:'起始抖动',reconnect:'重连后抖动',closing:'结束抖动',finishing:'正在收齐末尾数据'})[g]);
        label($('shakeInstruction'),g==='finishing'?'正在保存已采到的数据。':ringEnded?'戒指已停止录制，可结束并保存本场已采数据。':loss?'两路恢复采样后可继续抖动校准。':g==='waiting'?'戴好戒指和胸带。两台设备开始记录后，请按这里的提示完成动作。':
            !ready?'请保持胸带贴肤、设备靠近手机。确认两路都在采集后会显示动作指引。':
            expired?'这次动作的确认窗口已过，请重新做一次。':
            '用戴戒指的手轻握胸带正面的塑料模块。静止 1 秒，将手和模块一起轻抖两下，停约 1 秒，再轻抖一下。静止 1 秒后立即点下方按钮。');
        const box=$('shakeButtons');box.textContent='';
        if(promptField&&ready){
            const b=button(expired?'重新做本次抖动':'已完成抖动','primary',()=>act(expired?'shakeRetry':'shakeDone',args));
            b.disabled=!expired&&(!shown||!state.shakeCanConfirm);box.append(b);
        }
        if(g!=='finishing'&&(loss||ringEnded))box.append(button('结束并保存','stop',()=>act('stop',args)));
        else if(g==='reconnect')box.append(button('跳过本次抖动','secondary',()=>act('shakeSkip',args)));
        else if(g!=='finishing')box.append(button(g==='waiting'?'取消本次采集':'无法完成此动作','secondary',()=>abortShakeSheet(args)));
    }
    if(promptField&&ready&&!shown&&!sheetType&&tab==='capture'&&document.visibilityState==='visible'&&Date.now()-lastShownPing>1300){
        requestAnimationFrame(()=>{
            if(!currentShake(args)||panel.hidden||!state.shakeReady||deviceLossMessage()||state.ringEnded||state[promptField]||
                sheetType||tab!=='capture'||document.visibilityState!=='visible'||Date.now()-lastShownPing<=1300)return;
            const instruction=$('shakeInstruction'),rect=instruction.getBoundingClientRect();
            if(document.elementFromPoint(rect.left+rect.width/2,rect.top+rect.height/2)!==instruction)return;
            lastShownPing=Date.now();act('shakeShown',args);
        });
    }
}
function abortShakeSheet(args){
    const f=make('div','fields'),body=openSheet('abortShake','结束并保留本机原始记录？');
    f.append(make('p','advice','本场抖动校准未完成，可在记录页导出原始数据。'),
        button('返回采集','primary',closeSheet),
        button('结束并保留原始记录','stop',()=>{closeSheet();act('shakeAbort',args)}));
    body.append(f);
}
function paint(){
    const busy=working(),live=state.phase==='recording',phase=state.phase||'idle',mode=busy?(state.mode||config.mode):config.mode;
    const selection=busy?state:config,liveRing=isLiveRing(selection);
    $('capturePage').hidden=tab!=='capture';$('historyPage').hidden=tab!=='history';
    $('navCapture').classList.toggle('selected',tab==='capture');$('navHistory').classList.toggle('selected',tab==='history');
    label($('modeLabel'),modeName(mode,selection.ringTransport));label($('clock'),timer(state.elapsedSec));
    $('polarMonitor').hidden=liveRing;$('ringLiveMonitor').hidden=!liveRing;$('polarRow').hidden=liveRing;
    const loss=deviceLossMessage(),awaiting=loss&&!state.ringConnected&&!state.polarConnected;
    $('phaseBadge').classList.toggle('live',live&&!awaiting);$('phaseBadge').lastChild.nodeValue=awaiting?'等待重连':(phaseText[phase]||phase);
    label($('deviceCount'),'已选 '+(mode==='both'?2:1)+' 台');
    for(const [kind,included,connected] of [['ring',mode!=='h10',state.ringConnected],['polar',mode!=='ring',state.polarConnected]]){
        const storedRing=!liveRing&&!isDualLive(selection);
        const probed=kind==='ring'&&storedRing&&!busy&&state.probeActive!==undefined;
        const ended=kind==='ring'&&storedRing&&state.ringEnded&&(busy||state.ring===config.ring);
        const el=$(kind+'State');label(el,!included?'未启用':ended?(state.ringStorageFull?'存储已满 · 已停录':state.ringEndedEarly?'已提前停录':'已停录'):busy&&state[kind+'Disconnected']?'已断连':probed?'已读状态':connected?'已连接':'待连接');
        el.className='devstate'+(ended?' off':included&&connected?' live':!included?' off':'');
    }
    const showCounts=state.session&&phase!=='idle'&&phase!=='error'&&state.mode===mode&&isLiveRing(state)===liveRing&&isDualLive(state)===isDualLive(selection)
        &&(busy||mode==='h10'||state.ring===config.ring||demo);
    if(liveRing){
        const gaps=showCounts?Number(state.ringLiveGaps||0):0;
        label($('ringSub'),(showCounts?'六轴 IMU':'六轴 IMU · 目标 200 Hz')+' · 手机接收'+(gaps?' · 数据中断 '+gaps+' 处':''));
        label($('ringLiveSamples'),Number(showCounts?state.imu||0:0).toLocaleString());
        label($('ringLiveRate'),showCounts&&state.ringImuHz===200?'200':'—');
    }else if(isDualLive(selection)){
        const measured=showCounts&&state.ringImuHz===200;
        const counters=showCounts?' · IMU '+Number(state.imu||0).toLocaleString()+' 点 · PPG '+Number(state.ppg||0).toLocaleString()+' 点':' · 绿光 PPG 25 Hz';
        label($('ringSub'),(measured?'IMU 200 Hz':'目标 IMU 200 Hz')+counters);
    }else{
        const ringLabel=state.ringImuHz&&!isLiveRing(state)&&!isDualLive(state)&&(busy||state.ring===config.ring)?'IMU '+state.ringImuHz+' Hz':'目标 IMU '+config.ringTargetHz+' Hz';
        label($('ringSub'),showCounts&&mode!=='h10'?(state.ringImuHz?'IMU '+state.ringImuHz+' Hz':'IMU')+' · '+Number(state.imu||0).toLocaleString()+' 帧 · PPG '+Number(state.ppg||0).toLocaleString()+' 点':ringLabel+' · PPG 25 Hz');
    }
    const polarCounts=(state.polarAccHz?'加速度 '+Number(state.accSamples||0).toLocaleString()+' 点 · ':'')+'ECG '+Number(state.ecgSamples||0).toLocaleString()+' 点';
    label($('polarSub'),showCounts&&mode!=='ring'?polarCounts:'加速度 200 Hz · ECG 130 Hz · HR / RR');
    label($('noTrace'),mode==='ring'?'本场仅采集戒指':live&&!state.polarConnected?'H10 暂无连接':'等待 H10 心电信号');
    label($('hr'),valueOrDash(state.polarConnected?state.hr:null));label($('rr'),valueOrDash(state.polarConnected?state.rrMs:null));
    label($('sessionTitle'),(busy&&state.sport)||config.sport||'试采');
    const id=(busy&&state.participant)||config.participant;label($('participantText'),id?'受试编号 '+id:'未填写受试编号');
    $('setupButton').disabled=busy||('idle'===phase&&Date.now()<pendingMs);
    $('sessionRow').disabled=busy;$('ringRow').disabled=busy;$('polarRow').disabled=busy;
    const statusMessage=['正在采集','可以开始采集','正在连接所选设备'].includes(state.message)?'':state.message;
    const warnings=[loss,nativeStateError,state.ringIssue,state.polarIssue].filter(Boolean);
    const msg=[...warnings,statusMessage].filter(Boolean).filter((s,i,a)=>a.indexOf(s)===i).join(' · ');
    $('issues').hidden=!msg;$('issues').classList.toggle('info',!warnings.length&&phase!=='error'&&phase!=='partial');label($('issues'),msg);
    const guided=state.shakeProtocol===1;
    const key=[state.session,phase,state.marker,Date.now()<pendingMs,mode,state.shakeStage,state.shakeAttempt,loss,state.ringEnded].join('|');
    if(key!==actionKey){
        actionKey=key;const box=$('actions');box.textContent='';
        if(live&&(!guided||state.shakeStage==='active')){const marks=make('div','marks');for(const [name,ico] of [['运动','flag'],['休息','rest']]){
            const cur=state.marker===name;const b=button((cur?'已标记':'标记')+name,'mark'+(cur?' active':''),()=>act('mark',{label:name}),ico);b.disabled=cur;marks.append(b)}box.append(marks);}
        if(busy){if(!guided||phase==='stopping'||state.shakeStage==='active'||(state.shakeStage==='reconnect'&&!loss&&!state.ringEnded)){
            const args=shakeArgs();
            const b=button(phase==='stopping'?'正在结束与保存…':loss?'结束并保存':phase==='starting'?'取消本次采集':'结束采集','stop',
                guided||loss?()=>act('stop',args):stopSheet,'stop');b.disabled=phase==='stopping';box.append(b)}}
        else{const b=button(Date.now()<pendingMs?'正在启动…':'开始采集','primary',()=>act('start',config),'play');b.disabled=Date.now()<pendingMs;box.append(b)}
        icons(box);
    }
    drawShake();drawWave();if(tab==='history' && !sheetType)renderHistory();
}
function renderHistory(){
    const list=Array.isArray(state.history)?state.history:[];
    for(const [id, request] of cloudRequests){
        const row=list.find(s=>s.id===id);
        if(!row||uploadState(row)!==request.previous||Date.now()>=request.until)cloudRequests.delete(id);
    }
    const key=JSON.stringify(list)+'/'+working()+'/'+Array.from(cloudRequests.keys()).join(',');
    if(key===historyKey)return;historyKey=key;label($('recordCount'),list.length+' 场');
    const el=$('historyList');el.textContent='';
    if(!list.length){const empty=make('section','empty');empty.append(glyph('history'),make('h3','','暂无记录'),make('p','','结束一次采集后，可在这里查看和导出数据。'));el.append(empty);icons(empty);return}
    list.forEach(s=>{
        const item=make('section','historyCard'),heading=make('header');heading.append(make('strong','',s.sport||'试采'),make('small','',phaseText[s.phase]||s.phase||'已保存'));item.append(heading);
        const when=typeof s.time==='number'?new Date(s.time).toLocaleString('zh-CN',{hour12:false}):(s.time||'');
        item.append(make('p','',[s.participant?'受试 '+s.participant:'未填编号',modeName(s.mode,s.ringTransport),when].filter(Boolean).join(' · ')));
        if(s.message)item.append(make('p','',s.message));
        const stage=uploadState(s), locked=working()||cloudRequests.has(s.id)||uploadBusy(stage);
        const status=cloudStatus(s,stage);
        if(status)item.append(status);
        const joint=s.mode!=='ring'&&s.mode!=='h10';
        const captureBusy=working()||cloudRequests.has(s.id);
        const row=make('div','rowBtns'),exp=button(joint?'导出共同区间':'导出 ZIP','',()=>act('export',{session:s.id}));
        exp.disabled=s.shakeProtocol===1?(captureBusy||stage==='preparing'):locked;row.append(exp);
        if(joint&&s.shakeProtocol===1&&!s.alignmentClock){
            const replay=button('按设备时钟导出','',()=>act('exportDeviceClock',{session:s.id}));
            replay.disabled=captureBusy||stage==='preparing';row.append(replay);
        }
        if(stage==='queued'||stage==='retrying'){
            const cancel=button('取消排队','',()=>sendCloudAction(s,'cancelUpload'));
            cancel.disabled=cloudRequests.has(s.id);row.append(cancel);
        }else if(!['uploaded','uploading','preparing'].includes(stage)&&(s.shakeProtocol!==1||['failed','alignment_failed'].includes(stage)||(stage==='none'&&s.upload&&s.upload.message))){
            let uploadLabel=stage==='failed'?'重试上传':'上传到云盘';
            if(stage==='alignment_failed')uploadLabel='重新校准并上传';
            if(s.upload&&s.upload.pairingFailed)uploadLabel=stage==='failed'?'重试上传原始包':'上传原始包';
            const upload=button(uploadLabel,'uploadRecord',
                ()=>s.shakeProtocol===1?sendCloudAction(s,'upload'):uploadSheet(s,when));
            upload.disabled=locked;row.append(upload);
        }
        if(s.phase==='partial'&&s.mode!=='h10'&&!isLiveRing(s)&&s.ringRecoverable!==false){const retry=button('重试戒指下载','',()=>act('recover',{session:s.id}));retry.disabled=locked;row.append(retry)}
        if(joint){const raw=button('导出原始 ZIP','',()=>act('exportRaw',{session:s.id}));raw.disabled=s.shakeProtocol===1?captureBusy:locked;row.append(raw)}
        const remove=button('删除记录','removeRecord',()=>deleteSheet(s,when));remove.disabled=locked;row.append(remove);
        item.append(row);el.append(item);
    });
}
function uploadState(s){return s.upload&&s.upload.state||'none'}
function uploadBusy(stage){return ['preparing','queued','retrying','uploading'].includes(stage)}
function cloudStatus(s,stage){
    const request=cloudRequests.get(s.id);
    const data=s.upload||{};
    const unpaired=data.pairingFailed===true;
    if(request){
        const action=request.action==='upload'?(unpaired?'正在将原始包加入上传队列':'正在加入上传队列'):
            (unpaired?'正在取消原始包排队':'正在取消排队');
        return make('p','uploadStatus',(unpaired?'自动配对失败 · ':'')+action+'…');
    }
    const titles=unpaired?{none:'原始包已取消排队',queued:'原始包已排队，联网后上传',retrying:'原始包等待重试',uploading:'正在上传原始包',uploaded:'原始包已上传到清华云盘',failed:'原始包上传失败'}:
        {preparing:'正在匹配抖动并裁剪',alignment_failed:'校准待核查，原始记录已保存在手机',queued:'已排队，联网后上传',retrying:'等待自动重试',uploading:'正在上传',uploaded:'已上传到清华云盘',failed:'上传失败'};
    if(!titles[stage])return data.message?make('p','uploadStatus',data.message):null;
    const box=make('div','uploadStatus '+stage);
    let title=(unpaired?'自动配对失败 · ':'')+titles[stage];
    if(stage==='uploading'&&data.progress>0)title+=' · '+Math.min(100,Math.floor(data.progress))+'%';
    box.append(make('span','',title));
    if(unpaired&&data.pairingReason)box.append(make('small','',data.pairingReason));
    const detail=stage==='uploaded'?data.remoteName:(!unpaired||stage==='failed'?data.message:'');
    if(detail&&detail!==title)box.append(make('small','',detail));
    if(stage==='alignment_failed')box.append(make('small','','重新校准成功后上传共同区间。若抖动仍无法配对，将上传标注了失败原因的原始包。'));
    return box;
}
function sendCloudAction(row, action){
    const s=(state.history||[]).find(item=>item.id===row.id);
    if(!s||cloudRequests.has(s.id))return;
    const stage=uploadState(s);
    if(action==='upload'&&(working()||!['none','failed','alignment_failed'].includes(stage)))return;
    if(action==='cancelUpload'&&!['queued','retrying'].includes(stage))return;
    cloudRequests.set(s.id,{action,previous:stage,until:Date.now()+4000});
    act(action,{session:s.id});
}
function uploadSheet(s,when){
    if(working()||cloudRequests.has(s.id)||!['none','failed'].includes(uploadState(s)))return;
    const f=make('div','fields'),body=openSheet('upload','上传这场采集到清华云盘？');
    const polarChannels=s.polarAccHz?'H10 加速度、心电、心率和 RR 间期':'H10 心电、心率和 RR 间期';
    const channels=isLiveRing(s)?'戒指六轴 IMU':s.mode==='ring'?'戒指 IMU、PPG':polarChannels;
    f.append(make('strong','',[s.sport||'试采',s.participant,when].filter(Boolean).join(' · ')),
        make('p','advice',s.mode==='ring'||s.mode==='h10'?'手机将把本场已保存的'+channels+'、会话信息和标记打包为 ZIP，联网后上传。':
            '手机会保留戒指 IMU、PPG 和 H10 '+(s.polarAccHz?'加速度、心电':'心电')+'同时有数据的区间，连同区间内收到的心率、RR 间期及运动标记上传。原始记录保存在手机上。'),
        make('div','cloudDestination','目标目录：'+uploadFolder),
        make('p','advice','这是共享目录，持有分享链接的人可能查看或下载上传的记录。'));
    if(s.phase==='partial')f.append(make('p','advice','这场记录不完整，上传包仅包含目前已保存在手机上的数据。'));
    f.append(button('确认上传','primary',()=>{closeSheet();sendCloudAction(s,'upload')}),
        button('取消','secondary',closeSheet));
    body.append(f);
}
function deleteSheet(session, when){
    if(working())return;
    const body=openSheet('delete','删除这场记录？'), fields=make('div','fields');
    fields.append(make('strong','',[session.sport||'试采',session.participant,when].filter(Boolean).join(' · ')),
        make('p','advice','本机会话和采集文件会永久删除。'+(isLiveRing(session)?'已导出的 ZIP 会保留。':'已导出的 ZIP 和戒指内的记录会保留。')),
        button('取消','secondary',closeSheet),
        button('确认删除','stop',()=>{closeSheet();act('delete',{session:session.id})}));
    body.append(fields);
}
function openSheet(type,title){
    tabScroll[tab]=window.scrollY;
    sheetOpener=document.activeElement;
    sheetType=type;
    label($('sheetHeading'),title);$('sheetBody').textContent='';
    $('appPage').hidden=true;$('sheet').hidden=false;
    $('sheetHeading').focus({preventScroll:true});window.scrollTo(0,0);
    return $('sheetBody');
}
function closeSheet(){
    if(!sheetType)return;
    clearInterval(scanTimer);scanTimer=null;if(sheetType==='device'&&!demo)bridge.act('scanStop','{}');
    sheetType='';
    if($('sheet').contains(document.activeElement))document.activeElement.blur();
    $('sheet').hidden=true;$('appPage').hidden=false;
    paint();
    if(sheetOpener && sheetOpener.isConnected && sheetOpener!==document.body)sheetOpener.focus({preventScroll:true});
    sheetOpener=null;
    window.scrollTo(0,tabScroll[tab]);
}
function formField(caption,control){const el=make('label','field');el.append(make('span','',caption),control);return el}
function textField(value,placeholder,max){const input=make('input');input.value=value;input.placeholder=placeholder;if(max)input.maxLength=max;return input}
function opts(items,value,changed){const row=make('div','options');for(const [val,txt] of items){
    const b=button(txt,val===value?'on':'',()=>{Array.from(row.children).forEach(x=>x.classList.toggle('on',x===b));changed(val)});row.append(b)}return row}
function settingsSheet(){
    if(working())return;
    const body=openSheet('settings','采集设置'), f=make('div','fields'), next=Object.assign({},config);
    const participant=textField(config.participant,'例如 S01，可留空',40);
    const sport=make('select');for(const v of ['试采','跑步','步行','篮球','羽毛球','足球','排球','乒乓球','其他']){
        const o=make('option','',v);o.value=v;o.selected=v===config.sport;sport.append(o)}
    let onlineDevices=isLiveRing(next)?'ring':next.mode==='h10'?'h10':'both';
    let onlineRate=next.mode!=='ring'&&next.ringTargetHz===50?50:200;
    let offlineRate=next.mode==='ring'&&!isLiveRing(next)?next.ringTargetHz:200;
    const modeFields=make('div','fields');
    function drawMode(offline){
        next.mode=offline?'ring':onlineDevices;
        next.ringTransport=offline?'offline':onlineDevices==='ring'?'live-imu':onlineDevices==='both'&&onlineRate===200?dualLive:'offline';
        next.ringTargetHz=offline?offlineRate:isLiveRing(next)?200:onlineRate;
        const choices=opts([['online','在线采集'],['offline','离线采集']],offline?'offline':'online',
            value=>drawMode(value==='offline'));
        modeFields.textContent='';
        modeFields.append(formField('采集模式',choices));
        if(offline){
            modeFields.append(make('span','','仅戒指'));
            const rates=[[50,'50 Hz · 约 4 小时'],[100,'100 Hz · 约 2 小时 16 分钟'],[200,'200 Hz · 约 1 小时 12 分钟']];
            modeFields.append(formField('戒指 IMU 目标档位 · 预计可录时长',
                opts(rates,offlineRate,value=>{offlineRate=value;next.ringTargetHz=value})));
        }else{
            modeFields.append(make('p','advice','请开启手机蓝牙，运动期间携带手机'));
            const devices=opts([['both','戒指＋心率带'],['ring','仅戒指 · 六轴 IMU'],['h10','仅心率带']],onlineDevices,value=>{
                onlineDevices=value;drawMode(false);
            });
            modeFields.append(formField('设备组合',devices));
            if(isLiveRing(next))modeFields.append(make('span','','六轴 IMU · 200 Hz'));
            if(onlineDevices==='both')modeFields.append(formField('戒指 IMU 目标档位',
                opts([[200,'200 Hz'],[50,'50 Hz（旧固件）']],onlineRate,value=>{onlineRate=value;drawMode(false)})));
        }
    }
    drawMode(next.mode==='ring'&&!isLiveRing(next));
    f.append(modeFields,formField('受试编号',participant),formField('运动项目',sport),
        button('保存设置','primary',()=>{
            Object.assign(config,next,{participant:participant.value.trim(),sport:sport.value});save();closeSheet();paint();
        }));body.append(f);
}
function deviceSheet(kind){
    if(working())return;
    const ring=kind==='ring';const body=openSheet('device',ring?'R1 戒指':'Polar H10'),f=make('div','fields');
    const addr=textField(config[kind],'AA:BB:CC:DD:EE:FF',17);addr.autocapitalize='characters';addr.spellcheck=false;
    const ringNote=isDualLive(config)?'开始采集后，手机同时接收 200 Hz 六轴 IMU 和 25 Hz 绿光 PPG。两路均出数后会显示戒指的实际档位。':
        isLiveRing(config)?'开始采集时，手机请求 200 Hz 六轴 IMU 推流并保存收到的样本。':'IMU 和 PPG 写入戒指，结束后下载。点“读取戒指状态”查看离线档位。';
    const note=make('p','advice',ring?ringNote:'保持胸带贴肤，手机在蓝牙范围内接收 200 Hz 加速度、130 Hz 心电、心率和 RR。');
    const found=make('div'),err=make('p','inlineError'),helper=make('p','advice');
    const scan=button('扫描附近设备','secondary',()=>{
        found.textContent='';helper.textContent='正在查找附近设备…';err.textContent='';
        if(!demo)bridge.act('scan',JSON.stringify({kind:kind,address:addr.value}));
        const demoItems=ring?[{name:'R10001',address:initial.ring}]:[{name:'Polar H10 00000002',address:initial.polar},{name:'Polar H10 00000003',address:'02:00:00:00:00:03'}];
        let previous='',waits=0;
        const update=()=>{if(sheetType!=='device')return;let snap;
            try{snap=demo?{busy:false,items:demoItems,message:'演示设备列表'}:JSON.parse(bridge.devices())}catch(e){return}
            if(!snap.busy&&!snap.items.length&&!snap.message&&waits++<12)return;
            const key=JSON.stringify(snap);if(key===previous)return;previous=key;found.textContent='';
            helper.textContent=snap.message||(snap.busy?'正在扫描…':(snap.items.length?'点选下方设备':'未发现设备'));
            for(const item of snap.items){const b=button('','resultLine',()=>{addr.value=item.address;helper.textContent='已填入 '+item.name+' 的地址'});b.append(make('strong','',item.name),make('small','',item.address));found.append(b)}
            if(!snap.busy){clearInterval(scanTimer);scanTimer=null}
        };clearInterval(scanTimer);scanTimer=setInterval(update,450);if(demo)update();
    });
    function commit(){const value=addr.value.trim().toUpperCase();if(!/^(?:[\dA-F]{2}:){5}[\dA-F]{2}$/.test(value)){err.textContent='请输入完整的六组蓝牙地址';return false}
        config[kind]=value;save();closeSheet();paint();return true}
    f.append(note,formField('蓝牙地址',addr),scan,helper,found,err);
    if(ring&&!isLiveRing(config)&&!isDualLive(config))f.append(button('读取戒指状态','secondary',()=>{if(commit())act('probe',config)}));
    f.append(button('使用此设备','primary',commit));body.append(f);
}
function stopSheet(){
    const body=openSheet('stop','结束本次采集？'), f=make('div','fields');
    f.append(make('p','advice',isLiveRing(state)?'停止六轴 IMU 推流，已接收的样本和阶段标记将保存在手机。':state.mode==='h10'?'加速度、心电、心率、RR 和阶段标记将保存在手机。':'请将戒指留在手机附近，以便读取并校验本次的 IMU 和 PPG。'),
        button('结束并保存','stop',()=>{closeSheet();act('stop',shakeArgs())}),button('继续采集','secondary',closeSheet));body.append(f);
}
function refresh(){
    if(demo)tickDemo();
    else {try{const next=JSON.parse(bridge.state());if(tab==='history'&&next.message&&state.message!==next.message)toast(next.message);state=Object.assign({},blank,next);nativeStateError=''}catch(e){nativeStateError='暂时无法读取采集状态'}}
    paint();
}
function go(dest){
    if(tab!==dest)tabScroll[tab]=window.scrollY;else tabScroll[dest]=0;
    tab=dest;paint();window.scrollTo(0,tabScroll[dest]);
}
$('navCapture').onclick=()=>go('capture');$('navHistory').onclick=()=>go('history');
$('setupButton').onclick=settingsSheet;$('sessionRow').onclick=settingsSheet;$('ringRow').onclick=()=>deviceSheet('ring');$('polarRow').onclick=()=>deviceSheet('polar');
$('closeSheet').onclick=closeSheet;
document.addEventListener('keydown',e=>{if(e.key==='Escape'&&sheetType&&!e.defaultPrevented){e.preventDefault();closeSheet()}});
document.addEventListener('visibilitychange',()=>{if(document.visibilityState==='visible')refresh()});
window.captureBack=()=>{if(sheetType){closeSheet();return true}if(tab==='history'){go('capture');return true}return false};
if(demo){const screen=new URLSearchParams(location.search).get('screen');if(screen==='recording'||screen==='reconnect'){
    Object.assign(config,{sport:'篮球',participant:'S07'});beginDemo(12*60+38);
    if(screen==='reconnect')Object.assign(state,{shakeStage:'reconnect',shakeAttempt:2});
}}
icons();refresh();setInterval(refresh,850);window.addEventListener('resize',drawWave);
