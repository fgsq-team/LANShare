// ============================================================
// 实时流播放器：独立 WebSocket + MediaSource(fMP4) 播放 H.264
// 投屏和远程相机共用，差异全部通过 createStreamPlayer 的参数传入
// 投屏可选附带 AAC 音频：音频走独立的 <audio> + MediaSource，
// Chrome 不允许在播放中的 MediaSource 上动态追加 SourceBuffer（QuotaExceededError）
// 两条时间轴都以首帧视频 PTS 为基准，播放时按进度做漂移校正
// ============================================================

// 实时流延迟控制：正常靠变速悄悄追上，只有积压过多才跳转。
// 两档共用一套逻辑，只调缓冲目标与追帧阈值，不改码率/分辨率，画质不受影响。
// smooth = 原参数（抗抖动，默认）；low = 压缩缓冲，局域网下延迟更低。
var LATENCY_MODES = {
    smooth: {target: 0.3, soft: 0.6, maxRate: 1.5, seek: 2.5, cooldown: 2000},
    low:    {target: 0.12, soft: 0.28, maxRate: 1.5, seek: 1.2, cooldown: 1500}
};
var LIVE_CFG_KEY = 'lanshare_latency_mode';
var latencyMode = (function () {
    try {
        var saved = localStorage.getItem(LIVE_CFG_KEY);
        if (saved === 'low' || saved === 'smooth') {
            return saved;
        }
    } catch (e) {
    }
    return 'smooth';
})();
var AUDIO_MIME = 'audio/mp4; codecs="mp4a.40.2"';

function getLatencyMode() {
    return latencyMode;
}

// 已创建的播放器实例，切换档位时通知它们立即向新缓冲目标收敛
var streamPlayers = [];

function setLatencyMode(mode) {
    latencyMode = mode === 'low' ? 'low' : 'smooth';
    try {
        localStorage.setItem(LIVE_CFG_KEY, latencyMode);
    } catch (e) {
    }
    for (var i = 0; i < streamPlayers.length; i++) {
        streamPlayers[i].applyLatency();
    }
    return latencyMode;
}

function createStreamPlayer(cfg) {
    var ws = null;
    var pendingStart = false;
    var mediaSource = null;
    var sourceBuffer = null;
    var appendQueue = [];
    var mime = null;
    var session = -1;
    var playPending = false;
    var lastSeek = 0;
    var streamWidth = 0;
    var streamHeight = 0;
    var rotate = 0;

    // 全屏状态：null | 'native'（浏览器原生全屏）| 'pseudo'（贴视口的伪全屏）| 'ios'（手机原生播放器）
    var fsMode = null;
    var liveNow = false;
    var lastToggle = 0;
    var fsIdleTimer = null;

    var hasControl = !!cfg.controlEnableCmd;
    var controlEnabled = false;
    var controlRequested = false;
    // 同一时刻可能有多根手指，pointerId -> { start, lastSent, ended, points }
    var pointers = {};
    var pointerCount = 0;
    var MOVE_INTERVAL_MS = 16;
    var multipoint = false;

    // 键盘通道由服务端报过来：ime=完整按键，node=只能改文本，none=不可用
    var kbChannel = 'none';
    // 「键盘跟随」开关：开了才把网页的按键转发到手机，否则照常打字，不会误伤页面自己的输入框
    var keyCapture = false;
    // 滚轮事件很密，攒一下再合成一次滑动；一次位移太长会被手机当成甩动，超上限就拆几段
    var SCROLL_STEP = 0.14;
    var SCROLL_FLUSH_MS = 60;
    var SCROLL_MAX = 0.4;
    // 拆出来的几段必须前后接着做，不能同时下发：两段手势在手机上会叠成多指，反而谁都不动
    var SCROLL_STROKE_GAP_MS = 130;
    var LONG_PRESS_MS = 600;
    var scrollPending = { x: 0, y: 0 };
    var scrollPoint = null;
    var scrollTimer = null;
    var scrollQueue = [];
    // 对端是电脑时，指针、滚轮、侧键整套改走 lanshareCursor.js 的原生映射：那边不攒帧、
    // 不把滚轮折成滑动手势，也不把右键折成长按。组件按 input 字段现取，两端仍是一份网页。
    var cursorInput = null;

    function ensureCursorInput() {
        if (!cursorInput) {
            cursorInput = createCursorInput({
                sendJson: sendJson,
                point: function (event, clamp) {
                    return normalizePoint(event, clamp);
                },
                displayHeight: function () {
                    var box = videoRect();
                    return box ? box.h : 0;
                },
                isActive: function () {
                    return controlEnabled && liveNow && hasControl;
                },
                onHoverState: function (on) {
                    if (cfg.onHoverState) {
                        cfg.onHoverState(on);
                    }
                }
            });
        }
        return cursorInput;
    }

    var hasAudio = !!cfg.audioCmd;
    var audioPipe = null;   // { el, ms, url, sb, queue, initPending, initDone, started }
    var audioUnsupported = false;
    var audioSyncTimer = null;
    var lastAudioSeek = 0;
    // 服务端重发的音频 init，通道重建（时间轴归零、积压）时靠它立刻重新开局，不用干等下一条 init
    var audioInitBytes = null;
    var lastAudioTrimAt = 0;
    var audioActive = false;
    var audioRequested = false;
    // 用户确认关闭后，丢掉在途的音频分片，避免关掉后短暂又冒出声音；
    // 初始为 false，这样刷新页面后能接上服务端仍在推送的音频
    var audioClosed = false;

    function el(id) {
        return document.getElementById(id);
    }

    function setStatus(text) {
        var node = el(cfg.statusId);
        if (!node) {
            return;
        }
        node.textContent = text;
        // 状态胶囊：投屏中/失败/连接中 用不同颜色区分
        var state = '';
        if (cfg.streamingText && text.indexOf(cfg.streamingText) === 0) {
            state = 'is-live';
        } else if (text.indexOf('失败') === 0) {
            state = 'is-error';
        } else if (text === cfg.startingText || text === cfg.connectingText) {
            state = 'is-pending';
        }
        node.className = 'stream-status' + (state ? ' ' + state : '');
    }

    // 有画面后把舞台切成黑色（隐藏空状态占位），停止/断开后恢复
    function markLive(on) {
        var stage = el(cfg.stageId);
        if (!stage) {
            return;
        }
        stage.classList.toggle('is-live', !!on);
        if (!on && !fsMode) {
            // 清掉上一路流的尺寸，回到 CSS 的空闲占位大小（全屏时留着，别把舞台缩回去）
            stage.style.width = '';
            stage.style.height = '';
        }
    }

    // 播放器尺寸由 JS 统一计算：按旋转后的显示比例适配可用宽高，再把视频元素转正
    function applyLayout() {
        var stage = el(cfg.stageId);
        var video = el(cfg.videoId);
        var wrap = stage && stage.parentElement;
        if (!stage || !video || !wrap) {
            return;
        }
        var availW;
        var maxH;
        if (fsMode) {
            // 全屏时可用区域是整个屏幕，舞台本身铺满，视频在里面对齐居中
            availW = window.innerWidth;
            maxH = window.innerHeight;
        } else {
            availW = wrap.clientWidth;
            if (!availW) {
                return;
            }
            maxH = Math.round(window.innerHeight * (window.innerWidth < 640 ? 0.6 : 0.7));
        }
        var rawW = streamWidth || 1280;
        var rawH = streamHeight || 720;
        var quarterTurn = rotate === 90 || rotate === 270;
        var ratio = quarterTurn ? rawH / rawW : rawW / rawH;
        var dispW = Math.max(2, Math.round(Math.min(availW, maxH * ratio)));
        var dispH = Math.max(2, Math.round(dispW / ratio));
        if (fsMode) {
            stage.style.width = '100%';
            stage.style.height = '100%';
        } else {
            stage.style.width = dispW + 'px';
            stage.style.height = dispH + 'px';
        }
        if (quarterTurn) {
            video.style.position = 'absolute';
            video.style.left = '50%';
            video.style.top = '50%';
            video.style.width = dispH + 'px';
            video.style.height = dispW + 'px';
            video.style.transform = 'translate(-50%, -50%) rotate(' + rotate + 'deg)';
        } else {
            video.style.position = 'static';
            video.style.left = '';
            video.style.top = '';
            video.style.width = '100%';
            video.style.height = '100%';
            video.style.transform = 'none';
        }
    }

    // ==================== 全屏 ====================
    // 全屏由画面角落的全屏按钮触发；单击画面保留给观看/触摸控制，不再切换全屏。
    // 优先浏览器原生全屏，不支持时退化成贴满视口的伪全屏，
    // iPhone 的 Safari 只能让 <video> 自己进系统播放器，单独走一条路

    function stageNode() {
        return el(cfg.stageId);
    }

    function fsElement() {
        return document.fullscreenElement || document.webkitFullscreenElement
            || document.msFullscreenElement || null;
    }

    function fsButton() {
        var stage = stageNode();
        return stage ? stage.querySelector('.stream-fs-btn') : null;
    }

    function syncFullscreenUi() {
        var stage = stageNode();
        if (stage) {
            stage.classList.toggle('is-fullscreen', !!fsMode);
            // 伪全屏靠这个类把它从文档流里抬出来贴满视口
            stage.classList.toggle('is-pseudo-fullscreen', fsMode === 'pseudo');
        }
        var btn = fsButton();
        if (btn) {
            var label = fsMode ? '退出全屏' : '全屏';
            btn.setAttribute('title', label);
            btn.setAttribute('aria-label', label);
        }
        // 伪全屏是页面内的浮层，得锁住后面的滚动
        document.body.classList.toggle('stream-fs-open', fsMode === 'pseudo');
        armFsIdle();
    }

    // 全屏里别让按钮一直糊在画面上：停手 3 秒淡出，动一下就回来
    function armFsIdle() {
        var btn = fsButton();
        if (btn) {
            btn.classList.remove('is-idle');
        }
        if (fsIdleTimer) {
            clearTimeout(fsIdleTimer);
            fsIdleTimer = null;
        }
        if (!fsMode || !btn) {
            return;
        }
        fsIdleTimer = setTimeout(function () {
            if (fsMode) {
                btn.classList.add('is-idle');
            }
        }, 3000);
    }

    function startPseudoFullscreen() {
        var stage = stageNode();
        if (!stage) {
            return;
        }
        fsMode = 'pseudo';
        syncFullscreenUi();
        relayoutSoon();
    }

    // 进退全屏会改变页面有没有滚动条，浏览器要重新排一次版才能量到真实可用宽度
    function relayoutSoon() {
        applyLayout();
        var again = function () {
            applyLayout();
        };
        if (window.requestAnimationFrame) {
            window.requestAnimationFrame(again);
        } else {
            setTimeout(again, 16);
        }
    }

    function enterFullscreen() {
        var stage = stageNode();
        if (!stage || fsMode || !liveNow) {
            return;
        }
        var request = stage.requestFullscreen || stage.webkitRequestFullscreen
            || stage.msRequestFullscreen;
        if (request) {
            try {
                var result = request.call(stage);
                if (result && result.then) {
                    result.then(function () {
                        // 个别浏览器 resolve 了却不发 fullscreenchange，这里补一次
                        if (!fsMode && fsElement() === stage) {
                            fsMode = 'native';
                            applyLayout();
                            syncFullscreenUi();
                        }
                    }, function () {
                        startPseudoFullscreen();
                    });
                }
                return;
            } catch (e) {
                console.error(e);
            }
        }
        var video = el(cfg.videoId);
        if (video && video.webkitEnterFullscreen) {
            try {
                video.webkitEnterFullscreen();
                fsMode = 'ios';
                syncFullscreenUi();
                return;
            } catch (e) {
                console.error(e);
            }
        }
        startPseudoFullscreen();
    }

    function exitFullscreen() {
        if (fsMode === 'ios') {
            fsMode = null;
            var video = el(cfg.videoId);
            if (video && video.webkitExitFullscreen) {
                try {
                    video.webkitExitFullscreen();
                } catch (e) {
                    console.error(e);
                }
            }
            syncFullscreenUi();
            return;
        }
        if (fsMode === 'pseudo') {
            fsMode = null;
            syncFullscreenUi();
            relayoutSoon();
            return;
        }
        if (fsMode === 'native') {
            // 真正退出交给 fullscreenchange 收尾，免得状态和浏览器对不上
            var leave = document.exitFullscreen || document.webkitExitFullscreen
                || document.msExitFullscreen;
            if (!leave) {
                return;
            }
            try {
                var result = leave.call(document);
                if (result && result.catch) {
                    result.catch(function (e) {
                        console.error(e);
                    });
                }
            } catch (e) {
                console.error(e);
            }
        }
    }

    // 用时间戳挡一下双击：双击的第二下会被当成“退出全屏”
    function toggleFullscreen() {
        var now = Date.now();
        if (now - lastToggle < 400) {
            return;
        }
        lastToggle = now;
        if (fsMode) {
            exitFullscreen();
        } else {
            enterFullscreen();
        }
    }

    function onFullscreenChange() {
        var stage = stageNode();
        if (stage && fsElement() === stage) {
            fsMode = 'native';
        } else if (fsMode === 'native') {
            fsMode = null;
        }
        syncFullscreenUi();
        relayoutSoon();
    }

    // 有没有画面；没有画面时不允许进全屏，也不会残留全屏浮层
    function setLive(on) {
        on = !!on;
        if (liveNow === on) {
            return;
        }
        liveNow = on;
        if (!on && fsMode) {
            exitFullscreen();
        }
        syncFullscreenUi();
    }

    function sendJson(object) {
        if (!ws || ws.readyState !== WebSocket.OPEN) {
            return false;
        }
        ws.send(JSON.stringify(object));
        return true;
    }

    function send(cmd) {
        if (cmd) {
            sendJson({cmd: cmd});
        }
    }

    function start() {
        if (!window.MediaSource) {
            setStatus('当前浏览器不支持 Media Source Extensions');
            return;
        }
        if (ws && ws.readyState === WebSocket.OPEN) {
            send(cfg.startCmd);
            return;
        }
        if (ws && ws.readyState === WebSocket.CONNECTING) {
            pendingStart = true;
            return;
        }
        var protocol = window.location.protocol === 'https:' ? 'wss://' : 'ws://';
        var socket = new WebSocket(protocol + window.location.host + cfg.path
            + '?token=' + localStorage.getItem('token'));
        ws = socket;
        socket.binaryType = 'arraybuffer';
        pendingStart = true;
        setStatus(cfg.connectingText);
        var heartbeat = null;
        socket.onopen = function () {
            // 服务端对空闲连接有读超时，不发包会被当成掉线，20s 一次心跳保活
            heartbeat = setInterval(function () {
                sendJson({cmd: 5});
            }, 20000);
            if (pendingStart) {
                pendingStart = false;
                send(cfg.startCmd);
            }
        };
        socket.onmessage = function (event) {
            if (typeof event.data === 'string') {
                handleMessage(JSON.parse(event.data));
            } else {
                handleBinary(new Uint8Array(event.data));
            }
        };
        socket.onclose = function () {
            if (heartbeat) {
                clearInterval(heartbeat);
                heartbeat = null;
            }
            if (ws !== socket) {
                return;
            }
            ws = null;
            mime = null;
            setLive(false);
            if (hasControl) {
                syncControl(false);
            }
            resetAudioState();
            resetPlayer();
            setStatus(cfg.disconnectedText);
        };
        socket.onerror = function () {
            setStatus('连接失败');
        };
    }

    function stop() {
        if (!ws) {
            return;
        }
        try {
            send(cfg.stopCmd);
            ws.close();
        } catch (e) {
            console.error(e);
        }
        ws = null;
        pendingStart = false;
        mime = null;
        setLive(false);
        if (hasControl) {
            syncControl(false);
        }
        resetAudioState();
        resetPlayer();
        setStatus(cfg.idleText);
    }

    function handleMessage(data) {
        if (data.cmd !== cfg.statusCmd) {
            return;
        }
        if (typeof data.front === 'boolean' && cfg.onFacing) {
            cfg.onFacing(data.front);
        }
        // 以服务端状态为准：服务端收不到/给不了声音时会回 audio=false，这里用来纠正开关
        if (hasAudio && typeof data.audio === 'boolean') {
            syncAudio(data.audio);
        }
        // 输入模型以通道状态帧为准（比 /initConfig 更贴近这条流）：换掉全局值之后，
        // 「只有手机才有」的导航键和提示文案靠 body[data-input] 上的 CSS 自动收放。
        // 缺字段的老服务端不动全局值。
        if (hasControl && typeof data.input === 'string' && data.input !== inputModel
                && typeof setInputModel === 'function') {
            setInputModel(data.input);
        }
        if (hasControl && typeof data.control === 'boolean') {
            syncControl(data.control);
        }
        if (hasControl && typeof data.kb === 'string' && data.kb !== kbChannel) {
            kbChannel = data.kb;
            notifyKeyboard();
        }
        switch (data.status) {
            case 'starting':
                setStatus(cfg.startingText);
                break;
            case 'streaming':
                streamWidth = data.width || streamWidth;
                streamHeight = data.height || streamHeight;
                rotate = typeof data.rotate === 'number' ? data.rotate : 0;
                setLive(true);
                applyLayout();
                // 新的 session 代表编码参数变了，必须重建 MediaSource
                if (data.mime !== mime || data.session !== session || !mediaSource) {
                    mime = data.mime;
                    session = data.session;
                    resetPlayer();
                }
                setStatus(cfg.streamingText + ' ' + data.width + 'x' + data.height);
                break;
            case 'stopped':
                mime = null;
                setLive(false);
                resetPlayer();
                setStatus(cfg.stoppedText);
                clearKeyboardCapture();
                break;
            case 'error':
                mime = null;
                setLive(false);
                resetPlayer();
                setStatus('失败：' + (data.message || '未知错误'));
                clearKeyboardCapture();
                break;
            default:
                setLive(false);
                setStatus(cfg.idleText);
                clearKeyboardCapture();
        }
    }

    function handleBinary(bytes) {
        if (bytes.length < 2) {
            return;
        }
        // 首字节是片段类型：1=视频 init，2=视频片段，3=音频 init，4=音频片段
        var type = bytes[0];
        if (type === 1 || type === 2) {
            appendBuffer(bytes.subarray(1));
        } else if (hasAudio && type === 3) {
            onAudioInit(bytes.subarray(1));
        } else if (hasAudio && type === 4) {
            onAudioFragment(bytes.subarray(1));
        }
    }

    function appendBuffer(bytes) {
        markLive(true);
        if (appendQueue.length > 200) {
            appendQueue = [];
        }
        appendQueue.push(bytes);
        pump();
    }

    // 视频 SourceBuffer 的串行泵：同一时刻最多一个 append 在进行
    function pump() {
        var media = mediaSource;
        if (!media || media.readyState !== 'open') {
            return;
        }
        if (sourceBuffer && sourceBuffer.updating) {
            return;
        }
        if (sourceBuffer && appendQueue.length > 0) {
            try {
                sourceBuffer.appendBuffer(appendQueue.shift());
            } catch (e) {
                console.error(e);
            }
        }
    }

    // ==================== 远程控制（网页指针 → 手机手势） ====================

    function syncControl(on) {
        controlEnabled = !!on;
        controlRequested = controlEnabled;
        var stage = el(cfg.stageId);
        if (stage) {
            stage.classList.toggle('is-controlling', controlEnabled);
        }
        if (!controlEnabled) {
            pointers = {};
            pointerCount = 0;
            multipoint = false;
            stopKeyCapture();
            cancelScroll();
            // 光标的按键账本要一起清，否则重新开控制时旧键位还挂在 held 里
            if (cursorInput) {
                cursorInput.reset();
            }
        }
        if (cfg.onControlState) {
            cfg.onControlState(controlEnabled, controlRequested);
        }
        if (cfg.onHoverState) {
            cfg.onHoverState(isCursorInput() && ensureCursorInput().isHover());
        }
        notifyKeyboard();
    }

    function requestControl(on) {
        if (!hasControl) {
            return;
        }
        var cmd = on ? cfg.controlEnableCmd : cfg.controlDisableCmd;
        if (!sendJson({ cmd: cmd })) {
            return;
        }
        controlRequested = !!on;
        // 服务端确认后会推 control 状态；这里先给个「开启中」的即时反馈
        if (cfg.onControlState) {
            cfg.onControlState(controlEnabled, controlRequested);
        }
        if (!on) {
            syncControl(false);
        }
    }

    function toggleControl() {
        requestControl(!(controlRequested || controlEnabled));
    }

    /**
     * 这一笔输入该不该发出去。
     * <p>对端是安卓（触摸模型）时，它还没开放控制也照发：那边把「收到触摸」当成弹出无障碍
     * 授权引导的触发器，网页自己先拦掉，整条授权链就没有入口——摸半天没反应还看不到原因。
     * 对端是电脑时不这么做：那边「开启控制」是一次真正的同意，绕过它只是白占带宽。</p>
     */
    function canSendTouch() {
        if (!liveNow || !hasControl) {
            return false;
        }
        return controlEnabled || !isCursorInput();
    }

    function sendKey(key) {
        if (!controlEnabled) {
            return;
        }
        sendJson({ cmd: SCREEN_KEY, key: key });
    }

    // ==================== 键盘 / 滚轮 ====================

    function notifyKeyboard() {
        if (cfg.onKeyboardState) {
            cfg.onKeyboardState(kbChannel, keyCapture && controlEnabled);
        }
    }

    /** 一段文本直接送进手机当前输入框：中文和长文本走这里，不经过键码 */
    function sendText(text) {
        if (!controlEnabled || !text) {
            return false;
        }
        return sendJson({ cmd: SCREEN_TEXT, text: text });
    }

    function setKeyCapture(on) {
        keyCapture = !!on && controlEnabled && kbChannel !== 'none';
        notifyKeyboard();
    }

    function toggleKeyCapture() {
        setKeyCapture(!keyCapture);
    }

    function stopKeyCapture() {
        if (!keyCapture) {
            return;
        }
        keyCapture = false;
        notifyKeyboard();
    }

    /** 画面停了，键盘通道也不再成立：通道未知时页面不该显示「可打字」 */
    function clearKeyboardCapture() {
        stopKeyCapture();
        kbChannel = 'none';
        notifyKeyboard();
    }

    /** 关页面的快捷键留给浏览器，否则用户会被远程键盘锁在页面外面 */
    function isReservedKey(event) {
        if (event.code === 'F5' || event.code === 'F11') {
            return true;
        }
        if (!(event.ctrlKey || event.metaKey) || event.altKey || event.shiftKey) {
            return false;
        }
        var code = (event.code || '').toLowerCase();
        return code === 'keyt' || code === 'keyn' || code === 'keyw';
    }

    // 只发 down：长按连发由浏览器驱动，手机端不维护按下状态，不会出现按键卡住的残局
    function onKeyDown(event) {
        if (!keyCapture || !controlEnabled) {
            return;
        }
        if (event.key === 'Escape') {
            stopKeyCapture();
            return;
        }
        var node = document.activeElement;
        if (node && (node.tagName === 'INPUT' || node.tagName === 'TEXTAREA' || node.isContentEditable)) {
            // 焦点在网页自己的输入框里，按键属于网页
            return;
        }
        if (isReservedKey(event)) {
            return;
        }
        event.preventDefault();
        sendJson({
            cmd: SCREEN_KEY_EVENT,
            type: 'down',
            code: event.code || '',
            key: event.key || '',
            mods: (event.ctrlKey ? 1 : 0) | (event.altKey ? 2 : 0)
                    | (event.shiftKey ? 4 : 0) | (event.metaKey ? 8 : 0)
        });
    }

    /** deltaMode: 0=像素 1=行 2=页，统一折算成「滚了几格」（一格按 100px 算） */
    function wheelUnits(event) {
        var x = event.deltaX;
        var y = event.deltaY;
        if (event.deltaMode === 1) {
            x *= 16;
            y *= 16;
        } else if (event.deltaMode === 2) {
            var page = window.innerHeight || 800;
            x *= page;
            y *= page;
        }
        return [x / 100, y / 100];
    }

    function onWheel(event) {
        if (!canSendTouch()) {
            return;
        }
        var point = normalizePoint(event);
        if (!point) {
            return;
        }
        event.preventDefault();
        var units = wheelUnits(event);
        // 滚轮向下意味着内容向上走，对应手指向上滑，所以位移取反
        // 触屏模型收不到「滚轮」，只能把滚动量当成手指位移发过去
        accumulateScroll(point, units[0] * SCROLL_STEP, -units[1] * SCROLL_STEP);
    }

    /** 攒一下滚动量再统一发：滚轮事件很密，合成一次滑动比每格注入一条更顺也省带宽 */
    function accumulateScroll(point, dx, dy) {
        scrollPending.x += dx;
        scrollPending.y += dy;
        scrollPoint = point;
        if (!scrollTimer) {
            scrollTimer = setTimeout(flushScroll, SCROLL_FLUSH_MS);
        }
    }

    function flushScroll() {
        scrollTimer = null;
        var point = scrollPoint;
        var dx = scrollPending.x;
        var dy = scrollPending.y;
        scrollPending.x = 0;
        scrollPending.y = 0;
        if (!point || (!dx && !dy)) {
            return;
        }
        // 一次滑太长会被系统当成甩动，拆成连续几段反而更像真实滚动；段与段错开时间，别叠成多指
        var steps = Math.ceil(Math.max(Math.abs(dx), Math.abs(dy)) / SCROLL_MAX) || 1;
        for (var i = 0; i < steps; i++) {
            (function (k) {
                var slot = { id: 0 };
                scrollQueue.push(slot);
                slot.id = setTimeout(function () {
                    var at = scrollQueue.indexOf(slot);
                    if (at >= 0) {
                        scrollQueue.splice(at, 1);
                    }
                    if (!canSendTouch()) {
                        return;
                    }
                    sendJson({ cmd: SCREEN_SCROLL, x: point[0], y: point[1], dx: dx / steps, dy: dy / steps });
                }, k * SCROLL_STROKE_GAP_MS);
            })(i);
        }
    }

    function cancelScroll() {
        if (scrollTimer) {
            clearTimeout(scrollTimer);
            scrollTimer = null;
        }
        scrollPending.x = 0;
        scrollPending.y = 0;
        scrollPoint = null;
        for (var i = 0; i < scrollQueue.length; i++) {
            clearTimeout(scrollQueue[i].id);
        }
        scrollQueue.length = 0;
    }

    /**
     * 画面在页面上的实际显示矩形（CSS 像素）。舞台按流分辨率和旋转角定过尺寸，
     * 视频再用 object-fit: contain 铺进去，所以要把 contain 留下的黑边剔掉，
     * 否则边缘点击会偏移。两个输入组件都靠它换算坐标。
     */
    function videoRect() {
        var video = el(cfg.videoId);
        if (!video) {
            return null;
        }
        var rect = video.getBoundingClientRect();
        if (!rect.width || !rect.height) {
            return null;
        }
        var rawW = streamWidth || video.videoWidth || rect.width;
        var rawH = streamHeight || video.videoHeight || rect.height;
        var quarterTurn = rotate === 90 || rotate === 270;
        var ratio = quarterTurn ? rawH / rawW : rawW / rawH;
        var dispW = Math.min(rect.width, rect.height * ratio);
        var dispH = dispW / ratio;
        return {
            left: rect.left + (rect.width - dispW) / 2,
            top: rect.top + (rect.height - dispH) / 2,
            w: dispW,
            h: dispH
        };
    }

    /**
     * 事件坐标 → 流坐标系里的归一化 [0,1]。
     * clamp 给 PC 用：按住键拖出画面时，Windows 那边应该看到光标贴到屏幕边缘，
     * 而不是「这次移动不存在」——后者会让拖拽的收尾事件也跟着丢掉。
     */
    function normalizePoint(event, clamp) {
        var box = videoRect();
        if (!box) {
            return null;
        }
        var nx = (event.clientX - box.left) / box.w;
        var ny = (event.clientY - box.top) / box.h;
        if (nx < 0 || nx > 1 || ny < 0 || ny > 1) {
            if (!clamp) {
                return null;
            }
            nx = nx < 0 ? 0 : (nx > 1 ? 1 : nx);
            ny = ny < 0 ? 0 : (ny > 1 ? 1 : ny);
        }
        // 画面旋转过的话，把显示坐标转回流坐标系，和手机屏幕方向对应
        if (rotate === 90) {
            return [ny, 1 - nx];
        }
        if (rotate === 180) {
            return [1 - nx, 1 - ny];
        }
        if (rotate === 270) {
            return [1 - ny, nx];
        }
        return [nx, ny];
    }

    // 实时协议：按下 / 移动 / 抬手各发一条，手机端边收边注入，滑动能实时跟手。
    // 纯点击和长按由手机端合并成一次完整手势，响应速度和原来一样。
    function sendTouchPhase(phase, id, point, t) {
        return sendJson({
            cmd: SCREEN_TOUCH,
            phase: phase,
            id: id,
            x: point[0],
            y: point[1],
            t: t
        });
    }

    function onPointerDown(event) {
        if (!canSendTouch()) {
            return;
        }
        // 全屏按钮等 UI 控件嵌在舞台内，点它们不能被当成触摸注入手机
        if (event.target && event.target.closest && event.target.closest('button')) {
            return;
        }
        // 触屏模型里中键没有对应动作，借用作「返回」，比多一个按钮更省事
        if (event.button === 1) {
            event.preventDefault();
            if (normalizePoint(event)) {
                sendKey('back');
            }
            return;
        }
        var point = normalizePoint(event);
        if (!point) {
            return;
        }
        event.preventDefault();
        try {
            event.target.setPointerCapture(event.pointerId);
        } catch (e) {
        }
        // 第二根手指按下：前面单指可能已经实时注入过，无法撤销，
        // 但后续统一切到老协议一次性发送多指手势，保证捏合/旋转仍然成立
        if (pointerCount > 0) {
            multipoint = true;
        }
        pointers[event.pointerId] = {
            start: event.timeStamp,
            lastSent: event.timeStamp,
            ended: false,
            button: event.button,
            // 右键不做实时注入：它要表达的是长按，只能在抬手时整条手势一次性发
            live: event.button !== 2,
            points: [[point[0], point[1], 0]],
            end: 0
        };
        pointerCount++;
        if (!multipoint && pointers[event.pointerId].live) {
            sendTouchPhase('begin', event.pointerId, point, 0);
        }
    }

    function onPointerMove(event) {
        var pointer = pointers[event.pointerId];
        if (!pointer) {
            return;
        }
        if (pointer.ended || !canSendTouch()) {
            return;
        }
        var point = normalizePoint(event);
        if (!point) {
            return;
        }
        event.preventDefault();
        var now = event.timeStamp;
        var t = Math.max(1, Math.round(now - pointer.start));
        var moved = Math.abs(point[0] - pointer.points[pointer.points.length - 1][0]) > 0.001
                || Math.abs(point[1] - pointer.points[pointer.points.length - 1][1]) > 0.001;
        // path 始终记录，多指切换后靠它一次性还原完整轨迹
        if (moved && pointer.points.length < 256) {
            pointer.points.push([point[0], point[1], t]);
        }
        if (multipoint || !pointer.live) {
            return;
        }
        // 高频节流：16ms 一帧足够跟手，也避免 WebSocket 被 move 淹没
        if (!moved || now - pointer.lastSent < MOVE_INTERVAL_MS) {
            return;
        }
        pointer.lastSent = now;
        sendTouchPhase('move', event.pointerId, point, t);
    }

    function onPointerUp(event) {
        var pointer = pointers[event.pointerId];
        if (!pointer || pointer.ended) {
            return;
        }
        event.preventDefault();
        pointer.ended = true;
        var point = normalizePoint(event);
        var duration = Math.max(1, Math.round(event.timeStamp - pointer.start));
        pointer.end = duration;
        if (point) {
            var last = pointer.points[pointer.points.length - 1];
            if (point[0] !== last[0] || point[1] !== last[1]) {
                pointer.points.push([point[0], point[1], duration]);
            }
            last = pointer.points[pointer.points.length - 1];
            last[2] = duration;
        }
        delete pointers[event.pointerId];
        pointerCount = Math.max(0, pointerCount - 1);

        if (multipoint) {
            // 多指：等全部手指抬起，一次性发老协议完整手势
            var allEnded = true;
            for (var id in pointers) {
                if (!pointers[id].ended) {
                    allEnded = false;
                    break;
                }
            }
            if (allEnded) {
                flushPointers();
            }
        } else if (pointer.button === 2 && point) {
            // 右键：手机端按手势时长区分点击和长按，把时长凑满就是一次长按
            var lastPoint = pointer.points[pointer.points.length - 1];
            pointer.points.push([lastPoint[0], lastPoint[1], LONG_PRESS_MS]);
            sendJson({ cmd: SCREEN_TOUCH,
                    pointers: [{ id: 0, path: pointer.points, end: LONG_PRESS_MS }] });
        } else if (pointer.live) {
            sendTouchPhase('end', event.pointerId, point || [0, 0], duration);
        }
    }

    function onPointerCancel(event) {
        var pointer = pointers[event.pointerId];
        if (!pointer) {
            return;
        }
        if (!multipoint && pointer.live) {
            sendTouchPhase('cancel', event.pointerId, [0, 0], 0);
        }
        delete pointers[event.pointerId];
        pointerCount = Math.max(0, pointerCount - 1);
    }

    function flushPointers() {
        var list = [];
        for (var id in pointers) {
            var pointer = pointers[id];
            if (pointer.points.length) {
                list.push({
                    id: Number(id) || 0,
                    path: pointer.points,
                    end: pointer.end || 1
                });
            }
        }
        pointers = {};
        pointerCount = 0;
        multipoint = false;
        if (!list.length || !sendJson({ cmd: SCREEN_TOUCH, pointers: list })) {
            return;
        }
    }

    /** 触屏那套处理器就是 touch 模型的输入组件，和 lanshareCursor.js 接口对齐 */
    var touchInput = {
        onPointerDown: onPointerDown,
        onPointerMove: onPointerMove,
        onPointerUp: onPointerUp,
        onPointerCancel: onPointerCancel,
        onWheel: onWheel,
        reset: function () {
            pointers = {};
            pointerCount = 0;
            multipoint = false;
            cancelScroll();
        }
    };

    /** 两个组件同接口，按服务端报的 input 模型分流；一份网页同时服务手机和电脑 */
    function activeInput() {
        return isCursorInput() ? ensureCursorInput() : touchInput;
    }

    (function bindControl() {
        var stage = el(cfg.stageId);
        if (!stage || !hasControl) {
            return;
        }
        stage.addEventListener('pointerdown', function (event) {
            activeInput().onPointerDown(event);
        });
        stage.addEventListener('pointermove', function (event) {
            activeInput().onPointerMove(event);
        });
        stage.addEventListener('pointerup', function (event) {
            activeInput().onPointerUp(event);
        });
        stage.addEventListener('pointercancel', function (event) {
            activeInput().onPointerCancel(event);
        });
        stage.addEventListener('wheel', function (event) {
            activeInput().onWheel(event);
        }, { passive: false });
        stage.addEventListener('contextmenu', function (event) {
            // 右键是「长按」那笔手势的入口，既然要发出去就不能让浏览器菜单先盖上来
            if (canSendTouch()) {
                event.preventDefault();
            }
        });
        document.addEventListener('keydown', onKeyDown);
    })();

    // ==================== 音频通道（独立 <audio> + MediaSource） ====================

    function ensureAudioPipe() {
        if (audioPipe) {
            return audioPipe;
        }
        if (audioUnsupported) {
            return null;
        }
        if (!MediaSource.isTypeSupported(AUDIO_MIME)) {
            audioUnsupported = true;
            setStatus('当前浏览器不支持 AAC 声音解码');
            return null;
        }
        var pipe = {
            el: document.createElement('audio'),
            ms: new MediaSource(),
            url: null,
            sb: null,
            queue: [],
            initPending: null,
            initDone: false,
            started: false
        };
        pipe.url = URL.createObjectURL(pipe.ms);
        pipe.el.autoplay = true;
        pipe.el.style.display = 'none';
        document.body.appendChild(pipe.el);
        pipe.el.src = pipe.url;
        pipe.ms.addEventListener('sourceopen', function () {
            if (audioPipe !== pipe) {
                return;
            }
            try {
                var sb = pipe.ms.addSourceBuffer(AUDIO_MIME);
                sb.mode = 'segments';
                sb.addEventListener('updateend', function () {
                    trimAudioBuffer(pipe);
                    audioPump();
                });
                pipe.sb = sb;
            } catch (e) {
                console.error(e);
            }
            audioPump();
        });
        audioPipe = pipe;
        return pipe;
    }

    function onAudioInit(init) {
        if (audioClosed) {
            return;
        }
        // 服务端重发 init 代表音频时间轴已经归零（视频重配后重新对齐），旧的半截缓冲必须整条丢掉，
        // 否则新旧两段音频叠在同一个 SourceBuffer 里，听感就是上一句反复和最新声音重播
        if (audioPipe && audioPipe.initDone) {
            dropAudio();
        }
        audioInitBytes = init;
        var pipe = ensureAudioPipe();
        if (!pipe) {
            return;
        }
        pipe.queue = [];
        if (!pipe.initDone) {
            pipe.initPending = init;
        }
        audioPump();
    }

    function onAudioFragment(fragment) {
        if (audioClosed) {
            return;
        }
        var pipe = ensureAudioPipe();
        if (!pipe) {
            return;
        }
        pipe.queue.push(fragment);
        // 队列积压说明 append 已经追不上到达速度。丢掉中间一段会在缓冲里留下几秒空洞，播放器卡在洞口
        // 反复重播旧音频；这里改成整条通道重来，只保留最新的片段，最多是一次跳读而不是持续卡住。
        if (pipe.queue.length > 120) {
            rebuildAudioPipe(pipe.queue.slice(pipe.queue.length - 20));
            return;
        }
        audioPump();
    }

    // 换一条全新的 MediaSource + <audio>，把时间轴上在途的片段接到新通道后面继续播
    function rebuildAudioPipe(keep) {
        dropAudio();
        var pipe = ensureAudioPipe();
        if (!pipe || !audioInitBytes) {
            return null;
        }
        pipe.initPending = audioInitBytes;
        pipe.queue = keep || [];
        audioPump();
        return pipe;
    }

    // 音频 SourceBuffer 从不清理会不断堆积，长时间运行后触发 QuotaExceededError，
    // 之后每个片段都 append 失败、音频永久断流（重启页面才好）。这里定期丢弃播放点
    // 之前的旧缓冲，把内存占用压在很小范围内。
    function trimAudioBuffer(pipe) {
        if (!pipe || !pipe.sb || pipe.sb.updating || !pipe.el.buffered.length) {
            return;
        }
        // remove() 和 appendBuffer 抢同一个 update 周期，每个 updateend 都裁一次会把
        // 追加音频的轮次挤掉，表现就是音频一卡一卡。按 4 秒节流，一次至少裁掉 2 秒。
        var now = Date.now();
        if (now - lastAudioTrimAt < 4000) {
            return;
        }
        var audio = pipe.el;
        var keep = 2; // 播放点前保留 2 秒，避免 seek 回退时无数据
        var head = audio.buffered.start(0);
        var cutTo = audio.currentTime - keep;
        if (cutTo > head + 2) {
            lastAudioTrimAt = now;
            try {
                pipe.sb.remove(head, cutTo);
            } catch (e) {
                console.error(e);
            }
        }
    }

    // 把若干 moof+mdat 首尾相接成一个字节流：MSE 允许一次 append 里带多组 moof/mdat
    function concatBytes(list) {
        if (list.length === 1) {
            return list[0];
        }
        var total = 0;
        for (var i = 0; i < list.length; i++) {
            total += list[i].length;
        }
        var out = new Uint8Array(total);
        var offset = 0;
        for (var j = 0; j < list.length; j++) {
            out.set(list[j], offset);
            offset += list[j].length;
        }
        return out;
    }

    function audioPump() {
        var pipe = audioPipe;
        if (!pipe || !pipe.sb || pipe.sb.updating) {
            return;
        }
        try {
            if (pipe.initPending) {
                var init = pipe.initPending;
                pipe.initPending = null;
                pipe.initDone = true;
                pipe.sb.appendBuffer(init);
                return;
            }
            if (pipe.queue.length > 0) {
                // 一个 updateend 只贴一片，积压之后要几十个来回才追得回来。moof/mdat 是可以连续排列的，
                // 所以把已到的片段拼成一次 append，一次追平
                var batch = pipe.queue.splice(0, 12);
                var bytes = concatBytes(batch);
                try {
                    pipe.sb.appendBuffer(bytes);
                } catch (e) {
                    // 缓冲已满时把片段按原顺序放回，清理旧数据后重试，避免音频彻底断流
                    if (e && e.name === 'QuotaExceededError') {
                        Array.prototype.unshift.apply(pipe.queue, batch);
                        hardTrimAudio(pipe);
                        return;
                    }
                    throw e;
                }
                return;
            }
        } catch (e) {
            console.error(e);
        }
        startAudioPlayback();
    }

    // 应急清理：把缓冲裁到播放点附近，供 QuotaExceededError 恢复用
    function hardTrimAudio(pipe) {
        if (!pipe.sb || pipe.sb.updating || !pipe.el.buffered.length) {
            return;
        }
        var audio = pipe.el;
        var head = audio.buffered.start(0);
        var tail = audio.buffered.end(audio.buffered.length - 1);
        var cutTo = Math.min(tail, Math.max(head + 0.1, audio.currentTime - 0.5));
        try {
            pipe.sb.remove(head, cutTo);
        } catch (e) {
            console.error(e);
        }
    }

    function startAudioPlayback() {
        var pipe = audioPipe;
        var video = el(cfg.videoId);
        if (!pipe || !video || !audioActive || pipe.started || !pipe.initDone) {
            return;
        }
        if (!pipe.el.buffered.length) {
            return;
        }
        pipe.started = true;
        syncAudioClock(true);
        requestAudioPlay();
        if (!audioSyncTimer) {
            audioSyncTimer = setInterval(syncAudioClock, 500);
        }
    }

    function requestAudioPlay() {
        var pipe = audioPipe;
        if (!pipe) {
            return;
        }
        try {
            var promise = pipe.el.play();
            if (promise && promise.catch) {
                promise.catch(function (e) {
                    console.error(e);
                });
            }
        } catch (e) {
            console.error(e);
        }
    }

    // 音频落后视频就稍微加速、超前就减速；偏差过大才直接 seek
    function syncAudioClock(force) {
        var pipe = audioPipe;
        var video = el(cfg.videoId);
        if (!pipe || !video) {
            return;
        }
        var audio = pipe.el;
        if (!audio.buffered.length) {
            return;
        }
        var bufferStart = audio.buffered.start(0);
        var bufferEnd = audio.buffered.end(audio.buffered.length - 1);
        // 留 0.2 秒余量：贴着缓冲末尾 seek 会立刻耗尽，紧接着又变成一次停顿
        var target = Math.max(bufferStart, Math.min(video.currentTime, bufferEnd - 0.2));
        var now = Date.now();
        // seek 比变速刺耳得多：只有偏差明显、且距上次 seek 足够久才跳，
        // 其余情况一律用 playbackRate 平滑追赶，避免每 500ms 反复跳转造成卡顿感。
        var farOff = Math.abs(video.currentTime - audio.currentTime) > 0.5;
        if (force || (farOff && now - lastAudioSeek > 2000)) {
            if (Math.abs(audio.currentTime - target) > 0.08) {
                try {
                    audio.currentTime = target;
                    lastAudioSeek = now;
                } catch (e) {
                    console.error(e);
                }
            }
        } else {
            var drift = video.currentTime - audio.currentTime;
            // 以 1.0 为基准按比例微调，不跟随视频的 playbackRate（低延迟档视频能到 1.5，
            // 音频跟着放大会明显变调）。死区 120ms + 限幅：视频的 currentTime 本身在抖，
            // 之前固定 ±4% 每半秒来回切一次，听感就是持续的轻微发飘。
            var corr = Math.abs(drift) < 0.12 ? 0
                    : Math.max(-0.06, Math.min(0.06, drift * 0.1));
            var rate = 1 + corr;
            if (audio.playbackRate !== rate) {
                audio.playbackRate = rate;
            }
        }
        if (audio.paused && !audio.ended) {
            requestAudioPlay();
        }
    }

    function dropAudio() {
        var pipe = audioPipe;
        audioPipe = null;
        lastAudioSeek = 0;
        lastAudioTrimAt = 0;
        if (audioSyncTimer) {
            clearInterval(audioSyncTimer);
            audioSyncTimer = null;
        }
        if (!pipe) {
            return;
        }
        try {
            pipe.el.pause();
        } catch (e) {
            console.error(e);
        }
        try {
            if (pipe.ms.readyState === 'open' && pipe.sb) {
                pipe.ms.removeSourceBuffer(pipe.sb);
            }
        } catch (e) {
            console.error(e);
        }
        try {
            pipe.el.removeAttribute('src');
            pipe.el.load();
        } catch (e) {
            console.error(e);
        }
        if (pipe.el.parentNode) {
            pipe.el.parentNode.removeChild(pipe.el);
        }
        if (pipe.url) {
            URL.revokeObjectURL(pipe.url);
        }
    }

    function onBufferUpdateEnd() {
        pump();
        var video = el(cfg.videoId);
        if (video) {
            keepPlaying(video);
        }
    }

    function syncAudio(on) {
        audioActive = on;
        audioRequested = on;
        audioClosed = !on;
        var video = el(cfg.videoId);
        if (video) {
            // 视频轨永远静音：声音全部走独立音频通道，也避免视频被当成“有声播放”拦截
            video.muted = true;
        }
        if (!on) {
            dropAudio();
        } else {
            startAudioPlayback();
        }
        notifyAudio();
    }

    function resetAudioState() {
        audioActive = false;
        audioRequested = false;
        audioClosed = true;
        audioInitBytes = null;
        dropAudio();
        var video = el(cfg.videoId);
        if (video) {
            video.muted = true;
        }
        notifyAudio();
    }

    function notifyAudio() {
        if (cfg.onAudioState) {
            cfg.onAudioState(audioActive, audioRequested);
        }
    }

    function setAudio(on) {
        if (!hasAudio) {
            return;
        }
        audioClosed = !on;
        if (on) {
            // 在用户点击的同一手势里创建并尝试播放音频通道，满足浏览器带声音自动播放策略
            if (ensureAudioPipe()) {
                requestAudioPlay();
            }
        }
        audioRequested = !!on;
        if (on) {
            notifyAudio();
        }
        if (!sendJson({cmd: cfg.audioCmd, on: !!on})) {
            audioRequested = audioActive;
            notifyAudio();
            return;
        }
        if (!on) {
            audioActive = false;
            dropAudio();
            notifyAudio();
        }
    }

    function toggleAudio() {
        setAudio(!(audioRequested || audioActive));
    }

    function resetPlayer() {
        markLive(false);
        appendQueue = [];
        sourceBuffer = null;
        playPending = false;
        lastSeek = 0;
        dropAudio();
        if (mediaSource) {
            // MediaSource 上并没有 close()（那是早期非标准实现），旧代码每次停止都会抛
            // TypeError 刷一行红字。真正把播放器解开的是下面的 removeAttribute + load()，
            // 这里只要把流正常结束掉。
            try {
                if (mediaSource.readyState === 'open') {
                    mediaSource.endOfStream();
                }
            } catch (e) {
                console.warn('结束 MediaSource 失败：', e);
            }
            mediaSource = null;
        }
        var video = el(cfg.videoId);
        if (!video) {
            return;
        }
        video.removeAttribute('src');
        video.load();
        video.muted = true;
        if (!mime) {
            return;
        }
        if (!MediaSource.isTypeSupported(mime)) {
            setStatus('当前浏览器不支持该 H.264 编码');
            mime = null;
            return;
        }
        var source = new MediaSource();
        mediaSource = source;
        video.src = URL.createObjectURL(source);
        source.addEventListener('sourceopen', function () {
            if (mediaSource !== source) {
                return;
            }
            try {
                var buffer = source.addSourceBuffer(mime);
                buffer.mode = 'segments';
                buffer.addEventListener('updateend', onBufferUpdateEnd);
                sourceBuffer = buffer;
            } catch (e) {
                setStatus('初始化播放器失败：' + e.message);
                return;
            }
            pump();
        });
    }

    function keepPlaying(video) {
        if (!sourceBuffer) {
            return;
        }
        var live = LATENCY_MODES[latencyMode] || LATENCY_MODES.smooth;
        var bufferedEnd = -1;
        if (video.buffered.length > 0) {
            bufferedEnd = video.buffered.end(video.buffered.length - 1);
        }
        // 播放到缓冲末尾时浏览器会进入 ended/paused，跳到最新位置继续
        if ((video.paused || video.ended) && !playPending) {
            if (video.ended && bufferedEnd > 0) {
                video.currentTime = Math.max(0, bufferedEnd - live.target);
            }
            requestPlay(video);
        }
        if (bufferedEnd <= 0 || video.paused || video.ended) {
            return;
        }
        var behind = bufferedEnd - video.currentTime;
        // 落后越多播得越快，回到目标延迟就恢复原速，比频繁 seek 平滑得多
        var rate = behind <= live.soft ? 1 : Math.min(live.maxRate, 1 + (behind - live.soft) / 2);
        var now = Date.now();
        if (behind > live.seek && now - lastSeek > live.cooldown) {
            // 变速也追不上（比如断线后积压）才跳转，加冷却避免进度条反复闪
            lastSeek = now;
            rate = 1;
            video.currentTime = Math.max(0, bufferedEnd - live.target);
        }
        if (video.playbackRate !== rate) {
            video.playbackRate = rate;
        }
    }

    function requestPlay(video) {
        playPending = true;
        var promise = video.play();
        if (promise && promise.then) {
            promise.then(function () {
                playPending = false;
            }, function () {
                playPending = false;
            });
        } else {
            playPending = false;
        }
    }

    // 浏览器（尤其是手机切后台）可能自动暂停，恢复可见后继续播放
    (function () {
        var video = el(cfg.videoId);
        if (!video) {
            return;
        }
        video.addEventListener('pause', function () {
            if (sourceBuffer) {
                setTimeout(function () {
                    keepPlaying(video);
                }, 300);
            }
        });
    })();

    // 全屏交互：只走角落全屏按钮；Esc 关掉伪全屏
    (function () {
        var stage = stageNode();
        if (!stage) {
            return;
        }
        var btn = fsButton();
        if (btn) {
            btn.addEventListener('click', function (event) {
                event.preventDefault();
                event.stopPropagation();
                toggleFullscreen();
            });
        }
        stage.addEventListener('mousemove', armFsIdle);
        stage.addEventListener('touchstart', armFsIdle, { passive: true });
        // 单击画面不再切换全屏：全屏只走角落按钮，画面点击完整留给远程触摸控制
        document.addEventListener('fullscreenchange', onFullscreenChange);
        document.addEventListener('webkitfullscreenchange', onFullscreenChange);
        document.addEventListener('MSFullscreenChange', onFullscreenChange);
        document.addEventListener('keydown', function (event) {
            if (event.key === 'Escape' && fsMode === 'pseudo') {
                exitFullscreen();
            }
        });
        var video = el(cfg.videoId);
        if (video) {
            // iPhone 走系统播放器时没有 fullscreenchange，用它自己的事件收尾
            video.addEventListener('webkitendfullscreen', function () {
                if (fsMode === 'ios') {
                    fsMode = null;
                    syncFullscreenUi();
                    applyLayout();
                }
            });
        }
        syncFullscreenUi();
    })();

    window.addEventListener('resize', applyLayout);
    applyLayout();
    notifyAudio();

    // 档位切换后主动追一次，避免等到下一个 append 才收敛
    function applyLatency() {
        var video = el(cfg.videoId);
        if (video) {
            keepPlaying(video);
        }
    }
    var player = {
        start: start,
        stop: stop,
        applyLayout: applyLayout,
        toggleAudio: toggleAudio,
        toggleControl: toggleControl,
        sendKey: sendKey,
        sendText: sendText,
        toggleKeyCapture: toggleKeyCapture,
        setKeyCapture: setKeyCapture,
        toggleHoverFollow: function () {
            if (!isCursorInput()) {
                return false;
            }
            return ensureCursorInput().toggleHover();
        },
        isHoverFollowOn: function () {
            return isCursorInput() && cursorInput !== null && cursorInput.isHover();
        },
        isKeyCaptureOn: function () {
            return keyCapture && controlEnabled;
        },
        keyboardChannel: function () {
            return kbChannel;
        },
        isControlOn: function () {
            return controlEnabled;
        },
        toggleFullscreen: toggleFullscreen,
        isFullscreen: function () {
            return !!fsMode;
        },
        isAudioOn: function () {
            return audioActive;
        },
        switchFacing: function () {
            send(cfg.switchCmd);
        },
        applyLatency: applyLatency
    };
    streamPlayers.push(player);
    return player;
}
