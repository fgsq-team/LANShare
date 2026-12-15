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
        // 输入框的说明跟着对端设备改口：同一份网页，对面可能是手机也可能是电脑
        var input = document.getElementById('screenTextInput');
        if (input) {
            input.placeholder = isCursorInput()
                ? '输入文字，回车或点发送写入电脑当前的输入框'
                : '输入文字，回车或点发送写入手机输入框';
        }
    },
    onKeyboardState: function (channel, capturing) {
        var badge = document.getElementById('screenKbBadge');
        if (badge) {
            if (channel === 'native') {
                // PC 端走系统级注入（Windows 的 SendInput），不存在输入法/无障碍那套限制
                badge.textContent = '键盘：完整';
                badge.className = 'kb-badge kb-ok';
                badge.title = '按键直接注入这台电脑，逐字符、方向键、回车、Ctrl/Alt/Win 组合键都可用';
            } else if (channel === 'ime') {
                badge.textContent = '键盘：完整';
                badge.className = 'kb-badge kb-ok';
                badge.title = '已接管输入法：逐字符、方向键、回车搜索、Ctrl/Alt 组合键、密码框都可用';
            } else if (channel === 'node') {
                badge.textContent = '键盘：仅文字';
                badge.className = 'kb-badge kb-warn';
                badge.title = '只能往当前输入框写文字。在手机上把输入法切换成「LANShare 远程键盘」可解锁完整按键';
            } else {
                badge.textContent = '键盘：不可用';
                badge.className = 'kb-badge kb-off';
                badge.title = '需要无障碍服务已开启，或在手机上选择「LANShare 远程键盘」输入法';
            }
        }
        var btn = document.getElementById('screenKeyCaptureBtn');
        if (btn) {
            btn.textContent = capturing ? '键盘跟随：开' : '键盘跟随：关';
            btn.className = 'kb-toggle' + (capturing ? ' kb-on' : '');
            btn.disabled = channel === 'none';
        }
    },
    onHoverState: function (on) {
        var btn = document.getElementById('screenHoverBtn');
        if (!btn) {
            return;
        }
        btn.textContent = on ? '光标跟随：开' : '光标跟随：关';
        btn.className = on ? 'btn btn-success screen-cursor-only' : 'btn btn-default screen-cursor-only';
        btn.title = on ? '网页上的鼠标移动会同步成对方电脑的光标位置，点击「光标跟随：关」停止'
                       : '只在点击时移动对方光标；开启后网页上的移动也会带动它（在电脑自己打开页面时容易和画面互相干扰）';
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

/** 光标跟随（PC 对端专用）：开了才把网页上的鼠标移动回写到对方电脑 */
function toggleScreenHover() {
    screenPlayer.toggleHoverFollow();
}

function toggleScreenKeyCapture() {
    screenPlayer.toggleKeyCapture();
}

/** 文本框里的内容整段发过去：中文、长文本、粘贴内容都不必逐键模拟 */
function sendScreenText() {
    var input = document.getElementById('screenTextInput');
    if (!input) {
        return;
    }
    var text = input.value;
    if (!text) {
        return;
    }
    if (!screenPlayer.sendText(text)) {
        if (window.lightyear) {
            lightyear.notify('控制未开启，文本没有发送到设备', 'warning', 1500);
        }
        return;
    }
    input.value = '';
    input.focus();
}

(function bindScreenTextInput() {
    var input = document.getElementById('screenTextInput');
    if (!input) {
        return;
    }
    input.addEventListener('keydown', function (event) {
        if (event.key === 'Enter') {
            event.preventDefault();
            sendScreenText();
        }
    });
})();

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
