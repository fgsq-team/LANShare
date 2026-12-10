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
