const { test } = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const fs = require('node:fs');
const path = require('node:path');
const code = fs.readFileSync(path.join(__dirname, '../src/async_decoder.js'), 'utf8');

function setup(error = 0) {
    const calls = [];
    const gl = {
        TEXTURE_2D: 1, RGBA: 2, UNSIGNED_BYTE: 3, COLOR_BUFFER_BIT: 4, TRIANGLES: 5, NO_ERROR: 0,
        bindTexture() {}, clear() {}, drawArrays() {},
        TEXTURE0:100, R8:101, RED:102, UNPACK_ALIGNMENT:103,
        TEXTURE_MIN_FILTER:104,TEXTURE_MAG_FILTER:105,TEXTURE_WRAP_S:106,TEXTURE_WRAP_T:107,LINEAR:108,CLAMP_TO_EDGE:109,
        uniform1i(){}, pixelStorei(){}, activeTexture(){}, texParameteri(){}, createTexture(){return {};},
        texStorage2D(...args){calls.push(['storage',args[3],args[4]]);},
        texImage2D(...args) { calls.push(['allocate', args.length]); },
        texSubImage2D(...args) { calls.push(['update', args[8].byteLength, args[8].byteOffset]); },
        getError() { calls.push(['probe']); return error; }
    };
    const context = vm.createContext({self: {addEventListener() {}}, testGl: gl, Uint8Array});
    vm.runInContext(code + '\nwidth=2; height=2; gl=testGl; texture={};', context);
    let closed = 0;
    const video = () => ({displayWidth: 2, displayHeight: 2, close() { closed++; }});
    const draw = image => { context.image = image; vm.runInContext('yuvSamplerLocations=[0,1,2];drawImageToCanvas(image,2,2)', context); };
    return {calls, draw, video, closed: () => closed};
}

test('VideoFrame uses upstream upload without subimage or synchronous GPU probes', () => {
    const s = setup();
    s.draw(s.video()); s.draw(s.video()); s.draw(s.video());
    assert.deepEqual(s.calls, [['allocate', 9], ['allocate', 9], ['allocate', 9]]);
    assert.equal(s.closed(), 3);
});

test('Broadway I420 allocates three planes once and uploads borrowed views', () => {
    const s=setup();
    const plane=new Uint8Array(6);
    s.draw(plane);s.draw(plane);
    assert.deepEqual(s.calls,[['storage',2,2],['storage',1,1],['storage',1,1],
        ['update',4,0],['update',1,4],['update',1,5],
        ['update',4,0],['update',1,4],['update',1,5]]);
});

function bootWorker() {
    let listener, resolveProbe, now = 10_000, wallOffset = 0;
    const sockets = [], sent = [], messages = [], timers = new Map();
    let timerId = 0;
    class FakeSocket {
        static OPEN = 1;
        static CLOSING = 2;
        constructor() { this.readyState = 0; this.events = {}; sockets.push(this); }
        addEventListener(name, callback) { this.events[name] = callback; }
        send(message) { sent.push(JSON.parse(message)); }
        open() { this.readyState = 1; this.events.open(); }
        close(code, reason) { this.closeCode = code; this.closeReason = reason; this.readyState = 2; if (this.events.close) this.events.close(); }
    }
    const context = vm.createContext({
        self: {addEventListener(name, cb) { listener = cb; }, postMessage(data) { messages.push(data); }},
        WebSocket: FakeSocket, Uint8Array, console, Date: {now: () => now + wallOffset}, performance:{now:()=>now},
        setTimeout(cb, ms) { const id = ++timerId; timers.set(id, {cb, ms}); return id; },
        clearTimeout(id) { timers.delete(id); },
        setInterval() { return ++timerId; }, clearInterval() {},
        probe: () => new Promise(resolve => { resolveProbe = resolve; })
    });
    vm.runInContext(code + '\ninitCanvas = () => {}; canUseWebCodecs = probe;', context);
    return {sockets, sent, messages, timers, finishProbe: value => resolveProbe(value),
        init: () => listener({data:{action:'INIT', port:8400, appVersion:77, broadway:false}}),
        control: data => listener({data}), advance: ms => { now += ms; },
        heartbeat: () => vm.runInContext('heartbeat()', context), jumpWall: ms => { wallOffset += ms; }};
}

test('WSS handshake overlaps codec probe and START waits for decoder', async () => {
    const s = bootWorker();
    const pending = s.init();
    assert.equal(s.sockets.length, 1);
    s.sockets[0].open();
    await s.control({action:'NIGHT', value:true});
    await s.control({action:'DOWN', X:10, Y:10});
    assert.equal(s.sent.length, 0);
    s.finishProbe(true);
    await pending;
    assert.deepEqual(s.sent, [{action:'START'}, {action:'NIGHT', value:true}, {action:'PING'}]);
    await s.init();
    assert.equal(s.sockets.length, 1);
});

test('decoder ready first still waits for WSS and emits START once', async () => {
    const s = bootWorker();
    const pending = s.init();
    s.finishProbe(false);
    await pending;
    assert.equal(s.sent.length, 0);
    s.sockets[0].open();
    assert.equal(s.sent.filter(x => x.action === 'START').length, 1);
});

test('socket closes while probing: no late START or second initialization', async () => {
    const s = bootWorker();
    const pending = s.init();
    s.sockets[0].close();
    s.finishProbe(true);
    await pending;
    assert.equal(s.sent.length, 0);
    assert.equal(s.messages.length, 1);
    assert.equal(s.timers.size, 0);
});

test('suspended worker uses the existing recovery instead of sending a stale START', async () => {
    const s = bootWorker();
    const pending = s.init();
    s.sockets[0].open();
    s.finishProbe(true);
    await pending;
    s.advance(11000);
    s.heartbeat();
    assert.equal(s.sent.filter(x => x.action === 'START').length, 1);
    assert.equal(s.messages.length, 1);
    assert.equal(s.timers.size, 0);
    await s.control({action:'RESUME'});
    assert.equal(s.messages.length, 1);
});

test('visible page resumes a fresh stream without a duplicate START', async () => {
    const s = bootWorker();
    const pending = s.init();
    s.sockets[0].open();
    s.finishProbe(true);
    await pending;
    s.advance(500);
    await s.control({action:'RESUME'});
    assert.equal(s.sent.filter(x => x.action === 'START').length, 1);
    assert.equal(s.sent.filter(x => x.action === 'PING').length, 2);
    assert.equal(s.messages.length, 0);
    s.advance(10500);
    await s.control({action:'RESUME'});
    assert.equal(s.messages.length, 1);
});

test('wall-clock adjustment does not restart a live worker; suspended worker emits bounded reason', async () => {
    const s = bootWorker();
    const pending = s.init();
    s.sockets[0].open();
    s.finishProbe(true);
    await pending;
    s.jumpWall(3600000);
    s.advance(500);
    await s.control({action:'RESUME'});
    assert.equal(s.messages.length, 0);
    s.advance(11000);
    s.heartbeat();
    assert.equal(s.sockets[0].closeCode, 1000);
    assert.equal(s.sockets[0].closeReason, 'webaa:heartbeat_suspended;gap=11000');
});

test('hidden page cannot strand an in-progress browser recovery', () => {
    const events = {}, timers = new Map();
    let sequence = 0;
    const elements = new Map();
    const parent = {insertBefore() {}, replaceChild() {}};
    function element() {
        return {style:{}, parentNode:parent, appendChild(){}, addEventListener(){},
            cloneNode(){return element();}, innerText:''};
    }
    const document = {
        hidden:true,
        getElementById(id) { if (!elements.has(id)) elements.set(id, element()); return elements.get(id); },
        querySelector: () => element(), createElement: () => element(),
        addEventListener(name, callback) { events[name] = callback; }
    };
    const context = vm.createContext({
        document, window:{addEventListener(){}, innerWidth:800, innerHeight:600},
        console, setTimeout(callback, ms) { const id = ++sequence; timers.set(id,{callback,ms}); return id; },
        clearTimeout(id) { timers.delete(id); },
        requests:[], mockWorker:{terminate(){}}
    });
    vm.runInContext(fs.readFileSync(path.join(__dirname, '../src/main.js'), 'utf8') +
        '\ncheckPhone = () => { if (!document.hidden && !recoveryScheduled) requests.push("fetch"); };' +
        '\ndemuxDecodeWorker = mockWorker; recoverBrowser(mockWorker);', context);
    events.visibilitychange();
    assert.equal(timers.size, 0);
    assert.equal(vm.runInContext('recoveryScheduled', context), false);
    assert.equal(context.requests.length, 0);
    document.hidden = false;
    events.visibilitychange();
    assert.deepEqual(context.requests, ['fetch']);
    // A healthy hidden stream stays intact until the stronger freeze event.
    vm.runInContext('demuxDecodeWorker = mockWorker; offscreen = {};', context);
    document.hidden = true;
    events.visibilitychange();
    assert.equal(vm.runInContext('demuxDecodeWorker === mockWorker', context), true);
    events.freeze();
    assert.equal(vm.runInContext('demuxDecodeWorker', context), null);
    assert.equal(vm.runInContext('browserSuspended', context), true);
    assert.equal(timers.size, 0);
    document.hidden = false;
    events.resume();
    assert.equal(vm.runInContext('browserSuspended', context), false);
    assert.deepEqual(context.requests, ['fetch', 'fetch']);
});

test('oriented dimensions match the server contract, without changing legacy modes', () => {
    const main = fs.readFileSync(path.join(__dirname, '../src/main.js'), 'utf8');
    const start = main.indexOf('function videoDimensions(');
    const end = main.indexOf('function projectionSuffix(', start);
    const context = vm.createContext({});
    vm.runInContext(main.slice(start, end), context);
    const dimensions = value => JSON.parse(JSON.stringify(context.videoDimensions(value)));
    assert.deepEqual(dimensions({resolution:1}), [1280,720]);
    assert.deepEqual(dimensions({resolution:2}), [1920,1080]);
    assert.deepEqual(dimensions({resolution:3,codedWidth:720,codedHeight:1280}), [720,1280]);
    assert.deepEqual(dimensions({resolution:4,codedWidth:1080,codedHeight:1920}), [1080,1920]);
    assert.equal(dimensions({resolution:3,codedWidth:1280,codedHeight:720}), null);
    assert.equal(dimensions({resolution:5}), null);
});

test('pairing form retries without a second auth mechanism and clears one-time code', async () => {
    const source = fs.readFileSync(path.join(__dirname, '../src/main.js'), 'utf8');
    const requests = [];
    let checks = 0, httpStatus = 403;
    function element() {
        return {children:[], handlers:{}, disabled:false, value:'',
            setAttribute(){}, removeAttribute(k){delete this[k];}, append(...nodes){this.children.push(...nodes);},
            appendChild(node){this.children.push(node);},
            addEventListener(name, fn){this.handlers[name]=fn;},
            set textContent(value){this.text=value;this.children=[];},
            get textContent(){return this.text;}};
    }
    const info = element();
    const context = vm.createContext({
        navigator:{language:'uk-UA'}, document:{getElementById:()=>info, createElement:element,
            addEventListener(){},removeEventListener(){}},
        AbortController, setTimeout:()=>1, clearTimeout(){},
        fetch:async (url, options)=>{requests.push({url,options});return {status:httpStatus,ok:httpStatus===204};},
        checkPhone:()=>{checks++;}
    });
    vm.runInContext('let pairingActive = false;\n' +
        source.slice(source.indexOf('const browserLanguage'), source.indexOf('async function checkPhone()')) +
        source.slice(source.indexOf('function showPairing()'), source.indexOf('function recoverBrowser(worker)')), context);
    vm.runInContext('showPairing();showPairing();', context);
    assert.equal(info.children.length,1);
    const form = info.children[0], [title,hint,input,button,retry,status] = form.children;
    assert.equal(title.textContent,'Спарювання браузера');
    input.value='12345678';
    await form.handlers.submit({preventDefault(){}});
    assert.equal(input.value,'');
    assert.equal(requests[0].url,'/pair');
    assert.equal(requests[0].options.headers['X-WebAA-Pairing-Code'],'12345678');
    assert.equal(requests[0].options.credentials,'same-origin');
    assert.match(status.textContent,/відхилено/);
    assert.equal(checks,0);
    assert.equal(button.disabled,false);
    httpStatus=204;
    input.value='87654321';
    await form.handlers.submit({preventDefault(){}});
    assert.equal(checks,1);
    assert.equal(vm.runInContext('pairingActive',context),false);
    assert.equal(info.children.length,0);
    vm.runInContext('showPairing()',context);
    info.children[0].children[4].handlers.click();
    assert.equal(checks,2);
});

test('QR challenge keeps redemption proof out of the displayed deep link and polls only when visible', async () => {
    const source = fs.readFileSync(path.join(__dirname, '../src/main.js'), 'utf8');
    const calls=[], timers=new Map(), events={};
    let seq=0, checks=0, approved=false, challengeStatus=429, expired=false;
    const id='A'.repeat(43), proof='B'.repeat(43);
    function element(){
        return {children:[],handlers:{},disabled:false,
            setAttribute(){},removeAttribute(k){delete this[k];},
            append(...nodes){this.children.push(...nodes);},
            appendChild(node){this.children.push(node);},
            addEventListener(n,cb){this.handlers[n]=cb;},
            set textContent(v){this.text=v;this.children=[];},get textContent(){return this.text;}};
    }
    const info=element(), document={hidden:false,getElementById:()=>info,createElement:element,
        addEventListener(n,cb){events[n]=cb;},removeEventListener(n){delete events[n];}};
    const context=vm.createContext({document,navigator:{language:'uk',userAgent:'Android'},AbortController,
        setTimeout(cb,ms){let k=++seq;timers.set(k,{cb,ms});return k;},clearTimeout(k){timers.delete(k);},
        fetch:async (url,options)=>{calls.push({url,options});
            return url==='/pair/challenge'?{status:challengeStatus,ok:challengeStatus===200,json:async()=>({id,proof,qr:'YWJj',uri:'webaa-pair://approve/'+id})}
                :{status:expired?403:approved?204:202};},checkPhone(){checks++;}});
    vm.runInContext('let pairingActive=false;\n'+source.slice(source.indexOf('const browserLanguage'),source.indexOf('async function checkPhone()'))+
        source.slice(source.indexOf('function showPairing()'),source.indexOf('function recoverBrowser(worker)')),context);
    vm.runInContext('showPairing()',context);
    async function tick(ms){const found=[...timers.entries()].find(([,t])=>t.ms===ms);assert.ok(found);timers.delete(found[0]);await found[1].cb();}
    await tick(0); // All challenge slots temporarily occupied.
    challengeStatus=200;
    await tick(5000);
    const panel=info.children[0].children[6];
    assert.equal(panel.children[3].href,'webaa-pair://approve/'+id);
    assert.equal(panel.children[1].src,'data:image/svg+xml;base64,YWJj');
    await tick(2000);
    assert.equal(calls[2].options.headers['X-WebAA-Pairing-Proof'],proof);
    expired=true;
    await tick(2000);
    assert.equal(panel.children[1].hidden,true);
    expired=false;
    await tick(2000); // Expired challenge is replaced without reloading.
    assert.equal(panel.children[1].hidden,false);
    document.hidden=true;events.visibilitychange();
    assert.equal(timers.size,0);
    approved=true;document.hidden=false;events.visibilitychange();
    await tick(0);
    assert.equal(checks,1);
    assert.equal(timers.size,0);
    assert.equal(events.visibilitychange,undefined);
});

test('projection viewport uses layout dimensions and not the software keyboard', () => {
    const source = fs.readFileSync(path.join(__dirname,'../src/main.js'),'utf8');
    const window = {innerWidth:448,innerHeight:827,devicePixelRatio:3,
        visualViewport:{width:448,height:462,scale:1,offsetLeft:0,offsetTop:0}};
    const context = vm.createContext({window});
    vm.runInContext(source.slice(source.indexOf('function browserViewport('),source.indexOf('function socketPortUrl(')),context);
    assert.equal(vm.runInContext('browserViewport(false).h',context),827);
    assert.equal(vm.runInContext('browserViewport().h',context),462);
    window.innerWidth=827;window.innerHeight=448;
    assert.equal(vm.runInContext('browserViewport(false).w',context),827);
    assert.equal(vm.runInContext('browserViewport(false).h',context),448);
});

test('return during pending recovery immediately fetches once without a stranded timer', () => {
    const source=fs.readFileSync(path.join(__dirname,'../src/main.js'),'utf8');
    let count=0, cleared=0;
    const context=vm.createContext({document:{hidden:false},viewportChanged(){},checkPhone(){count++;},
        clearTimeout(){cleared++;}});
    vm.runInContext('let browserResumed=false,browserSuspended=true,networkRetryMs=8000,recoveryScheduled=true,retryTimer=1,offscreen=null,demuxDecodeWorker=null;'+
        source.slice(source.indexOf('function resumeBrowser()'),source.indexOf("window.addEventListener('pageshow'")),context);
    vm.runInContext('resumeBrowser()',context);
    assert.equal(count,1);assert.equal(cleared,1);
    assert.equal(vm.runInContext('recoveryScheduled',context),false);
});

test('pointer input uses content-relative coordinates and emits a single down drag up', () => {
    const source=fs.readFileSync(path.join(__dirname,'../src/main.js'),'utf8');
    const handlers={}, sent=[];
    const target={style:{display:'block'}, addEventListener(n,cb){handlers[n]=cb;},
        getBoundingClientRect(){return {left:10,top:20,width:463,height:360};},
        setPointerCapture(){}};
    const context=vm.createContext({window:{PointerEvent:function(){}},bodyElement:target,videoViewport:target,
        recoveryScheduled:false,offscreen:{},audiostart:true,usebt:true,activeTouchId:null,lastTouchPoint:null,
        lastDragAt:-Infinity,dragSequence:0,dragInFlight:null,pendingDrag:null,videoGeometry:{cw:926,ch:720},
        demuxDecodeWorker:{postMessage(m){const {queuedAt,dragToken,...event}=m; sent.push(JSON.parse(JSON.stringify(event)));}}});
    vm.runInContext(source.slice(source.indexOf('function videoPoint('),source.indexOf('function reportViewport(')),context);
    const end=source.indexOf("\n}",source.indexOf("window.addEventListener('mouseup'"))+2;
    vm.runInContext(source.slice(source.indexOf('function startInput('),end),context);
    const ev=(x,y,id=1)=>({type:'pointerdown',clientX:x,clientY:y,pointerId:id,button:0,cancelable:true,preventDefault(){}});
    handlers.pointerdown(ev(241.5,200));
    handlers.pointerdown(ev(100,100,2));
    handlers.pointermove(ev(450,380));
    handlers.pointermove(ev(480,390));
    handlers.pointermove(ev(500,400));
    handlers.pointerup(ev(500,400));
    handlers.lostpointercapture(ev(500,400));
    assert.deepEqual(sent,[{action:'DOWN',X:463,Y:360,input:'pointer'},{action:'DRAG',X:880,Y:719},{action:'DRAG',X:925,Y:719},{action:'UP',X:925,Y:719}]);
    assert.equal(handlers.touchstart,undefined);
});

test('touch-capable browser with PointerEvent uses native touch once', () => {
    const source=fs.readFileSync(path.join(__dirname,'../src/main.js'),'utf8');
    const handlers={}, sent=[];
    const target={style:{display:'block'},addEventListener(n,cb){handlers[n]=cb;},
        getBoundingClientRect(){return {left:10,top:20,width:463,height:360};}};
    const context=vm.createContext({window:{PointerEvent:function(){},ontouchstart:null},bodyElement:target,
        videoViewport:target,recoveryScheduled:false,offscreen:{},audiostart:true,usebt:true,
        activeTouchId:null,lastTouchPoint:null,lastDragAt:-Infinity,dragSequence:0,dragInFlight:null,pendingDrag:null,videoGeometry:{cw:926,ch:720},
        demuxDecodeWorker:{postMessage(m){const {queuedAt,dragToken,...event}=m; sent.push(JSON.parse(JSON.stringify(event)));}}});
    vm.runInContext(source.slice(source.indexOf('function videoPoint('),source.indexOf('function reportViewport(')),context);
    const end=source.indexOf("\n}",source.indexOf("window.addEventListener('mouseup'"))+2;
    vm.runInContext(source.slice(source.indexOf('function startInput('),end),context);
    const touch={identifier:7,clientX:241.5,clientY:200};
    const event=type=>({type,changedTouches:[touch],touches:[touch],cancelable:true,preventDefault(){}});
    handlers.touchstart(event('touchstart'));
    handlers.touchend(event('touchend'));
    assert.deepEqual(sent,[{action:'DOWN',X:463,Y:360,input:'touch'},{action:'UP',X:463,Y:360}]);
    assert.equal(handlers.pointerdown,undefined);
});

test('video input excludes both codec margins and clamps active content edges', () => {
    const source=fs.readFileSync(path.join(__dirname,'../src/main.js'),'utf8');
    const viewport={style:{display:'block'},getBoundingClientRect(){return {left:7,top:13,width:773,height:601};}};
    const context=vm.createContext({videoViewport:viewport,videoGeometry:{cw:926,ch:720}});
    vm.runInContext(source.slice(source.indexOf('function videoPoint('),source.indexOf('function reportViewport(')),context);
    const point=(x,y,clamp=false)=>JSON.parse(JSON.stringify(vm.runInContext('videoPoint('+JSON.stringify({clientX:x,clientY:y})+','+clamp+')',context)));
    assert.deepEqual(point(7,13),{X:0,Y:0});
    assert.deepEqual(point(780,614),{X:925,Y:719});
    assert.deepEqual(point(393.5,313.5),{X:463,Y:360});
    assert.equal(point(6,13),null);
    assert.deepEqual(point(6,615,true),{X:0,Y:719});
    context.videoGeometry={cw:1920,ch:840};
    assert.deepEqual(point(393.5,313.5),{X:960,Y:420});
    context.videoGeometry={cw:720,ch:1280};
    assert.deepEqual(point(780,614),{X:719,Y:1279});
});


test('H264 stream configuration requests low latency at negotiated dimensions', () => {
    const configs=[];
    const context=vm.createContext({self:{addEventListener(){}},Uint8Array,capture:c=>configs.push(JSON.parse(JSON.stringify(c)))});
    vm.runInContext(code+'\nwidth=1280;height=720;decoder={configure:capture};',context);
    vm.runInContext('handleVideoMessage(new Uint8Array([0,0,0,1,103,66,0,42,0,0,1,104,1]));'+
        'handleVideoMessage(new Uint8Array([0,0,1,103,66,0,42,0,0,1,104,1]))',context);
    assert.deepEqual(configs,[{codec:'avc1.42002a',codedHeight:720,codedWidth:1280,optimizeForLatency:true}]);
});

test('mixed Annex B prefixes and multi-slice access units produce one decode per frame', () => {
    const chunks=[], configs=[];
    let now=100;
    const context=vm.createContext({self:{addEventListener(){}},Uint8Array,performance:{now:()=>now++},
        EncodedVideoChunk:function(options){Object.assign(this,options);},
        capture:c=>chunks.push({type:c.type,timestamp:c.timestamp,data:Array.from(c.data)}),
        configure:c=>configs.push(c)});
    vm.runInContext(code+'\nwidth=1280;height=720;decoder={configure,decode:capture,decodeQueueSize:0};',context);
    vm.runInContext('handleVideoMessage(new Uint8Array([0,0,1,103,66,0,42,0,0,0,1,104,1]));'+
        'handleVideoMessage(new Uint8Array([0,0,1,6,1,0,0,0,1,101,2,0,0,1,101,3]));'+
        'handleVideoMessage(new Uint8Array([0,0,1,65,4,0,0,1,65,5]));',context);
    assert.equal(configs.length,1);
    assert.equal(chunks.length,2);
    assert.equal(chunks[0].type,'key');
    assert.equal(chunks[1].type,'delta');
    assert.ok(chunks[1].timestamp>chunks[0].timestamp);
    assert.deepEqual(chunks[1].data,[0,0,1,65,4,0,0,1,65,5]);
});

test('every rendered output closes once and earns exactly one ACK', () => {
    let closed=0, acks=0, now=10;
    const context=vm.createContext({self:{addEventListener(){}},Uint8Array,performance:{now:()=>now++},
        close:()=>closed++,ack:()=>acks++});
    vm.runInContext(code+'\nsocket={sendObject:ack};drawImageToCanvas=frame=>frame.close();'+
        'for(let i=0;i<7;i++){outstandingFrames.push({timestamp:i,submitted:0});renderFrame({timestamp:i,close});}',context);
    assert.equal(closed,7);
    assert.equal(acks,7);
    assert.equal(vm.runInContext('perf.rendered',context),7);
});

test('browser performance histogram reports bounded quantiles and resets', () => {
    const context=vm.createContext({self:{addEventListener(){}},Uint8Array,Uint32Array});
    vm.runInContext(code+'\nrecordLatency("decode",4);recordLatency("decode",34);recordLatency("decode",60);',context);
    const report=vm.runInContext('performanceReport(5000)',context);
    assert.equal(report.decodeP50Bound,50);
    assert.equal(report.decodeP95Bound,75);
    assert.equal(vm.runInContext('performanceReport(10000).decodeP95Bound',context),0);
});

test('PCM consumes stereo chunks without repeated concatenation or channel mixing', () => {
    const audio=fs.readFileSync(path.join(__dirname,'../src/pcm-player.min.js'),'utf8');
    let outputs, started=0;
    const ctx={currentTime:0,destination:{},createGain:()=>({gain:{},connect(){}}),
        createBuffer(channels,frames,rate){outputs=Array.from({length:channels},()=>new Float32Array(frames));
            return {getChannelData:i=>outputs[i],duration:frames/rate};},
        createBufferSource:()=>({connect(){},start(){started++;}}),close(){}};
    const context=vm.createContext({window:{AudioContext:function(){return ctx;}},setInterval:()=>1,clearInterval(){}});
    vm.runInContext(audio+'\nconst player=new PCMPlayer({channels:2,sampleRate:8000});'+
        'player.feed(new Int16Array([3276,-3276,16384,-16384,8192,-8192]));'+
        'player.feed(new Int16Array([16384,-16384,3276,-3276]));',context);
    assert.equal(vm.runInContext('player.sampleCount',context),10);
    vm.runInContext('player.flush()',context);
    assert.equal(started,1);
    assert.equal(outputs[0].length,5);
    assert.equal(outputs[0][2],.25);
    assert.equal(outputs[1][2],-.25);
    assert.equal(vm.runInContext('player.sampleCount',context),0);
    vm.runInContext('player.destroy()',context);
});

test('media watchdog detects accepted but unrendered access units, not static screens', () => {
    const reasons=[];
    const context=vm.createContext({self:{addEventListener(){}},capture:(...args)=>reasons.push(args)});
    vm.runInContext(code+'\nsocketClose=capture;firstRendered=true;decoder={};',context);
    assert.equal(vm.runInContext('checkMediaProgress(100000)',context),true);
    vm.runInContext('outstandingFrames.push({timestamp:1,submitted:1000})',context);
    assert.equal(vm.runInContext('checkMediaProgress(3999)',context),true);
    assert.equal(vm.runInContext('checkMediaProgress(4000)',context),false);
    assert.equal(reasons[0][0],'Decoder output stalled');
    assert.equal(reasons[0][1],true);
});
test('unexpected decoder output cannot create an extra ACK', () => {
    let closed=0,acks=0,reason;
    const context=vm.createContext({self:{addEventListener(){}},close:()=>closed++,
        ack:()=>acks++,fail:r=>reason=r});
    vm.runInContext(code+'\nsocket={sendObject:ack};socketClose=fail;renderFrame({timestamp:42,close})',context);
    assert.equal(closed,1);assert.equal(acks,0);assert.equal(reason,'Unexpected decoder output');
});

test('browser move credit cannot create orphan touch when video is not ready', () => {
    const sent=[],ready=[];
    const context=vm.createContext({self:{addEventListener(){},postMessage:m=>ready.push(m.dragReady)},
        WebSocket:{OPEN:1},capture:m=>sent.push(m.action)});
    vm.runInContext(code+'\nstreamStarted=true;socket={readyState:1,sendObject:capture};',context);
    const input=action=>vm.runInContext('messageHandler({data:{action:'+JSON.stringify(action)+',dragToken:1}})',context);
    input('DOWN');input('DRAG');input('UP');
    assert.deepEqual(sent,[]);
    vm.runInContext('firstRendered=true',context);
    input('DOWN');input('DRAG');input('UP');input('UP');
    assert.deepEqual(sent,['DOWN','DRAG','UP']);
    assert.equal(ready.length,7);
});

test('focus during initial handshake does not recreate the connection', async () => {
    const s=bootWorker();
    const pending=s.init();
    await s.control({action:'RESUME'});
    assert.equal(s.messages.length,0);
    s.sockets[0].open();
    s.finishProbe(true);
    await pending;
    assert.equal(s.sent.filter(x=>x.action==='START').length,1);
});


test('configuration waits on local HTTPS and retries a thrown Worker constructor', async () => {
    const source=fs.readFileSync(path.join(__dirname,'../src/main.js'),'utf8');
    const delays=[],urls=[],messages=[];
    const context=vm.createContext({AbortController,document:{hidden:false},
        setTimeout(fn,ms){delays.push(ms);return delays.length;},clearTimeout(){},
        fetch:async url=>{urls.push(url);return {status:200,ok:true,text:async()=>JSON.stringify({port:8544,resolution:1})};},
        capture:m=>messages.push(m)});
    vm.runInContext(`
        let offscreen=null,controller=null,recoveryScheduled=false,pairingActive=false,
            retryTimer,networkRetryMs=2000,browserResumed=false,browserSuspended=false,lastViewportReport,demuxDecodeWorker=null;
        const apiEndpoint='/getsocketport',supportedWebCodec=true,browserText={connecting:'connecting'};
        function browserViewport(){return {w:773,h:601,dpr:1.53}}
        function videoDimensions(){return [1280,720]}
        function parsePhoneResponse(data){return JSON.parse(data)}
        function postWorkerMessages(){throw new Error('Worker unavailable')}
        function showBrowserStatus(s){capture(s)}
        `+source.slice(source.indexOf('function socketPortUrl('),source.indexOf('function updateVideoLayout('))+
        source.slice(source.indexOf('async function checkPhone()'),source.indexOf('function showPairing()')),context);
    await vm.runInContext('checkPhone()',context);
    assert.match(urls[0],/wait=12&client=91/);
    assert.deepEqual(delays,[15000,2000]);
    assert.deepEqual(messages,['connecting']);
    assert.equal(vm.runInContext('controller',context),null);
});
