// ============================================================
// 远程相机：独立的 /camera 流，支持网页端切换前后摄像头
// ============================================================

var cameraPlayer = createStreamPlayer({
    path: '/camera',
    stageId: 'cameraStage',
    videoId: 'cameraVideo',
    statusId: 'cameraStatus',
    statusCmd: CAMERA_STATUS,
    startCmd: CAMERA_START,
    stopCmd: CAMERA_STOP,
    switchCmd: CAMERA_SWITCH,
    idleText: '未开始',
    connectingText: '正在连接设备...',
    startingText: '等待设备授予相机权限...',
    streamingText: '相机画面',
    stoppedText: '相机已停止',
    disconnectedText: '连接已断开',
    onFacing: function (front) {
        var btn = document.getElementById('cameraSwitchBtn');
        if (btn) {
            // 按钮文案固定成「切换摄像头」，当前朝向只放在悬停提示里，免得按钮忽长忽短
            btn.setAttribute('title', front ? '当前是前置，点一下切到后置' : '当前是后置，点一下切到前置');
        }
    }
});

function startCameraCast() {
    cameraPlayer.start();
}

function stopCameraCast() {
    cameraPlayer.stop();
}

function switchCameraFacing() {
    cameraPlayer.switchFacing();
}
