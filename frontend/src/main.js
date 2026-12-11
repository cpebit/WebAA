const latestVersion = 2,
    logElement = document.getElementById('log'),
    warningElement = document.getElementById('warning'),
    bodyElement = document.querySelector('body'),
    supportedWebCodec = true, //ToDo consider if older browser should be supported or not, ones without WebCodec, since Tesla does support this might not be needed.
    apiEndpoint = "https://api.androidwheels.com:8081/getsocketport";

let canvasElement = document.querySelector('canvas'), demuxDecodeWorker = null,
    activeWidth, activeHeight, videoGeometry, activeTouchId = null, lastTouchPoint,
    appVersion = 0,
    offscreen = null,
    debug = false,
    usebt = true,
    width,
    height,
    controller,
    port,
    lastDragAt=-Infinity, preferBroadway=false, dragSequence=0, dragInFlight=null, pendingDrag=null,

    recoveryScheduled = false, retryTimer, warningTimer, pairingActive = false, browserResumed = false, browserSuspended = false,
    networkRetryMs = 2000,
    sessionGeneration = null, projectionRevision = null, viewportReportTimer, lastViewportReport = '', viewportRequest = null;

const videoViewport = document.createElement('div');
canvasElement.parentNode.insertBefore(videoViewport, canvasElement);
videoViewport.appendChild(canvasElement);
Object.assign(videoViewport.style, {position:'relative', overflow:'hidden', flex:'none', touchAction:'none', display:'none'});
Object.assign(canvasElement.style, {position:'absolute', maxWidth:'none', maxHeight:'none', touchAction:'none', display:'none'});

function browserViewport(visible = true) {
    // Layout viewport drives AAP; visual viewport is only for positioning the canvas.
    // Chrome's software keyboard shrinks the latter, not the former.
    const visual = window.visualViewport;
    const useVisual = visible && visual && Math.abs(visual.scale - 1) < 0.01
        && visual.width > 0 && visual.height > 0;
    return {w: Math.max(1, Math.round(useVisual ? visual.width : window.innerWidth)),
        h: Math.max(1, Math.round(useVisual ? visual.height : window.innerHeight)),
        x: useVisual ? visual.offsetLeft : 0, y: useVisual ? visual.offsetTop : 0,
        dpr: Number.isFinite(window.devicePixelRatio) && window.devicePixelRatio > 0 ? window.devicePixelRatio : 1};
}

function socketPortUrl(view = browserViewport(false), generation = null, wait = 0) {
    const base = `${apiEndpoint}?w=${view.w}&h=${view.h}&webcodec=${supportedWebCodec}&dpr=${view.dpr}&wait=${wait}&client=91`;
    return generation === null ? base : base + '&generation=' + encodeURIComponent(generation);
}

function updateVideoLayout() {
    if (!width || !height) return;
    const cw = activeWidth > 0 && activeWidth <= width ? activeWidth : width;
    const ch = activeHeight > 0 && activeHeight <= height ? activeHeight : height;
    const cropX = (width - cw) / 2, cropY = (height - ch) / 2;
    const view = browserViewport();
    const scale = Math.min(view.w / cw, view.h / ch);
    const layoutKey = [width,height,cw,ch,view.w,view.h,view.x,view.y].join(':');
    if (videoGeometry && videoGeometry.layoutKey === layoutKey) return;
    videoViewport.style.position = 'fixed';
    videoViewport.style.left = (view.x + (view.w - cw * scale) / 2) + 'px';
    videoViewport.style.top = (view.y + (view.h - ch * scale) / 2) + 'px';
    videoGeometry = {cw,ch,layoutKey};
    videoViewport.style.width = (cw * scale) + 'px';
    videoViewport.style.height = (ch * scale) + 'px';
    canvasElement.style.left = (-cropX * scale) + 'px';
    canvasElement.style.top = (-cropY * scale) + 'px';
    canvasElement.style.width = (width * scale) + 'px';
    canvasElement.style.height = (height * scale) + 'px';
}

function videoPoint(touch, clamp = false) {
    if (!touch || !videoGeometry || videoViewport.style.display === 'none') return null;
    const rect = videoGeometry.rect || (videoGeometry.rect = videoViewport.getBoundingClientRect());
    if (rect.width <= 0 || rect.height <= 0) return null;
    const nx = (touch.clientX - rect.left) / rect.width;
    const ny = (touch.clientY - rect.top) / rect.height;
    if (!clamp && (nx < 0 || ny < 0 || nx > 1 || ny > 1)) return null;
    if (!Number.isFinite(nx) || !Number.isFinite(ny)) return null;
    // AAP InputReport coordinates are relative to the active video content.
    // Codec margins are only a rendering offset; do not add them to touch.
    const {cw, ch} = videoGeometry;
    return {
        X: Math.max(0, Math.min(cw - 1, Math.floor(nx * cw))),
        Y: Math.max(0, Math.min(ch - 1, Math.floor(ny * ch)))
    };
}
function reportViewport() {
    if (!offscreen || sessionGeneration === null || recoveryScheduled || document.hidden || viewportRequest) return;
    const view = browserViewport(false), key = [view.w, view.h, view.dpr].join(':');
    if (key === lastViewportReport || view.w < 160 || view.h < 120) return;
    const request = new AbortController();
    viewportRequest = request;
    const timeout = setTimeout(() => request.abort(), 5000);
    fetch(socketPortUrl(view, sessionGeneration), {signal: request.signal, cache: 'no-store'})
        .then(response => { if (viewportRequest === request && response.ok) lastViewportReport = key; })
        .catch(() => {}) // Current geometry stays intact; a later resize can retry.
        .finally(() => {
            clearTimeout(timeout);
            if (viewportRequest !== request) return;
            viewportRequest = null;
            const current = browserViewport(false);
            if ([current.w, current.h, current.dpr].join(':') !== key) scheduleViewportReport();
        });
}

function scheduleViewportReport() {
    clearTimeout(viewportReportTimer);
    if (!document.hidden && offscreen && !recoveryScheduled)
        viewportReportTimer = setTimeout(reportViewport, 700);
}

function viewportChanged() {
    updateVideoLayout();
    scheduleViewportReport();
}
window.addEventListener('resize', viewportChanged);
if (window.visualViewport) {
    window.visualViewport.addEventListener('resize', viewportChanged);
    window.visualViewport.addEventListener('scroll', viewportChanged);
}
function resumeBrowser() {
    if (document.hidden) return;
    browserSuspended = false;
    browserResumed = true;
    networkRetryMs = 2000;
    viewportChanged();
    if (recoveryScheduled) {
        clearTimeout(retryTimer);
        recoveryScheduled = false;
    }
    if (!offscreen) checkPhone();
    else if (demuxDecodeWorker) demuxDecodeWorker.postMessage({action:'RESUME'});
}
window.addEventListener('pageshow', resumeBrowser);
document.addEventListener('resume', resumeBrowser);
// A live stream keeps the 92 lifecycle; focus/online only retry a missing stream.
window.addEventListener('focus', () => { if (!offscreen) resumeBrowser(); });
window.addEventListener('online', () => { if (!offscreen) resumeBrowser(); });
function pauseBrowserRequests() {
    clearTimeout(viewportReportTimer);
    if (viewportRequest) {
        const pendingViewport = viewportRequest;
        viewportRequest = null;
        pendingViewport.abort();
    }
    clearTimeout(retryTimer);
    recoveryScheduled = false;
    if (controller) {
        const pending = controller;
        controller = null;
        pending.abort();
    }
}

// Hidden alone is not a reason to tear down a healthy projection. Freeze
// and pagehide are stronger lifecycle transitions: release media through
// the existing recovery path and resume only when the page is visible.
function suspendBrowser() {
    browserSuspended = true;
    pauseBrowserRequests();
    if (demuxDecodeWorker) recoverBrowser(demuxDecodeWorker);
}
window.addEventListener('pagehide', suspendBrowser);
document.addEventListener('freeze', suspendBrowser);
document.addEventListener('visibilitychange', () => {
    if (document.hidden) pauseBrowserRequests();
    else resumeBrowser();
});




const browserLanguage = ((typeof navigator !== 'undefined' && navigator.language) || 'en').toLowerCase();
const browserText = browserLanguage.startsWith('uk') ? {
    waiting:'Запустіть WebAA та підключіться до точки доступу телефона.',
    connecting:'Підключення Android Auto…', pairTitle:'Спарювання браузера',
    pairHint:'Або введіть PIN із WebAA.',
    qrHint:'Відскануйте QR у WebAA.', qrOpen:'Відкрити у WebAA', qrRefresh:'Оновити QR', qrExpired:'QR недійсний або прострочений. Оновіть його.', qrRequest:'Запит',
    code:'Код із 8 цифр', pair:'Підключити', retry:'Перевірити підключення',
    rejected:'Код відхилено або прострочено. Отримайте новий код у WebAA.',
    unavailable:'Сервер недоступний. Перевірте WebAA та спробуйте ще раз.',
    incompatible:'Несумісна відповідь WebAA. Перевірте версію застосунку та адресу.'
} : browserLanguage.startsWith('de') ? {
    waiting:'WebAA starten und mit dem Hotspot des Telefons verbinden.',
    connecting:'Android Auto wird verbunden…', pairTitle:'Browser koppeln',
    pairHint:'Oder PIN aus WebAA eingeben.',
    qrHint:'QR in WebAA scannen.', qrOpen:'In WebAA öffnen', qrRefresh:'QR erneuern', qrExpired:'QR ungültig oder abgelaufen. Bitte erneuern.', qrRequest:'Anfrage',
    code:'8-stelliger Code', pair:'Verbinden', retry:'Verbindung prüfen',
    rejected:'Code abgelehnt oder abgelaufen. Neuen Code in WebAA erstellen.',
    unavailable:'Server nicht erreichbar. WebAA prüfen und erneut versuchen.',
    incompatible:'Inkompatible WebAA-Antwort. Version und Adresse prüfen.'
} : {
    waiting:"Connect to your phone's hotspot and start WebAA.",
    connecting:'Connecting Android Auto…', pairTitle:'Pair browser',
    pairHint:'Or enter the PIN from WebAA.',
    qrHint:'Scan the QR in WebAA.', qrOpen:'Open in WebAA', qrRefresh:'Refresh QR', qrExpired:'QR invalid or expired. Refresh it.', qrRequest:'Request',
    code:'8-digit code', pair:'Connect', retry:'Check connection',
    rejected:'Code rejected or expired. Generate a new code in WebAA.',
    unavailable:'Server unavailable. Check WebAA and try again.',
    incompatible:'Incompatible WebAA response. Check the app version and address.'
};

function showBrowserStatus(message) {
    const info = document.getElementById('info');
    info.className = '';
    info.textContent = message;
}

async function checkPhone() {
    if (offscreen || controller || recoveryScheduled || pairingActive || document.hidden || browserSuspended) return;
    clearTimeout(retryTimer);
    const request = new AbortController();
    controller = request;
    // Embedded startup can finish on the same HTTPS connection even if the
    // hotspot's DNS/upstream changes before a second request. Keep viewport
    // reports and hosted compatibility requests nonblocking.
    const embedded = apiEndpoint.startsWith('/');
    const wait = setTimeout(() => request.abort(), embedded ? 15000 : 5000);
    const initialViewport = browserViewport(false);
    let delay = networkRetryMs, retry = true, reachedPhone = false;
    try {
        const response = await fetch(socketPortUrl(initialViewport,null,embedded ? 12 : 0)
            + (browserResumed ? '&resume=1' : ''), {method:'get',signal:request.signal,cache:'no-store'});
        if (controller !== request) return;
        reachedPhone = true;
        networkRetryMs = delay = 2000;
        if (response.status === 401 && embedded) {
            controller = null;
            showPairing();
            return;
        }
        if (response.status === 503) {
            showBrowserStatus(browserText.connecting);
            delay = 1000;
            return;
        }
        if (!response.ok) throw new Error('WebAA HTTP '+response.status);
        const data = await response.text();
        if (controller !== request || document.hidden || browserSuspended) return;
        const json = parsePhoneResponse(data);
        if (json === null || !videoDimensions(json) || !Number.isInteger(json.port)
                || json.port < 1 || json.port > 65535) {
            showBrowserStatus(browserText.incompatible);
            return;
        }
        browserResumed = false;
        lastViewportReport = [initialViewport.w,initialViewport.h,initialViewport.dpr].join(':');
        // Keep request ownership until Worker construction is complete.
        postWorkerMessages(json);
        retry = !offscreen;
        if (!retry) scheduleViewportReport();
    } catch (error) {
        if (controller !== request) return;
        if (demuxDecodeWorker) {
            recoverBrowser(demuxDecodeWorker);
            return;
        }
        if (!reachedPhone) {
            showBrowserStatus(browserText.unavailable);
            networkRetryMs = Math.min(8000,delay*2);
        } else {
            showBrowserStatus(browserText.connecting);
        }
    } finally {
        clearTimeout(wait);
        if (controller === request) {
            controller = null;
            if (retry && !offscreen && !recoveryScheduled && !pairingActive
                    && !document.hidden && !browserSuspended)
                retryTimer = setTimeout(checkPhone,delay);
        }
    }
}

function showPairing() {
    if (pairingActive) return;
    pairingActive = true;
    const info = document.getElementById('info');
    info.textContent = '';
    info.className = 'pairing-active';
    const form = document.createElement('form');
    form.className = 'pairing-form';
    const title = document.createElement('h1');
    title.textContent = browserText.pairTitle;
    const hint = document.createElement('p');
    hint.className = 'pairing-pin-hint';
    hint.textContent = browserText.pairHint;
    const input = document.createElement('input');
    input.type = 'text';
    input.inputMode = 'numeric';
    input.maxLength = 8;
    input.pattern = '[0-9]{8}';
    input.required = true;
    input.autocomplete = 'one-time-code';
    input.setAttribute('aria-label', browserText.code);
    input.placeholder = browserText.code;
    const button = document.createElement('button');
    button.type = 'submit';
    button.textContent = browserText.pair;
    const retry = document.createElement('button');
    retry.type = 'button';
    retry.className = 'pairing-retry';
    retry.textContent = browserText.retry;
    const status = document.createElement('p');
    status.className = 'pairing-status';
    status.setAttribute('role', 'status');
    form.append(title, hint, input, button, retry, status);
    const qrPanel = document.createElement('div');
    qrPanel.className = 'pairing-qr';
    const qrHint = document.createElement('p');
    qrHint.textContent = browserText.qrHint;
    const qr = document.createElement('img');
    qr.alt = 'QR';
    qr.hidden = true;
    const qrRequest = document.createElement('p');
    const openApp = document.createElement('a');
    openApp.textContent = browserText.qrOpen;
    openApp.hidden = true;
    const refreshQr = document.createElement('button');
    refreshQr.type = 'button';
    refreshQr.className = 'pairing-retry';
    refreshQr.textContent = browserText.qrRefresh;
    const qrStatus = document.createElement('p');
    qrStatus.className = 'pairing-status';
    qrStatus.setAttribute('role', 'status');
    qrPanel.append(qrHint, qr, qrRequest, openApp, refreshQr, qrStatus);
    form.appendChild(qrPanel);
    info.appendChild(form);

    let finished = false, challenge = null, qrTimer = null, qrBusy = false, qrRequestController = null;
    function closePairing() {
        if (finished) return;
        finished = true;
        pairingActive = false;
        clearTimeout(qrTimer);
        if (qrRequestController) qrRequestController.abort();
        challenge = null;
        qr.removeAttribute('src');
        openApp.removeAttribute('href');
        document.removeEventListener('visibilitychange', onPairVisibility);
        showBrowserStatus(browserText.connecting);
        checkPhone();
    }
    function scheduleQr(delay) {
        clearTimeout(qrTimer);
        if (!finished && !document.hidden) qrTimer = setTimeout(updateQr, delay);
    }
    function onPairVisibility() {
        if (document.hidden) clearTimeout(qrTimer);
        else scheduleQr(0);
    }
    document.addEventListener('visibilitychange', onPairVisibility);
    async function updateQr() {
        if (finished || document.hidden || qrBusy) return;
        if (button.disabled) { scheduleQr(2000); return; }
        qrBusy = true;
        refreshQr.disabled = true;
        const request = new AbortController();
        qrRequestController = request;
        const timeout = setTimeout(() => request.abort(), 5000);
        try {
            const headers = challenge ? {'X-WebAA-Pairing-Id':challenge.id, 'X-WebAA-Pairing-Proof':challenge.proof} : {};
            const response = await fetch(challenge ? '/pair/redeem' : '/pair/challenge',
                {method:'POST', credentials:'same-origin', headers, cache:'no-store', signal:request.signal});
            if (finished) return;
            if (challenge) {
                if (response.status === 204) { closePairing(); return; }
                if (response.status === 202) { scheduleQr(2000); return; }
                if (response.status === 403) {
                    challenge = null;
                    qr.hidden = openApp.hidden = true;
                    qr.removeAttribute('src');
                    qrRequest.textContent = '';
                    openApp.removeAttribute('href');
                    qrStatus.textContent = browserText.qrExpired;
                    scheduleQr(2000);
                    return;
                }
                throw new Error('QR redeem failed');
            }
            if (response.status === 429) {
                qrStatus.textContent = browserText.unavailable;
                scheduleQr(5000);
                return;
            }
            if (!response.ok) throw new Error('QR challenge failed');
            const data = await response.json();
            if (finished) return;
            if (!data || !/^[A-Za-z0-9_-]{43}$/.test(data.id) || !/^[A-Za-z0-9_-]{43}$/.test(data.proof)
                    || data.uri !== 'webaa-pair://approve/' + data.id
                    || typeof data.qr !== 'string' || data.qr.length > 100000 || !/^[A-Za-z0-9+/=]+$/.test(data.qr))
                throw new Error('Invalid QR challenge');
            challenge = data;
            qr.src = 'data:image/svg+xml;base64,' + data.qr;
            qr.hidden = false;
            qrRequest.textContent = browserText.qrRequest + ': ' + data.id.slice(-6);
            refreshQr.hidden = false;
            openApp.href = data.uri;
            // Desktop/Tesla browsers still use the visible QR. The deep link is
            // useful only on Android, and never invoked automatically.
            openApp.hidden = typeof navigator === 'undefined' || !/Android/i.test(navigator.userAgent || '');
            qrStatus.textContent = '';
            scheduleQr(2000);
        } catch (error) {
            if (!finished) {
                qrStatus.textContent = browserText.unavailable;
                scheduleQr(5000);
            }
        } finally {
            clearTimeout(timeout);
            qrRequestController = null;
            qrBusy = false;
            refreshQr.disabled = false;
        }
    }
    refreshQr.addEventListener('click', () => {
        if (!finished && !qrBusy) scheduleQr(0);
    });
    scheduleQr(0);
    retry.addEventListener('click', () => {
        if (button.disabled || finished) return;
        // Recheck connection using the existing challenge instead of consuming
        // another server slot on every click.
        if (qrBusy) return;
        if (challenge) scheduleQr(0);
        else closePairing();
    });
    form.addEventListener('submit', async event => {
        event.preventDefault();
        if (finished || button.disabled || !/^[0-9]{8}$/.test(input.value)) return;
        button.disabled = retry.disabled = true;
        status.textContent = '';
        const value = input.value;
        input.value = '';
        const request = new AbortController();
        const timeout = setTimeout(() => request.abort(), 5000);
        try {
            const response = await fetch('/pair', {method:'POST', credentials:'same-origin',
                headers:{'X-WebAA-Pairing-Code':value}, cache:'no-store', signal:request.signal});
            if (finished) return;
            if (!response.ok) {
                status.textContent = response.status === 403 ? browserText.rejected : browserText.unavailable;
                return;
            }
            closePairing();
        } catch (failure) {
            status.textContent = browserText.unavailable;
        } finally {
            clearTimeout(timeout);
            button.disabled = retry.disabled = false;
        }
    });
}

function recoverBrowser(worker) {
    if (worker !== demuxDecodeWorker || recoveryScheduled) return;
    recoveryScheduled = true;
    activeTouchId = null;
    lastTouchPoint = null;
    dragInFlight = pendingDrag = null;
    clearTimeout(viewportReportTimer);
    clearTimeout(warningTimer);
    clearTimeout(retryTimer);
    if (viewportRequest) viewportRequest.abort();
    viewportRequest = null;
    if (controller) controller.abort();
    controller = null;
    worker.terminate();
    demuxDecodeWorker = null;
    stopAudio();
    document.getElementById('muteicon').style.display = 'none';
    // A transferred canvas cannot be transferred a second time. Replace only
    // that element, not the page, and fetch the current generation/geometry.
    const replacement = canvasElement.cloneNode(false);
    canvasElement.parentNode.replaceChild(replacement, canvasElement);
    canvasElement = replacement;
    offscreen = null;
    videoGeometry = null;
    sessionGeneration = projectionRevision = null;
    width = height = activeWidth = activeHeight = 0;
    lastViewportReport = '';
    videoViewport.style.display = 'none';
    warningElement.style.display = 'none';
    logElement.innerText = '';
    showBrowserStatus(browserText.connecting);
    document.getElementById('info').style.display = 'block';
    if (document.hidden || browserSuspended) {
        recoveryScheduled = false;
        return;
    }
    retryTimer = setTimeout(() => {
        recoveryScheduled = false;
        checkPhone();
    }, 1000);
}

function findGetParameter(parameterName) {
    var result = null,
        tmp = [];
    location.search
        .substring(1)
        .split("&")
        .forEach(function (item) {
            tmp = item.split("=");
            if (tmp[0] === parameterName) result = decodeURIComponent(tmp[1]);
        });
    return result;
}

function videoDimensions(json) {
    const modes = {1:[1280,720], 2:[1920,1080], 3:[720,1280], 4:[1080,1920]};
    const dimensions = modes[json.resolution];
    if (!dimensions || !Array.isArray(dimensions)) return null;
    if (json.codedWidth !== undefined && (json.codedWidth !== dimensions[0] || json.codedHeight !== dimensions[1])) return null;
    return dimensions;
}

function projectionSuffix() {
    return projectionRevision === null ? "" : "?projection=" + encodeURIComponent(projectionRevision);
}

function postWorkerMessages(json) {
    if (json.hasOwnProperty("wrongresolution")) {
        alert("Browser resolution doesn't match app resolution. Updating values and restarting app.");
        location.reload();
        return;
    }
    if (json.hasOwnProperty("debug")) {
        debug = json.debug;
    }
    if (json.hasOwnProperty("usebt")) {
        usebt = json.usebt;
    }
    port = json.port;
    sessionGeneration = Number.isSafeInteger(json.generation) ? json.generation : null;
    projectionRevision = Number.isSafeInteger(json.projection) ? json.projection : null;
    const dimensions = videoDimensions(json);
    if (dimensions) {
        [width, height] = dimensions;
    } else {
        warningElement.innerText = "Unsupported video mode. Select Smart Auto, 720p or 1080p in WebAA.";
        warningElement.style.display = "block";
        return;
    }
    if (json.hasOwnProperty("buildversion")) {
        appVersion = parseInt(json.buildversion);
        if (latestVersion > parseInt(json.buildversion)) {
            if (parseInt(localStorage.getItem("showupdate")) !== latestVersion) {
                alert("There is a new version in playsotre, please update your app.");
                localStorage.setItem("showupdate", latestVersion);
            }
        }
    }

    if (appVersion <= 22) {
        alert("You need to run WebAA 2.3 or newer to use this page, please update.");
        return;
    }

    const forceBroadway = preferBroadway || findGetParameter("broadway") === "1";


    activeWidth = Number(json.width);
    activeHeight = Number(json.height);
    updateVideoLayout();
    canvasElement.width = width;
    canvasElement.height = height;

    const worker = new Worker("./async_decoder.js");
    demuxDecodeWorker = worker;
    try {
        offscreen = canvasElement.transferControlToOffscreen();
    } catch (error) {
        recoverBrowser(worker);
        return;
    }

    document.getElementById("muteicon").style.display = usebt ? "none" : "block";

    worker.addEventListener("error", () => recoverBrowser(worker));
    worker.addEventListener("message", function (e) {
        if (worker !== demuxDecodeWorker || recoveryScheduled) return;

        if (Number.isSafeInteger(e.data.dragReady)) {
            if (dragInFlight === e.data.dragReady) {
                dragInFlight = null;
                flushDrag();
            }
            return;
        }

        if (e.data.hasOwnProperty('error')) {
            if (e.data.fallback === true) preferBroadway = true;
            recoverBrowser(worker);
            return;
        }

        if (e.data.hasOwnProperty('warning')) {
            warningElement.style.display="block";
            logElement.style.display="none";
            warningElement.innerText=e.data.warning;
            clearTimeout(warningTimer);
            warningTimer = setTimeout(function (){
                if (worker !== demuxDecodeWorker) return;
                warningElement.style.display="none";
                logElement.style.display="block";
            },2000);
        }

        if (debug && Number.isFinite(e.data.fps)) {
            logElement.innerText = `${height}p - FPS ${e.data.fps}, decoder que: ${e.data.decodeQueueSize}, pendingFrame: ${e.data.pendingFrames}`;
        }

    });

    try {
        worker.postMessage({canvas: offscreen, port: port, action: 'INIT', appVersion: appVersion,
            broadway: forceBroadway, debug: debug, projection: projectionRevision}, [offscreen]);
        worker.postMessage({action: "NIGHT", value: Boolean(colorScheme && colorScheme.matches)});
    } catch (error) {
        recoverBrowser(worker);
        return;
    }

    videoViewport.style.display = "block";
    canvasElement.style.display = "block";
    updateVideoLayout();
    document.getElementById("info").style.display = "none";
}

const colorScheme = window.matchMedia ? window.matchMedia('(prefers-color-scheme: dark)') : null;
if (colorScheme && colorScheme.addEventListener) colorScheme.addEventListener('change', event => {
    if (demuxDecodeWorker && !recoveryScheduled)
        demuxDecodeWorker.postMessage({action: "NIGHT", value: event.matches});
});

function parsePhoneResponse(data) {
    try {
        const value = JSON.parse(data);
        return value !== null && typeof value === 'object' ? value : null;
    } catch (error) {
        return null;
    }
}


function startInput(event, contact, id) {
    if (recoveryScheduled || !offscreen) return false;
    if (activeTouchId !== null) return false;
    const point = videoPoint(contact);
    if (!point) return false;
    if (event.cancelable) event.preventDefault();
    activeTouchId = id;
    lastTouchPoint = point;
    lastDragAt = -Infinity;
    dragInFlight = pendingDrag = null;
    demuxDecodeWorker.postMessage({action:"DOWN", ...point, queuedAt:Date.now(), input: event.type.startsWith('touch') ? 'touch' :
        event.type.startsWith('pointer') ? 'pointer' : 'mouse'});
    if (!audiostart && !usebt)
    {
        try {
            mediaPCM = new PCMPlayer({
                encoding: '16bitInt',
                channels: 2,
                sampleRate: 48000
            });
            ttsPCM = new PCMPlayer({
                encoding: '16bitInt',
                channels: 1,
                sampleRate: 16000
            });
            startAudio();
            audiostart = true;
            document.getElementById("muteicon").style.display = "none";
        } catch (error) {
            stopAudio();
            console.warn("Audio initialization failed", error);
            document.getElementById("muteicon").style.display = "block";
        }

    }

    return true;
}
function finishInput(event, contact, id) {
    if (recoveryScheduled || activeTouchId === null || id !== activeTouchId) return;
    const point = videoPoint(contact, true) || lastTouchPoint;
    if (event.cancelable) event.preventDefault();
    flushDrag(true);
    activeTouchId = null;
    lastTouchPoint = null;
    dragInFlight = pendingDrag = null;
    if (point) demuxDecodeWorker.postMessage({action:"UP", ...point, queuedAt:Date.now()});
}
function flushDrag(force = false) {
    if (!pendingDrag || recoveryScheduled || activeTouchId === null ||
            (!force && dragInFlight !== null)) return;
    const move = pendingDrag;
    pendingDrag = null;
    dragInFlight = ++dragSequence;
    lastDragAt = Date.now();
    demuxDecodeWorker.postMessage({...move,dragToken:dragInFlight});
}
function moveInput(event, contact, id) {
    if (recoveryScheduled || activeTouchId === null || id !== activeTouchId) return;
    if (event.cancelable) event.preventDefault();
    const point = videoPoint(contact,true);
    if (!point || (lastTouchPoint && point.X===lastTouchPoint.X && point.Y===lastTouchPoint.Y)) return;
    lastTouchPoint = point;
    pendingDrag = {action:"DRAG",...point,queuedAt:Date.now()};
    if (Date.now()-lastDragAt>=16) flushDrag();
}

function findTouch(touches,id) {
    for (let i=0;i<touches.length;i++) if (touches[i].identifier===id) return touches[i];
    return null;
}

// Tesla's upstream client uses native Touch Events. A PointerEvent constructor
// alone does not prove that its touch events are delivered as pointer events.
const nativeTouch = 'ontouchstart' in window ||
    (typeof navigator !== 'undefined' && navigator.maxTouchPoints > 0);
if (!nativeTouch && window.PointerEvent) {
    bodyElement.addEventListener('pointerdown', event => {
        if (event.button !== 0 || !startInput(event, event, event.pointerId)) return;
        try { videoViewport.setPointerCapture(event.pointerId); } catch (error) { /* optional capture */ }
    });
    bodyElement.addEventListener('pointermove', event => moveInput(event, event, event.pointerId));
    bodyElement.addEventListener('pointerup', event => finishInput(event, event, event.pointerId));
    bodyElement.addEventListener('pointercancel', event => finishInput(event, null, event.pointerId));
    videoViewport.addEventListener('lostpointercapture', event => finishInput(event, null, event.pointerId));
} else if (nativeTouch) {
    bodyElement.addEventListener('touchstart', event => {
        const touch = event.changedTouches[0] || event.touches[0];
        if (touch) startInput(event, touch, touch.identifier);
    }, {passive:false});
    const finishTouch = event => {
        const touch = findTouch(event.changedTouches,activeTouchId);
        if (touch) finishInput(event, event.type === 'touchcancel' ? null : touch, touch.identifier);
    };
    bodyElement.addEventListener('touchend', finishTouch, {passive:false});
    bodyElement.addEventListener('touchcancel', finishTouch, {passive:false});
    bodyElement.addEventListener('touchmove', event => {
        const touch = findTouch(event.touches,activeTouchId);
        if (touch) moveInput(event, touch, touch.identifier);
    }, {passive:false});
} else {
    bodyElement.addEventListener('mousedown', event => {
        if (event.button === 0) startInput(event, event, 0);
    });
    window.addEventListener('mousemove', event => moveInput(event, event, 0));
    window.addEventListener('mouseup', event => finishInput(event, event, 0));
}


showBrowserStatus(browserText.waiting);
checkPhone();

let audiostart=false;
let mediaPCM;
let ttsPCM;
let mediaPCMSocket;
let ttsPCMSocket;


function startAudio(){
    const media = mediaPCMSocket = new WebSocket(`wss://api.androidwheels.com:${port+1}${projectionSuffix()}`);
    const tts = ttsPCMSocket = new WebSocket(`wss://api.androidwheels.com:${port+2}${projectionSuffix()}`);
    media.binaryType = tts.binaryType = "arraybuffer";
    media.addEventListener('message', event => {
        if (media === mediaPCMSocket && mediaPCM && !recoveryScheduled)
            feedAudio(mediaPCM, event.data);
    });
    tts.addEventListener('message', event => {
        if (tts !== ttsPCMSocket || !ttsPCM || recoveryScheduled) return;
        feedAudio(ttsPCM, event.data);
    });
    const disconnected = () => {
        if (media !== mediaPCMSocket || tts !== ttsPCMSocket) return;
        stopAudio();
        if (!usebt && !recoveryScheduled) document.getElementById("muteicon").style.display = "block";
    };
    for (const client of [media, tts]) {
        client.addEventListener('close', disconnected);
        client.addEventListener('error', disconnected);
    }
}





// Keep PCM buffering bounded while preserving the existing 1s cadence.
// Reset the audio pair on overload rather than play stale audio.
function feedAudio(player, data) {
    if (!(data instanceof ArrayBuffer) || !data.byteLength
            || data.byteLength % (2 * player.option.channels) !== 0) return;
    const maxSamples = player.option.sampleRate * player.option.channels * 4;
    const bufferedSeconds = (player.sampleCount + data.byteLength / 2) /
        (player.option.sampleRate * player.option.channels);
    const scheduled = Math.max(0, player.startTime - player.audioCtx.currentTime);
    if (player.sampleCount + data.byteLength / 2 > maxSamples || scheduled + bufferedSeconds > 4) {
        stopAudio();
        if (!usebt && !recoveryScheduled) document.getElementById("muteicon").style.display = "block";
        return;
    }
    player.feed(new Uint8Array(data));
}

function stopAudio() {
    const sockets = [mediaPCMSocket, ttsPCMSocket];
    const players = [mediaPCM, ttsPCM];
    mediaPCMSocket = ttsPCMSocket = mediaPCM = ttsPCM = null;
    audiostart = false;
    for (const client of sockets) {
        if (client && client.readyState < WebSocket.CLOSING) {
            try { client.close(); } catch (error) { console.warn("Audio socket close failed", error); }
        }
    }
    for (const player of players) {
        if (player) {
            try { player.destroy(); } catch (error) { console.warn("Audio player close failed", error); }
        }
    }
}
