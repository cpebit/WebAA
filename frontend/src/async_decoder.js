// ========== Constants and Variable Declarations ==========

const HEARTBEAT_MS = 1000;
const PONG_TIMEOUT_MS = 10000;
const CONNECT_TIMEOUT_MS = 30000;
const MAX_DECODE_QUEUE = 32;
const MEDIA_PROGRESS_TIMEOUT_MS = 3000;
const FIRST_FRAME_TIMEOUT_MS = 15000;
let outstandingFrames = [], streamAt = null, firstRendered = false, inputActive = false;
let yuvTextures = null, yuvModeLocation, yuvSamplerLocations;
let night = false,
    frameCounter = 0,
    lastStatsAt = 0,
    debug = false,
    failed = false,
    sps, pps, decoder = null, socket, height, width, port, gl, heart = 0,
    waitingForKey = true, lastTimestamp = -1,
    broadwayDecoder = null,
    lastheart = null, lastPongAt = null, pongtimer, texture;

// Aggregate browser performance on the existing heartbeat.
const PERF_INTERVAL_MS = 5000;
let perfAt = 0, pingAt = null;
const perf = {received:0, rendered:0, decodeMax:0, renderMax:0, queueMax:0, inputMax:0, rttMax:0,
    decodeSum:0, renderSum:0, decodeSamples:0, renderSamples:0,
    outstandingMax:0, ackMax:0, heartbeatGapMax:0};
const PERF_BUCKETS = [1,2,4,8,16,24,33,50,75,100,150,250,500,1000,2000,5000,10000];
const perfHist = {decode:new Uint32Array(PERF_BUCKETS.length),
    render:new Uint32Array(PERF_BUCKETS.length),input:new Uint32Array(PERF_BUCKETS.length),
    ack:new Uint32Array(PERF_BUCKETS.length)};
function recordLatency(kind,ms) {
    let i=0;
    while (i<PERF_BUCKETS.length-1 && ms>PERF_BUCKETS[i]) i++;
    perfHist[kind][i]++;
}
function quantileBound(hist,q) {
    const count=hist.reduce((sum,n)=>sum+n,0);
    if (!count) return 0;
    let rank=Math.ceil(q*count);
    for (let i=0;i<hist.length;i++) if ((rank-=hist[i])<=0) return PERF_BUCKETS[i];
    return PERF_BUCKETS[PERF_BUCKETS.length-1];
}
function performanceReport(now) {
    if (now - perfAt < PERF_INTERVAL_MS) return null;
    const report = {decoder: broadwayDecoder !== null ? 'broadway' : 'webcodecs',
        intervalMs: Math.round(now - perfAt), ...perf};
    for (const [key,hist] of Object.entries(perfHist)) {
        report[key+'P50Bound']=quantileBound(hist,.5);
        report[key+'P95Bound']=quantileBound(hist,.95);
        hist.fill(0);
    }
    for (const key of Object.keys(perf)) perf[key] = 0;
    perfAt = now;
    return report;
}

// ========== Utility Functions ==========

function appendByteArray(buffer1, buffer2) {
    const tmp = new Uint8Array((buffer1.byteLength | 0) + (buffer2.byteLength | 0));
    tmp.set(buffer1, 0);
    tmp.set(buffer2, buffer1.byteLength | 0);
    return tmp;
}

// ========== Frame Functions ==========

function updateFrameCounter() {
    const now = performance.now();
    const elapsed = now - lastStatsAt;
    if (elapsed <= 0) return;
    self.postMessage({
        fps: Math.round(frameCounter * 1000 / elapsed),
        decodeQueueSize: decoder !== null ? decoder.decodeQueueSize : 0,
        pendingFrames: outstandingFrames.length
    });
    frameCounter = 0;
    lastStatsAt = now;
}

// Preserve the proven native VideoFrame upload. Broadway supplies borrowed
// I420 data; upload the three views synchronously before the decoder reuses it.
function drawImageToCanvas(image, pictureWidth, pictureHeight) {
    try {
        if (ArrayBuffer.isView(image)) {
            drawYuv(image, pictureWidth, pictureHeight);
        } else {
            gl.bindTexture(gl.TEXTURE_2D, texture);
            gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, width, height, 0, gl.RGBA, gl.UNSIGNED_BYTE, image);
            gl.drawArrays(gl.TRIANGLES, 0, 6);
        }
    } finally {
        if (image.close) image.close();
    }
}

function drawYuv(image, w, h) {
    // Broadway emits tightly packed I420 (Y, U, V). Reject incompatible
    // dimensions rather than upload a misaligned view or corrupt the image.
    if (w !== width || h !== height || w % 2 || h % 2 ||
            image.byteLength !== w*h*3/2)
        throw new Error("Invalid Broadway I420 dimensions");
    const ySize = w*h, cSize = ySize/4;
    if (!yuvTextures) {
        yuvTextures = [];
        gl.uniform1i(yuvModeLocation,1);
        gl.pixelStorei(gl.UNPACK_ALIGNMENT,1);
        for (let i=0;i<3;i++) {
            const tex = gl.createTexture();
            yuvTextures.push(tex);
            gl.activeTexture(gl.TEXTURE0+i);
            gl.bindTexture(gl.TEXTURE_2D,tex);
            gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_MIN_FILTER,gl.LINEAR);
            gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_MAG_FILTER,gl.LINEAR);
            gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_WRAP_S,gl.CLAMP_TO_EDGE);
            gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_WRAP_T,gl.CLAMP_TO_EDGE);
            gl.texStorage2D(gl.TEXTURE_2D,1,gl.R8,i===0?w:w/2,i===0?h:h/2);
            gl.uniform1i(yuvSamplerLocations[i],i);
        }
    }
    for (let i=0;i<3;i++) {
        const offset = i===0?0:ySize+(i-1)*cSize;
        gl.activeTexture(gl.TEXTURE0+i);
        gl.bindTexture(gl.TEXTURE_2D,yuvTextures[i]);
        gl.texSubImage2D(gl.TEXTURE_2D,0,0,0,i===0?w:w/2,i===0?h:h/2,
            gl.RED,gl.UNSIGNED_BYTE,image.subarray(offset,offset+(i===0?ySize:cSize)));
    }
    gl.drawArrays(gl.TRIANGLES,0,6);
}

function releaseDecoder() {
    const old = decoder;
    decoder = null;
    if (old && old.state !== 'closed') old.close();
    waitingForKey = true;
    outstandingFrames.length = 0;
    inputActive = false;
}

function createShader(gl, type, source) {
    const shader = gl.createShader(type);
    gl.shaderSource(shader, source);
    gl.compileShader(shader);
    const success = gl.getShaderParameter(shader, gl.COMPILE_STATUS);
    if (success) {
        return shader;
    }
    console.log(gl.getShaderInfoLog(shader));
    gl.deleteShader(shader);
}

function switchToBroadway() {
    if (failed || broadwayDecoder !== null) return;
    console.log("Switching to broadway decoder");
    releaseDecoder();
    if (typeof Decoder === 'undefined') importScripts("Decoder.js");
    broadwayDecoder = new Decoder({rgb: false});
    broadwayDecoder.onPictureDecoded = renderFrame;
}

function initCanvas(canvas, forceBroadway) {

    height = canvas.height;
    width = canvas.width;

    gl = canvas.getContext('webgl2');
    if (!gl) throw new Error("WebGL2 unavailable");
    if (canvas.addEventListener) canvas.addEventListener('webglcontextlost', event => {
        event.preventDefault();
        socketClose("WebGL context lost");
    });
    texture = gl.createTexture();
    gl.bindTexture(gl.TEXTURE_2D, texture);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, gl.LINEAR);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
    gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
    gl.bindTexture(gl.TEXTURE_2D, null);

    const vertexSource = `
        attribute vec2 a_position;
        attribute vec2 a_texCoord;
        varying vec2 v_texCoord;
        void main() {
            gl_Position = vec4(a_position, 0, 1);
            v_texCoord = a_texCoord;
        }
    `;
    const fragmentSource = `
        precision mediump float;
        uniform sampler2D u_image;
        uniform sampler2D u_u;
        uniform sampler2D u_v;
        uniform int u_yuv;
        varying vec2 v_texCoord;
        void main() {
            if (u_yuv == 1) {
                // Same limited-range BT.601 coefficients as Broadway RGB.
                float y = (texture2D(u_image,v_texCoord).r - 16.0/255.0)*1.1640625;
                float u = texture2D(u_u,v_texCoord).r - 128.0/255.0;
                float v = texture2D(u_v,v_texCoord).r - 128.0/255.0;
                gl_FragColor = vec4(clamp(vec3(y+1.595703125*v,
                    y-0.390625*u-0.8125*v,y+2.017578125*u),0.0,1.0),1.0);
            } else {
                gl_FragColor = texture2D(u_image, v_texCoord);
            }
        }
    `;

    const vertexShader = createShader(gl, gl.VERTEX_SHADER, vertexSource);
    const fragmentShader = createShader(gl, gl.FRAGMENT_SHADER, fragmentSource);

    const program = gl.createProgram();
    gl.attachShader(program, vertexShader);
    gl.attachShader(program, fragmentShader);
    gl.linkProgram(program);
    if (!gl.getProgramParameter(program,gl.LINK_STATUS)) throw new Error("Video shader link failed");
    gl.deleteShader(vertexShader);
    gl.deleteShader(fragmentShader);

    const positionLocation = gl.getAttribLocation(program, "a_position");
    const texcoordLocation = gl.getAttribLocation(program, "a_texCoord");

    const positionBuffer = gl.createBuffer();
    gl.bindBuffer(gl.ARRAY_BUFFER, positionBuffer);
    gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([-1.0, -1.0, 1.0, -1.0, -1.0, 1.0, -1.0, 1.0, 1.0, -1.0, 1.0, 1.0]), gl.STATIC_DRAW);

    const texcoordBuffer = gl.createBuffer();
    gl.bindBuffer(gl.ARRAY_BUFFER, texcoordBuffer);
    gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([0.0, 1.0, 1.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 1.0, 1.0, 0.0]), gl.STATIC_DRAW);

    gl.viewport(0, 0, gl.drawingBufferWidth, gl.drawingBufferHeight);
    gl.clearColor(0.0, 0.0, 0.0, 0.0);
    gl.useProgram(program);
    yuvModeLocation = gl.getUniformLocation(program,"u_yuv");
    yuvSamplerLocations = ["u_image","u_u","u_v"].map(name=>gl.getUniformLocation(program,name));
    gl.uniform1i(yuvModeLocation,0);
    gl.uniform1i(yuvSamplerLocations[0],0);
    gl.enableVertexAttribArray(positionLocation);
    gl.bindBuffer(gl.ARRAY_BUFFER, positionBuffer);
    gl.vertexAttribPointer(positionLocation, 2, gl.FLOAT, false, 0, 0);
    gl.enableVertexAttribArray(texcoordLocation);
    gl.bindBuffer(gl.ARRAY_BUFFER, texcoordBuffer);
    gl.vertexAttribPointer(texcoordLocation, 2, gl.FLOAT, false, 0, 0);

    if(!forceBroadway) {
        try {
            decoder = new VideoDecoder({
                output: (frame) => {
                    if (failed || decoder === null) { frame.close(); return; }
                    renderFrame(frame);
                },
                error: (e) => {
                    socketClose("WebCodecs decode failed", true);
                },
            })
        } catch(e) {
            switchToBroadway();
        }
    } else {
        console.log("Forcing to broadway decoder")
        switchToBroadway();
    }

}

// ========== Rendering and Decoder Functions ==========

// Worker output is synchronous; a second decoded-frame queue is unnecessary.
// Each rendered output earns exactly one ACK.
function renderFrame(frame, pictureWidth, pictureHeight) {
    if (failed) { if (frame.close) frame.close(); return; }
    // Match WebCodecs output by its unique local timestamp; Broadway callbacks
    // are synchronous and consume the oldest submitted picture.
    const index = broadwayDecoder !== null ? 0 :
        outstandingFrames.findIndex(entry=>entry.timestamp===Number(frame.timestamp));
    if (index < 0 || index >= outstandingFrames.length) {
        if (frame.close) frame.close();
        socketClose("Unexpected decoder output");
        return;
    }
    const submitted = outstandingFrames[index].submitted;
    const start = performance.now();
    try {
        drawImageToCanvas(frame,pictureWidth,pictureHeight);
        const renderMs = Math.max(0, Math.round(performance.now() - start));
        const decodeMs = Math.max(0, Math.round(start - submitted));
        if (Number.isFinite(decodeMs)) {
            perf.decodeSum += decodeMs;
            perf.decodeSamples++;
            recordLatency('decode',decodeMs);
            perf.decodeMax = Math.max(perf.decodeMax, decodeMs);
        }
        perf.renderSum += renderMs;
        perf.renderSamples++;
        recordLatency('render',renderMs);
        perf.renderMax = Math.max(perf.renderMax, renderMs);
        outstandingFrames.splice(index,1);
        firstRendered = true;
        perf.rendered++;
        const ackMs = Math.max(0,Math.round(performance.now()-submitted));
        perf.ackMax = Math.max(perf.ackMax,ackMs);
        recordLatency('ack',ackMs);
        if (debug) frameCounter++;
        socket.sendObject({action:"ACK"});
    } catch (error) {
        socketClose(error);
    }
}

// An assembled AAP media message is an Annex B access unit. Preserve all
// slices and supplemental NALs; never decode each slice as a separate frame.
function separateNalUnits(data) {
    const units = [];
    let start = -1, header = -1;
    for (let i = 0; i + 2 < data.length; i++) {
        if (data[i] !== 0 || data[i+1] !== 0) continue;
        const prefix = data[i+2] === 1 ? 3 : data[i+2] === 0 && data[i+3] === 1 ? 4 : 0;
        if (!prefix) continue;
        if (header >= 0 && header < i)
            units.push({type:data[header] & 31, bytes:data.subarray(start,i), prefix:header-start});
        start = i;
        header = i + prefix;
        i = header - 1;
    }
    if (header >= 0 && header < data.length)
        units.push({type:data[header] & 31, bytes:data.subarray(start), prefix:header-start});
    return units;
}
function sameNal(a,b) {
    return a && a.length === b.length && a.every((value,i) => value === b[i]);
}
function parameterSet(unit) {
    const bytes = appendByteArray(new Uint8Array([0,0,0,1]),unit.bytes.subarray(unit.prefix));
    if (unit.type === 8) { if (!sameNal(pps,bytes)) pps = bytes; return; }
    if (bytes.length < 8) { socketClose("Incomplete video codec configuration"); return; }
    if (sameNal(sps,bytes)) return;
    if (sps && outstandingFrames.length) {
        socketClose("Codec configuration changed with frames in flight");
        return;
    }
    sps = bytes;
    pps = null;
    waitingForKey = true;
    if (decoder !== null) {
        const profile = Array.from(bytes.subarray(5,8),v=>v.toString(16).padStart(2,'0')).join('');
        try {
            decoder.configure({codec:'avc1.'+profile,codedHeight:height,codedWidth:width,optimizeForLatency:true});
        } catch (error) { socketClose("WebCodecs configuration failed",true); }
    }
}
function videoMagic(data,units) {
    if (failed) return;
    const key = units.some(unit=>unit.type===5);
    if (!units.some(unit=>unit.type>=1&&unit.type<=5)) return;
    if (!sps || !pps || (waitingForKey && !key)) {
        socketClose("Video access unit before valid key/configuration");
        return;
    }
    if (decoder !== null && decoder.decodeQueueSize >= MAX_DECODE_QUEUE) {
        socketClose("Video decoder queue overloaded");
        return;
    }
    if (key) {
        const hasSps=units.some(u=>u.type===7), hasPps=units.some(u=>u.type===8);
        if (!hasSps && !hasPps) {
            const combined = new Uint8Array(sps.length+pps.length+data.length);
            combined.set(sps,0);
            combined.set(pps,sps.length);
            combined.set(data,sps.length+pps.length);
            data = combined;
        } else if (!hasSps || !hasPps) {
            // Prefix only missing configuration; preserve the original access unit.
            // Rebuild only an uncommon partial-config key unit, in canonical
            // SPS/PPS order. Other NALs and all slices remain intact.
            const rest = units.filter(u=>u.type!==7 && u.type!==8);
            const size = rest.reduce((sum,u)=>sum+u.bytes.length,sps.length+pps.length);
            const combined = new Uint8Array(size);
            combined.set(sps,0);
            combined.set(pps,sps.length);
            let offset = sps.length+pps.length;
            for (const unit of rest) {
                combined.set(unit.bytes,offset);
                offset += unit.bytes.length;
            }
            data = combined;
        }
    }
    if (broadwayDecoder !== null && data.byteLength > broadwayDecoder.streamBuffer.length) {
        socketClose("Broadway input exceeds decoder capacity");
        return;
    }
    if (outstandingFrames.length >= MAX_DECODE_QUEUE) {
        socketClose("Too many unacknowledged video frames");
        return;
    }
    waitingForKey = false;
    const submitted = performance.now();
    const timestamp = lastTimestamp = Math.max(lastTimestamp+1,Math.round(submitted*1000));
    outstandingFrames.push({timestamp,submitted});
    perf.outstandingMax = Math.max(perf.outstandingMax,outstandingFrames.length);
    perf.received++;
    try {
        if (decoder !== null) {
            decoder.decode(new EncodedVideoChunk({type:key?'key':'delta',timestamp,data}));
            if (decoder !== null) perf.queueMax = Math.max(perf.queueMax,decoder.decodeQueueSize);
        } else if (broadwayDecoder !== null) {
            broadwayDecoder.decode(data);
        }
    } catch (error) { socketClose("Video access unit decode failed",decoder !== null); }
}

// ========== Socket and Message Handling ==========

function noPong() {
    socketClose("no pong");
}

function checkMediaProgress(now) {
    // A static screen with no outstanding access unit is healthy.
    if (outstandingFrames.length && now-outstandingFrames[0].submitted >= MEDIA_PROGRESS_TIMEOUT_MS) {
        socketClose("Decoder output stalled",decoder !== null);
        return false;
    }
    if (!firstRendered && streamAt !== null && now-streamAt >= FIRST_FRAME_TIMEOUT_MS) {
        socketClose("First video frame timed out");
        return false;
    }
    return true;
}

function heartbeat() {
    if (failed || !socket || socket.readyState !== WebSocket.OPEN) return;
    const now = performance.now();
    if (lastheart !== null)
        perf.heartbeatGapMax = Math.max(perf.heartbeatGapMax, Math.round(now-lastheart));
    // A suspended worker must not resurrect an old decoder with a START
    // before knowing the socket and codec still belong to the current phone.
    // Reuse the main page's single recovery path instead.
    if (lastheart !== null && now - lastheart > PONG_TIMEOUT_MS) {
        socketClose("Heartbeat suspended");
        return;
    }
    lastheart = now;
    if (!checkMediaProgress(now)) return;
    if (pingAt === null) pingAt = now;
    const report = performanceReport(now);
    socket.sendObject(report ? {action:"PING",perf:report} : {action:"PING"});
    if (debug && now-lastStatsAt >= HEARTBEAT_MS) updateFrameCounter();
}



function handleMessage(event) {
    try {
        const dat = new Uint8Array(event.data);
        handleVideoMessage(dat);
    } catch (failure) {
        socketClose(failure);
    }
}

function handleVideoMessage(dat) {
    if (failed || dat.length < 4) return;
    if (dat.length === 5 && dat[0] === 0 && dat[1] === 0 && dat[2] === 0 && dat[3] === 0 && dat[4] === 31) {
        lastPongAt = performance.now();
        if (pingAt !== null) {
            perf.rttMax = Math.max(perf.rttMax,Math.round(Math.max(0,performance.now()-pingAt)));
            pingAt = null;
        }
        clearTimeout(pongtimer);
        pongtimer = setTimeout(noPong,PONG_TIMEOUT_MS);
        return;
    }
    // Common delta frames need no full payload scan. The AAP assembler
    // already supplies the entire access unit; preserve its bytes unchanged.
    const prefix = dat[0]===0 && dat[1]===0 ? (dat[2]===1 ? 3 : dat[2]===0 && dat[3]===1 ? 4 : 0) : 0;
    if (prefix && (dat[prefix]&31)===1) {
        videoMagic(dat,[{type:1}]);
        return;
    }
    const units = separateNalUnits(dat);
    for (const unit of units) {
        if (unit.type===7 || unit.type===8) parameterSet(unit);
        if (failed) return;
    }
    videoMagic(dat,units);
}

let connectTimer, streamStarted = false;

function startStreamIfReady() {
    if (failed || !initted || streamStarted || !socket || socket.readyState !== WebSocket.OPEN) return;
    streamStarted = true;
    streamAt = performance.now();
    perfAt = streamAt;
    lastStatsAt = streamAt;
    clearTimeout(connectTimer);
    socket.sendObject({action: "START"});
    if (failed) return;
    socket.sendObject({action: "NIGHT", value: night});
    if (failed) return;
    heartbeat();
    if (failed) return;
    heart = setInterval(heartbeat, HEARTBEAT_MS);
    pongtimer = setTimeout(noPong, PONG_TIMEOUT_MS);
}

function startSocket() {
    socket = new WebSocket(`wss://api.androidwheels.com:${port}${projectionRevision === null ? '' : '?projection=' + encodeURIComponent(projectionRevision)}`);
    connectTimer = setTimeout(() => socketClose("Video connection initialization timed out"), CONNECT_TIMEOUT_MS);
    socket.sendObject = (obj) => {
        try {
            socket.send(JSON.stringify(obj));
        }
        catch (e)
        {
            socketClose(e);
        }
    }

    socket.binaryType = "arraybuffer";
    socket.addEventListener('open', startStreamIfReady);

    socket.addEventListener('close', socketClose);
    socket.addEventListener('error', socketClose);
    socket.addEventListener('message', event => { if (streamStarted && !failed) handleMessage(event); });
}

function recoveryReason(reason) {
    switch (reason) {
        case "no pong": return "webaa:pong_timeout";
        case "Heartbeat suspended": return "webaa:heartbeat_suspended";
        case "Browser resumed without fresh heartbeat": return "webaa:resume_stale";
        case "Decoder output stalled": return "webaa:decoder_stalled";
        case "First video frame timed out": return "webaa:first_frame_timeout";
        case "Video decoder queue overloaded":
        case "Too many unacknowledged video frames": return "webaa:decoder_backlog";
        case "Video connection initialization timed out": return "webaa:init_timeout";
        default: return "webaa:worker_recovery";
    }
}

function socketClose(reason, fallback = false) {
    if (failed) return;
    failed = true;
    clearTimeout(connectTimer);
    clearInterval(heart);
    clearTimeout(pongtimer);
    releaseDecoder();
    broadwayDecoder = null;
    if (gl && texture) { gl.deleteTexture(texture); texture = null; }
    if (gl && yuvTextures) for (const tex of yuvTextures) gl.deleteTexture(tex);
    yuvTextures = null;
    if (socket && socket.readyState < WebSocket.CLOSING) {
        if (socket.readyState === WebSocket.OPEN) {
            const gap = lastheart === null ? 0 : Math.min(10000000,
                Math.max(perf.heartbeatGapMax, Math.round(performance.now()-lastheart)));
            socket.close(1000, recoveryReason(reason) + (gap > 0 ? ";gap=" + gap : ""));
        } else socket.close();
    }
    // The main page owns recovery because the HTTP endpoint supplies the current port and geometry.
    const error = typeof reason === 'string' ? reason : "Lost connection to phone";
    self.postMessage(fallback ? {error,fallback:true} : {error});
}

// Configure using the actual SPS, not a synthetic 1080p sample. Runtime
// failure uses the same page recovery with a fresh Broadway/keyframe stream.
function canUseWebCodecs() {
    return typeof VideoDecoder === 'function' && typeof EncodedVideoChunk === 'function';
}

let appVersion = 22;
let initted = false, initializing = false, projectionRevision = null;

function messageHandler(message) {
    if (message.data.action === 'RESUME') {
        if (failed) return;
        // A focus/pageshow notification during handshake is not a failure.
        // The existing connection timeout owns initialization.
        if (!streamStarted) return;
        if (performance.now() - (lastPongAt ?? lastheart) > PONG_TIMEOUT_MS)
            socketClose("Browser resumed without fresh heartbeat");
        else heartbeat();
        return;
    }
    if (message.data.action === 'NIGHT') night = message.data.value;
    // Do not queue arbitrary touches or control messages before projection.
    // NIGHT is retained above and sent when the stream starts.
    if (streamStarted && !failed && socket && socket.readyState === WebSocket.OPEN) {
        const {queuedAt,dragToken,...control} = message.data;
        const touch = control.action === "DOWN" || control.action === "UP" || control.action === "DRAG";
        const allowed = !touch || (control.action === "DOWN" ? firstRendered && !inputActive : inputActive);
        if (allowed && Number.isFinite(queuedAt)) {
            const wait = Math.max(0,Date.now()-queuedAt);
            perf.inputMax = Math.max(perf.inputMax,wait);
            recordLatency('input',wait);
        }
        if (allowed) {
            if (control.action === "DOWN") inputActive = true;
            else if (control.action === "UP") inputActive = false;
            socket.sendObject(control);
        }
    }
    if (Number.isSafeInteger(message.data.dragToken))
        self.postMessage({dragReady:message.data.dragToken});
}

self.addEventListener('message', async (message) => {
    if (message.data.action !== 'INIT') {
        messageHandler(message);
        return;
    }
    if (initializing || failed) return;
    initializing = true;
    port = message.data.port;
    projectionRevision = Number.isSafeInteger(message.data.projection) ? message.data.projection : null;
    debug = Boolean(message.data.debug);
    appVersion = parseInt(message.data.appVersion);

    try {
        startSocket();
        let useBroadway = Boolean(message.data.broadway);
        if (!useBroadway) useBroadway = !(await canUseWebCodecs());
        if (failed) return;
        initCanvas(message.data.canvas, useBroadway);
        initted = true;
        startStreamIfReady();
    } catch (error) {
        socketClose(error);
    }
});
