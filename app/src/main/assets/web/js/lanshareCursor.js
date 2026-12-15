// ============================================================
// 对端是电脑时的指针输入：网页的鼠标事件直接映射成对方的鼠标动作
//
// 触屏组件（lanshareStream.js 里那套）要把滚轮折成滑动手势、右键折成长按、
// 多指合成一条老协议，因为手机收不到「鼠标」只能收手势。对端换成电脑之后
// 这些折算全成了累赘：网页的按钮、滚轮、侧键和 Windows 的输入本来就一一对应，
// 再套一层「攒 60ms + 拆成几段手势」只会让滚轮发涩、右键慢半拍。
//
// 所以分成两个组件，命令号仍然共用一套线协议（17 触摸/点击、22 手势滚动、
// 23 原生滚轮），由 /initConfig 注册的 input 字段决定走哪一个——两端一份网页。
// ============================================================

/**
 * @param api {
 *   sendJson(object)          发一条命令
 *   point(event, clamp)       事件 → 归一化坐标；clamp=true 时越界贴边而不是丢掉
 *   displayHeight()           画面在网页上的显示高度（CSS 像素），把双指拖动折算成滚轮像素
 *   isActive()                控制开关已开且正在推流
 *   onHoverState(on)          「光标跟随」状态变化，页面据此改按钮
 * }
 */
function createCursorInput(api) {
    var HOVER_KEY = 'lanshare_hover_follow';
    // 手指笔画的轻点容差（CSS 像素）：位移不超过这个量就算「点一下」，不算滚动
    var TAP_SLOP = 8;
    // 按住的键位：pointerId:button -> btn。同一根指针连按两个键时 pointerId 是同一个，
    // 必须按键位分开记账，否则第一个键的「抬起」会被第二个键盖掉，本机左键就卡在按下状态。
    // 值存按键号本身，所以判存在要用 !== undefined——左键是 0，真值判断会漏掉它。
    var held = {};
    var heldCount = 0;
    // 正在驱动光标的那根指针；手机上第二根手指不复制光标，改成双指滚动
    var pressId = null;
    var dragScroll = null;
    // 最后一次落点：指针滑出画面时用它收尾，保证「按下」一定有对应的「抬起」
    var last = [0.5, 0.5];
    var hover = (function () {
        try {
            return localStorage.getItem(HOVER_KEY) === '1';
        } catch (e) {
            return false;
        }
    })();
    var hoverSentAt = 0;

    /** 协议里的 btn：0 左 1 中 2 右 3 后退 4 前进，和服务端 win.rs 的按键表一致 */
    function buttonOf(event) {
        var button = event.button;
        return button >= 0 && button <= 4 ? button : 0;
    }

    function slot(event, button) {
        return event.pointerId + ':' + button;
    }

    function press(event, point) {
        var button = buttonOf(event);
        var key = slot(event, button);
        if (held[key] !== undefined) {
            return;
        }
        held[key] = button;
        heldCount++;
        pressId = event.pointerId;
        last = point;
        // 抓住指针：拖到画面外的页面上也照样收到「抬起」，不然对方的键会一直卡在按下
        try {
            event.target.setPointerCapture(event.pointerId);
        } catch (e) {
        }
        // pt 只在诊断时用：平板接鼠标时，滚轮有可能被浏览器派发成一次拖拽而不是 wheel，
        // 带上 pointerType 才能分清「网页真按住了鼠标键」和「浏览器替鼠标编了一段触摸」。
        api.sendJson({ cmd: SCREEN_TOUCH, phase: 'begin', id: event.pointerId, x: point[0], y: point[1], t: 0, btn: button, pt: event.pointerType || '' });
    }

    /** 抬起某个键位。button 省略时把这个指针上所有还按着的键都收掉。 */
    function release(event, point, button) {
        var keys = [];
        for (var key in held) {
            if (key.indexOf(event.pointerId + ':') !== 0) {
                continue;
            }
            if (typeof button === 'number' && held[key] !== button) {
                continue;
            }
            keys.push(key);
        }
        for (var i = 0; i < keys.length; i++) {
            var vk = keys[i];
            api.sendJson({
                cmd: SCREEN_TOUCH,
                phase: 'end',
                id: event.pointerId,
                x: point[0],
                y: point[1],
                t: 12,
                btn: held[vk]
            });
            delete held[vk];
            heldCount--;
        }
        if (heldCount <= 0) {
            heldCount = 0;
            pressId = null;
        }
    }

    function onPointerDown(event) {
        if (!api.isActive()) {
            return;
        }
        // 全屏按钮这类页面控件嵌在舞台里，点它们不该动对方的光标
        if (event.target && event.target.closest && event.target.closest('button')) {
            return;
        }
        var point = api.point(event, true);
        if (!point) {
            return;
        }
        // 拦住浏览器自己的默认动作：中键开新页/自动滚动、侧键前进后退、按下时选中页面文字
        event.preventDefault();
        if (event.pointerType === 'touch') {
            // 平板接鼠标时，浏览器不给 wheel 事件，滚轮被模拟成一次 pointerType=touch 的拖拽
            //（日志实测：44 条滚轮全是 touch，命令 23 一条没有）。对端是电脑时把这种笔画当滚轮
            // 才符合预期：手指＝滚动＋轻点，真正的按住拖拽交给鼠标（pt=mouse）。
            beginScrollDrag(event, point);
            return;
        }
        if (pressId !== null && pressId !== event.pointerId) {
            // 电脑只有一个光标，第二根指针表达不了第二个鼠标，改成滚动
            beginScrollDrag(event, point);
            return;
        }
        press(event, point);
    }

    /** 开始一段「只滚动不按键」的笔画；按下点留着，没位移就当作一次轻点 */
    function beginScrollDrag(event, point) {
        dragScroll = {
            id: event.pointerId,
            x: event.clientX,
            y: event.clientY,
            point: point,
            raw: 0,
            scrolled: false
        };
    }

    /** 轻点：按下和抬起同一点，服务端合成一次左键单击 */
    function tap(stroke) {
        api.sendJson({ cmd: SCREEN_TOUCH, phase: 'begin', id: stroke.id, x: stroke.point[0], y: stroke.point[1], t: 0, btn: 0, pt: 'touch' });
        api.sendJson({ cmd: SCREEN_TOUCH, phase: 'end', id: stroke.id, x: stroke.point[0], y: stroke.point[1], t: 12, btn: 0 });
    }

    function onPointerMove(event) {
        if (!api.isActive()) {
            return;
        }
        if (dragScroll && dragScroll.id === event.pointerId) {
            event.preventDefault();
            // 手指往下拖 = 内容跟着往下走 = 往上翻，和滚轮向上同一个方向，所以位移不取反
            var dy = event.clientY - dragScroll.y;
            var dx = event.clientX - dragScroll.x;
            dragScroll.x = event.clientX;
            dragScroll.y = event.clientY;
            dragScroll.raw += Math.abs(dx) + Math.abs(dy);
            // 没超过轻点容差的位移不发滚轮，也别把它定性成滚动
            if (!dragScroll.scrolled) {
                if (dragScroll.raw < TAP_SLOP) {
                    return;
                }
                dragScroll.scrolled = true;
            }
            // 落点带按下那一刻的即可，仅作参考：服务端滚轮不会为它移动光标，
            // 而这段笔画的实时坐标是浏览器模拟滚轮时编出来的，拿它当落点反而会误导排查
            sendWheel(dragScroll.point, dx, dy);
            return;
        }
        var point = api.point(event, true);
        if (!point) {
            return;
        }
        var tracking = heldCount > 0 && pressId === event.pointerId;
        // 光标跟随：只有开着、且当前没有拖拽时，才把网页上的移动回写成对方光标位置。
        // 默认关——在电脑自己打开页面时，画面里就是这块屏，绝对坐标回写会形成反馈环。
        if (!tracking && !hover) {
            return;
        }
        var now = event.timeStamp || 0;
        if (now - hoverSentAt < 16) {
            return;
        }
        hoverSentAt = now;
        last = point;
        // 按住拖拽和空移动在线协议上是同一条 move，服务端按当前有没有键位决定要不要挪光标
        api.sendJson({ cmd: SCREEN_TOUCH, phase: 'move', id: event.pointerId, x: point[0], y: point[1], t: 0 });
    }

    function onPointerUp(event) {
        if (dragScroll && dragScroll.id === event.pointerId) {
            var stroke = dragScroll;
            dragScroll = null;
            // 整段没有效位移就说明是在点一下，而不是在滚
            if (!stroke.scrolled) {
                tap(stroke);
            }
            return;
        }
        var button = buttonOf(event);
        if (held[slot(event, button)] === undefined) {
            return;
        }
        event.preventDefault();
        release(event, api.point(event, true) || last, button);
    }

    function onPointerCancel(event) {
        if (dragScroll && dragScroll.id === event.pointerId) {
            dragScroll = null;
            return;
        }
        if (held[slot(event, buttonOf(event))] === undefined) {
            return;
        }
        api.sendJson({ cmd: SCREEN_TOUCH, phase: 'cancel', id: event.pointerId, x: last[0], y: last[1], t: 0 });
        reset();
    }

    /** 一次滚轮：像素位移直接给服务端折算成 Windows 的滚轮刻度，不攒、不拆段 */
    function sendWheel(point, dx, dy) {
        if (!dx && !dy) {
            return;
        }
        api.sendJson({ cmd: SCREEN_WHEEL, x: point[0], y: point[1], dx: dx, dy: dy });
    }

    /**
     * deltaMode 换成 CSS 像素：0 本来就是像素，1 是「行」（一行按 33px 算，
     * 和浏览器自己滚动的观感一致），2 是「页」。
     */
    function wheelPixels(event) {
        var x = event.deltaX || 0;
        var y = event.deltaY || 0;
        if (event.deltaMode === 1) {
            x *= 33;
            y *= 33;
        } else if (event.deltaMode === 2) {
            var page = api.displayHeight() || window.innerHeight || 800;
            x *= page;
            y *= page;
        }
        // 浏览器 deltaY 向下为正，Windows 滚轮向上为正。交给服务端的 dy 沿用触屏那条路的
        // 约定（负 = 往下滚，正 = 往上滚），服务端乘 1.2 就是 Windows 的滚轮 delta；
        // 横向两边方向一致，不取反。
        return [x, -y];
    }

    function onWheel(event) {
        if (!api.isActive()) {
            return;
        }
        var point = api.point(event, true);
        if (!point) {
            return;
        }
        // 拦住页面自己的滚动，否则滚一下变成「网页和对方电脑一起滚」
        event.preventDefault();
        var pixels = wheelPixels(event);
        sendWheel(point, pixels[0], pixels[1]);
    }

    /** 关掉控制时清账：服务端收到 16 号命令自己会把按住的键抬掉，这里不用再发 */
    function reset() {
        held = {};
        heldCount = 0;
        pressId = null;
        dragScroll = null;
    }

    function setHover(on) {
        hover = !!on;
        try {
            localStorage.setItem(HOVER_KEY, hover ? '1' : '0');
        } catch (e) {
        }
        if (api.onHoverState) {
            api.onHoverState(hover);
        }
    }

    return {
        onPointerDown: onPointerDown,
        onPointerMove: onPointerMove,
        onPointerUp: onPointerUp,
        onPointerCancel: onPointerCancel,
        onWheel: onWheel,
        reset: reset,
        isHover: function () {
            return hover;
        },
        toggleHover: function () {
            setHover(!hover);
            return hover;
        }
    };
}
