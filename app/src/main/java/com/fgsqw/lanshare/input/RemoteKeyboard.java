package com.fgsqw.lanshare.input;

import android.content.Context;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.inputmethod.InputMethodManager;

import com.alibaba.fastjson.JSONObject;
import com.fgsqw.lanshare.service.LanInputMethodService;
import com.fgsqw.lanshare.utils.LLog;

/**
 * 远程键盘通道选择器：网页的文本和按键该走输入法还是无障碍，都在这里定。
 * <p>
 * 两条通道的能力差别很大，所以按"输入法优先、无障碍兜底"排序：
 * <ul>
 *     <li><b>输入法</b>（用户把 LANShare 选成了当前输入法）：逐字符、退格、方向键、Enter 触发搜索、
 *     Ctrl/Alt 组合键、密码框全都可用，语义和插了个物理键盘一样。</li>
 *     <li><b>无障碍节点</b>（没切输入法）：只能改当前焦点输入框的文本，能做的是插字、退格、回车，
 *     方向键和组合键无能为力，密码框也写不进去。</li>
 * </ul>
 * 键盘能不能用不影响触摸和滚轮——那两样走的是无障碍手势注入，一直是通的。
 * </p>
 *
 * @author fgsq
 * @version 1.0
 */
public final class RemoteKeyboard {

    /** 网页侧键盘事件字段 */
    private static final String FIELD_TYPE = "type";
    private static final String FIELD_CODE = "code";
    private static final String FIELD_KEY = "key";
    private static final String FIELD_MODS = "mods";

    /** 通道：输入法已接管，键盘功能完整 */
    public static final String CHANNEL_IME = "ime";
    /** 通道：只有无障碍节点兜底 */
    public static final String CHANNEL_NODE = "node";
    /** 通道：键盘不可用 */
    public static final String CHANNEL_NONE = "none";

    /** 查当前输入法要走 ContentProvider，状态广播很频繁，缓存一小段时间避免每帧都查 */
    private static final long IME_CACHE_MS = 1000L;
    private static volatile long cacheAt;
    private static volatile boolean cacheSelected;

    private RemoteKeyboard() {
    }

    /**
     * 当前键盘通道，网页据此决定要不要引导用户去切输入法。
     *
     * @param context 上下文，用于读系统当前输入法
     * @return {@link #CHANNEL_IME} / {@link #CHANNEL_NODE} / {@link #CHANNEL_NONE}
     */
    public static String status(Context context) {
        if (isImeSelected(context)) {
            return CHANNEL_IME;
        }
        return NodeTextInjector.isAvailable() ? CHANNEL_NODE : CHANNEL_NONE;
    }

    /** 用户是否已把 LANShare 选成系统当前输入法（选上了但暂时没有焦点输入框也算） */
    public static boolean isImeSelected(Context context) {
        if (context == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (now - cacheAt < IME_CACHE_MS) {
            return cacheSelected;
        }
        cacheAt = now;
        String current;
        try {
            current = Settings.Secure.getString(context.getContentResolver(),
                    Settings.Secure.DEFAULT_INPUT_METHOD);
        } catch (Exception ignored) {
            // 读不到就当没接管，网页会退回无障碍兜底的提示
            cacheSelected = false;
            return false;
        }
        cacheSelected = LanInputMethodService.isThisComponent(current);
        return cacheSelected;
    }

    /**
     * 一段文本直接送进当前输入框（中文、粘贴内容、长文本走这条，不经过键码）。
     *
     * @param text 待输入文本
     * @return 已写入返回 true
     */
    public static boolean sendText(Context context, String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        if (isImeSelected(context) && LanInputMethodService.commitText(text)) {
            return true;
        }
        if (NodeTextInjector.insertText(text)) {
            return true;
        }
        LLog.debug("远程文本输入失败：输入法未接管且无可写节点, length=" + text.length());
        return false;
    }

    /**
     * 处理网页发来的按键事件。
     * <p>
     * 只认 down：浏览器长按会自动重复派发 keydown，退格/方向键长按连发由它驱动；
     * 手机端不维护按下状态，也就不会出现"按键卡住"的残局。
     * </p>
     *
     * @param data 网页事件，含 type/code/key/mods
     * @return 已被某个通道接受返回 true
     */
    public static boolean onKeyEvent(Context context, JSONObject data) {
        if (data == null || !"down".equals(data.getString(FIELD_TYPE))) {
            return true;
        }
        String code = data.getString(FIELD_CODE);
        String key = data.getString(FIELD_KEY);
        int mods = data.getIntValue(FIELD_MODS);
        // 纯修饰键只是一种状态，不是一次输入
        if (WebKeyMap.isModifier(code)) {
            return true;
        }
        boolean hasCommand = (mods & (WebKeyMap.MOD_CTRL | WebKeyMap.MOD_ALT | WebKeyMap.MOD_META)) != 0;
        int keyCode = WebKeyMap.keyCode(code);

        if (isImeSelected(context) && sendImeKey(key, keyCode, mods, hasCommand)) {
            return true;
        }
        if (hasCommand) {
            // 组合键只有输入法这条路，无障碍节点表达不了"按住 Ctrl 再按 A"
            return false;
        }
        if (keyCode == 0) {
            return sendNodeText(key);
        }
        return sendNodeKey(keyCode, key);
    }

    /**
     * 输入法通道：可打印字符按文本提交（大小写和符号浏览器已经算好，不该再受安卓 shift 表影响），
     * 其余键发真实 KeyEvent，交给目标应用自己的键盘处理逻辑。
     */
    private static boolean sendImeKey(String key, int keyCode, int mods, boolean hasCommand) {
        if (!hasCommand && isPrintable(key) && LanInputMethodService.commitText(key)) {
            return true;
        }
        if (keyCode == 0) {
            return false;
        }
        return LanInputMethodService.sendKey(keyCode, WebKeyMap.metaState(mods));
    }

    /** 无障碍兜底的按键：只处理能表达成"改文本"的几个 */
    private static boolean sendNodeKey(int keyCode, String key) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_DEL:
                return NodeTextInjector.deleteBackward();
            case KeyEvent.KEYCODE_ENTER:
                // 无障碍没有公开的"触发 IME 回车"动作，只能塞一个换行；搜索/发送键得走输入法通道
                return NodeTextInjector.insertText("\n");
            case KeyEvent.KEYCODE_SPACE:
                return NodeTextInjector.insertText(" ");
            case KeyEvent.KEYCODE_TAB:
                return NodeTextInjector.insertText("\t");
            default:
                return isPrintable(key) && NodeTextInjector.insertText(key);
        }
    }

    private static boolean sendNodeText(String key) {
        return isPrintable(key) && NodeTextInjector.insertText(key);
    }

    /** 单个可打印字符（不含控制字符） */
    private static boolean isPrintable(String key) {
        return key != null && key.length() == 1 && !Character.isISOControl(key.charAt(0));
    }

    /**
     * 拉起系统输入法选择器，供设置页和网页引导使用。
     *
     * @param context 上下文
     */
    public static void showKeyboardPicker(Context context) {
        if (context == null) {
            return;
        }
        try {
            Object manager = context.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (manager instanceof InputMethodManager) {
                ((InputMethodManager) manager).showInputMethodPicker();
            }
        } catch (Exception ignored) {
            LLog.debug("拉起输入法选择器失败");
        }
    }
}
