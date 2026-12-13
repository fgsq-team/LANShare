// ============================================================
// 网页投屏：独立的 /screen 流
// ============================================================

var screenPlayer = createStreamPlayer({
    path: '/screen',
    stageId: 'screenStage',
    videoId: 'screenVideo',
    statusId: 'screenStatus',
    statusCmd: SCREEN_STATUS,
    startCmd: SCREEN_START,
    stopCmd: SCREEN_STOP,
    audioCmd: SCREEN_AUDIO,
    controlEnableCmd: SCREEN_CONTROL_ENABLE,
    controlDisableCmd: SCREEN_CONTROL_DISABLE,
    idleText: '未开始',
    connectingText: '正在连接设备...',
    startingText: '等待设备授权...',
    streamingText: '投屏中',
    stoppedText: '投屏已停止',
    disconnectedText: '连接已断开',
    onAudioState: function (on, requested) {
        var btn = document.getElementById('screenAudioBtn');
        if (!btn) {
            return;
        }
        btn.textContent = on ? '声音：开' : (requested ? '声音：开启中' : '声音：关');
        btn.className = on ? 'btn btn-success' : 'btn btn-default';
    },
    onControlState: function (on, requested) {
        var btn = document.getElementById('screenControlBtn');
        if (btn) {
            btn.textContent = on ? '控制：开' : (requested ? '控制：开启中' : '控制：关');
            btn.className = on ? 'btn btn-success' : 'btn btn-default';
        }
        var keys = document.getElementById('screenKeyBar');
        if (keys) {
            keys.style.display = on ? 'flex' : 'none';
        }
    }
});

function startScreenCast() {
    screenPlayer.start();
}

function stopScreenCast() {
    screenPlayer.stop();
}

function toggleScreenAudio() {
    screenPlayer.toggleAudio();
}

function toggleScreenControl() {
    screenPlayer.toggleControl();
}

function sendScreenKey(key) {
    screenPlayer.sendKey(key);
}

function syncLatencyBtn() {
    var btn = document.getElementById('screenLatencyBtn');
    if (!btn) {
        return;
    }
    var low = getLatencyMode() === 'low';
    btn.textContent = low ? '延迟：低' : '延迟：流畅';
    btn.title = low ? '当前低延迟档，点击切回流畅（更抗网络抖动）'
                    : '当前流畅档，点击切到低延迟（画面更跟手）';
    btn.className = low ? 'btn btn-success' : 'btn btn-default';
}

function toggleScreenLatency() {
    setLatencyMode(getLatencyMode() === 'low' ? 'smooth' : 'low');
    syncLatencyBtn();
}

syncLatencyBtn();
