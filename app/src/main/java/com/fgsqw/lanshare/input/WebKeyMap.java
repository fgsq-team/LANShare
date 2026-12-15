package com.fgsqw.lanshare.input;

import android.os.Build;
import android.view.KeyEvent;

import java.util.HashMap;
import java.util.Map;

/**
 * 网页 KeyboardEvent 到安卓键码的映射。
 * <p>
 * 只用 {@code code}（物理键位，跨布局稳定），不用 {@code key}（会随大小写和输入法变），
 * 这样同一个键在中文/英文键盘布局下映射结果一致。可打印字符由调用方另行处理。
 * </p>
 *
 * @author fgsq
 * @version 1.0
 */
public final class WebKeyMap {

    /** 网页侧修饰键掩码，与 lanshareStream.js 保持一致 */
    public static final int MOD_CTRL = 1;
    public static final int MOD_ALT = 2;
    public static final int MOD_SHIFT = 4;
    public static final int MOD_META = 8;

    private static final Map<String, Integer> CODE_MAP = new HashMap<>();

    static {
        String letters = "ABCDEFGHIJKLMNOPQRSTUVWXYZ";
        for (int i = 0; i < letters.length(); i++) {
            // KEYCODE_A = 29，且 A~Z 连续
            CODE_MAP.put("Key" + letters.charAt(i), KeyEvent.KEYCODE_A + i);
        }
        String digits = "0123456789";
        for (int i = 0; i < digits.length(); i++) {
            // KEYCODE_0 = 7，且 0~9 连续
            CODE_MAP.put("Digit" + digits.charAt(i), KeyEvent.KEYCODE_0 + i);
            CODE_MAP.put("Numpad" + digits.charAt(i), KeyEvent.KEYCODE_NUMPAD_0 + i);
        }
        CODE_MAP.put("Space", KeyEvent.KEYCODE_SPACE);
        CODE_MAP.put("Enter", KeyEvent.KEYCODE_ENTER);
        CODE_MAP.put("NumpadEnter", KeyEvent.KEYCODE_ENTER);
        CODE_MAP.put("Tab", KeyEvent.KEYCODE_TAB);
        CODE_MAP.put("Escape", KeyEvent.KEYCODE_ESCAPE);
        CODE_MAP.put("Backspace", KeyEvent.KEYCODE_DEL);
        CODE_MAP.put("Delete", KeyEvent.KEYCODE_FORWARD_DEL);
        CODE_MAP.put("ArrowUp", KeyEvent.KEYCODE_DPAD_UP);
        CODE_MAP.put("ArrowDown", KeyEvent.KEYCODE_DPAD_DOWN);
        CODE_MAP.put("ArrowLeft", KeyEvent.KEYCODE_DPAD_LEFT);
        CODE_MAP.put("ArrowRight", KeyEvent.KEYCODE_DPAD_RIGHT);
        // 网页的 Home/End 是文本行内移动，安卓的 KEYCODE_HOME 是回桌面，必须区分开
        CODE_MAP.put("Home", KeyEvent.KEYCODE_MOVE_HOME);
        CODE_MAP.put("End", KeyEvent.KEYCODE_MOVE_END);
        CODE_MAP.put("PageUp", KeyEvent.KEYCODE_PAGE_UP);
        CODE_MAP.put("PageDown", KeyEvent.KEYCODE_PAGE_DOWN);
        CODE_MAP.put("Minus", KeyEvent.KEYCODE_MINUS);
        CODE_MAP.put("Equal", KeyEvent.KEYCODE_EQUALS);
        CODE_MAP.put("BracketLeft", KeyEvent.KEYCODE_LEFT_BRACKET);
        CODE_MAP.put("BracketRight", KeyEvent.KEYCODE_RIGHT_BRACKET);
        CODE_MAP.put("Backslash", KeyEvent.KEYCODE_BACKSLASH);
        CODE_MAP.put("IntlBackslash", KeyEvent.KEYCODE_BACKSLASH);
        CODE_MAP.put("Semicolon", KeyEvent.KEYCODE_SEMICOLON);
        CODE_MAP.put("Quote", KeyEvent.KEYCODE_APOSTROPHE);
        CODE_MAP.put("Backquote", KeyEvent.KEYCODE_GRAVE);
        CODE_MAP.put("Comma", KeyEvent.KEYCODE_COMMA);
        CODE_MAP.put("Period", KeyEvent.KEYCODE_PERIOD);
        CODE_MAP.put("Slash", KeyEvent.KEYCODE_SLASH);
        CODE_MAP.put("CapsLock", KeyEvent.KEYCODE_CAPS_LOCK);
        CODE_MAP.put("ShiftLeft", KeyEvent.KEYCODE_SHIFT_LEFT);
        CODE_MAP.put("ShiftRight", KeyEvent.KEYCODE_SHIFT_RIGHT);
        CODE_MAP.put("ControlLeft", KeyEvent.KEYCODE_CTRL_LEFT);
        CODE_MAP.put("ControlRight", KeyEvent.KEYCODE_CTRL_RIGHT);
        CODE_MAP.put("AltLeft", KeyEvent.KEYCODE_ALT_LEFT);
        CODE_MAP.put("AltRight", KeyEvent.KEYCODE_ALT_RIGHT);
        CODE_MAP.put("MetaLeft", KeyEvent.KEYCODE_META_LEFT);
        CODE_MAP.put("MetaRight", KeyEvent.KEYCODE_META_RIGHT);
        CODE_MAP.put("ContextMenu", KeyEvent.KEYCODE_MENU);
        CODE_MAP.put("VolumeUp", KeyEvent.KEYCODE_VOLUME_UP);
        CODE_MAP.put("VolumeDown", KeyEvent.KEYCODE_VOLUME_DOWN);
        CODE_MAP.put("VolumeMute", KeyEvent.KEYCODE_VOLUME_MUTE);
        CODE_MAP.put("MediaPlayPause", KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
        CODE_MAP.put("MediaNextTrack", KeyEvent.KEYCODE_MEDIA_NEXT);
        CODE_MAP.put("MediaPreviousTrack", KeyEvent.KEYCODE_MEDIA_PREVIOUS);
        for (int i = 1; i <= 12; i++) {
            CODE_MAP.put("F" + i, KeyEvent.KEYCODE_F1 + i - 1);
        }
    }

    private WebKeyMap() {
    }

    /**
     * 键位码转安卓键码。
     *
     * @param code 网页 KeyboardEvent.code
     * @return 未知键位返回 0（KeyEvent 里没有 0 号键码，调用方据此判未知）
     */
    public static int keyCode(String code) {
        if (code == null) {
            return 0;
        }
        Integer value = CODE_MAP.get(code);
        return value == null ? 0 : value;
    }

    /** 是否是纯修饰键：它们只影响 metaState，不该单独当成一次按键发出去 */
    public static boolean isModifier(String code) {
        return code != null && (code.startsWith("Shift") || code.startsWith("Control")
                || code.startsWith("Alt") || code.startsWith("Meta") || "CapsLock".equals(code));
    }

    /**
     * 网页修饰键掩码转 {@link KeyEvent} 的 metaState。
     *
     * @param mods {@link #MOD_CTRL} 等组合
     * @return 安卓修饰键掩码
     */
    public static int metaState(int mods) {
        int state = 0;
        if ((mods & MOD_CTRL) != 0) {
            state |= KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON;
        }
        if ((mods & MOD_ALT) != 0) {
            state |= KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;
        }
        if ((mods & MOD_SHIFT) != 0) {
            state |= KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
        }
        if ((mods & MOD_META) != 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            state |= KeyEvent.META_META_ON | KeyEvent.META_META_LEFT_ON;
        }
        return state;
    }
}
