package com.fgsqw.lanshare.input;

import android.accessibilityservice.AccessibilityService;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.accessibility.AccessibilityNodeInfo;

import com.fgsqw.lanshare.service.ScreenControlService;

/**
 * 不切输入法时的键盘兜底：直接用无障碍往当前焦点输入框写文本。
 * <p>
 * 无障碍没有"注入按键"的能力，只能操作节点，所以这里能做到的上限是"改文本"：
 * {@link AccessibilityNodeInfo#ACTION_SET_TEXT} 是整段替换，想表达"在光标处插入"
 * 就得自己把原值拼回去。退格同理，删的是拼回去的结果。
 * </p>
 * <p>
 * 只有确定写了会出事的情况才放弃（返回 false 交给上层提示）：密码框读不到值，盲写会把用户
 * 已经输进去的口令覆盖掉。焦点节点报不出可编辑标志的情况同理。
 * </p>
 *
 * @author fgsq
 * @version 1.0
 */
public final class NodeTextInjector {

    private static final String TAG = "NodeTextInjector";

    /** 上次写入后的文本和光标位，节点报不出光标时只能自己记账 */
    private static volatile String lastText;
    private static volatile int lastCaret;

    private NodeTextInjector() {
    }

    /** 这条兜底路径是否可用：需要无障碍已连接，且系统版本支持写文本（API 21 起有 ACTION_SET_TEXT） */
    public static boolean isAvailable() {
        return ScreenControlService.getInstance() != null
                && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP;
    }

    /**
     * 往光标处插入文本。
     *
     * @param text 待插入内容
     * @return 写入成功返回 true
     */
    public static boolean insertText(String text) {
        if (text == null || text.isEmpty() || !isAvailable()) {
            Log.d(TAG, "reject=unavailable bound=" + (ScreenControlService.getInstance() != null)
                    + " sdk=" + Build.VERSION.SDK_INT);
            return false;
        }
        AccessibilityNodeInfo node = focusedEditor();
        if (node == null) {
            return false;
        }
        String current = readableText(node);
        if (current == null) {
            Log.d(TAG, "reject=unreadable " + describe(node));
            recycleQuietly(node);
            return false;
        }
        int[] range = caretRange(node, current);
        String merged = current.substring(0, range[0]) + text + current.substring(range[1]);
        return setText(node, merged, range[0] + text.length());
    }

    /**
     * 退格：有选区时删选区，没有选区删光标前一个字符（按码点删，避免把 emoji 拆成半个代理对）。
     *
     * @return 执行成功返回 true；当前没有可删内容时也返回 true，避免上层误判成"通道不可用"
     */
    public static boolean deleteBackward() {
        if (!isAvailable()) {
            return false;
        }
        AccessibilityNodeInfo node = focusedEditor();
        if (node == null) {
            return false;
        }
        String current = readableText(node);
        if (current == null) {
            Log.d(TAG, "reject=unreadable " + describe(node));
            recycleQuietly(node);
            return false;
        }
        int[] range = caretRange(node, current);
        if (range[0] == 0 && range[0] == range[1]) {
            Log.d(TAG, "delete nothing-to-delete currentLen=" + current.length());
            recycleQuietly(node);
            return true;
        }
        int from = range[0] == range[1] ? range[0] - backOffset(current, range[0]) : range[0];
        String merged = current.substring(0, from) + current.substring(range[1]);
        return setText(node, merged, from);
    }

    /**
     * 算出当前的光标 / 选区。
     * <p>
     * 节点报的选区并不可靠：多数输入框在 ACTION_SET_TEXT 之后把 getTextSelectionStart() 返成 -1
     * （意思是"没告诉你"），早先按 0 处理，结果每敲一个字都插到最前面、一次退格能删掉两个字符。
     * 所以这里分三层：文本和上次写入完全一致就沿用记下的光标位；否则用节点报的选区；
     * 都没有就按"光标在末尾"兜底——远程打字最常见的就是这个场景。
     * </p>
     */
    private static int[] caretRange(AccessibilityNodeInfo node, String current) {
        int length = current.length();
        if (lastText != null && current.equals(lastText)) {
            int caret = clampIndex(lastCaret, length);
            return new int[]{caret, caret};
        }
        int start = node.getTextSelectionStart();
        int end = node.getTextSelectionEnd();
        if (start < 0 || end < 0) {
            return new int[]{length, length};
        }
        start = clampIndex(start, length);
        end = clampIndex(end, length);
        return start <= end ? new int[]{start, end} : new int[]{end, start};
    }

    /**
     * 取当前获得输入焦点的可编辑节点。
     *
     * @return 找不到可编辑节点返回 null
     */
    private static AccessibilityNodeInfo focusedEditor() {
        AccessibilityService service = ScreenControlService.getInstance();
        if (service == null) {
            return null;
        }
        AccessibilityNodeInfo root;
        try {
            root = service.getRootInActiveWindow();
        } catch (Exception ignored) {
            return null;
        }
        if (root == null) {
            Log.d(TAG, "reject=no-active-window");
            return null;
        }
        AccessibilityNodeInfo focus;
        try {
            focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (focus == null) {
                Log.d(TAG, "reject=no-input-focus window=" + root.getPackageName()
                        + " children=" + root.getChildCount());
            }
        } catch (Exception ignored) {
            focus = null;
        } finally {
            recycleQuietly(root);
        }
        if (focus == null) {
            return null;
        }
        if (!focus.isEditable()) {
            Log.d(TAG, "reject=not-editable " + describe(focus));
            recycleQuietly(focus);
            return null;
        }
        return focus;
    }

    /** 诊断用：把焦点节点的关键属性拼成一行 */
    private static String describe(AccessibilityNodeInfo node) {
        CharSequence text = node.getText();
        CharSequence hint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ? node.getHintText() : null;
        return "pkg=" + node.getPackageName()
                + " class=" + node.getClassName()
                + " textLen=" + (text == null ? -1 : text.length())
                + " hintLen=" + (hint == null ? -1 : hint.length())
                + " password=" + node.isPassword()
                + " editable=" + node.isEditable()
                + " enabled=" + node.isEnabled()
                + " actions=" + node.getActionList();
    }

    /**
     * 读到节点的可见文本；只有密码框这种"写回去一定出事"的情况返回 null，调用方据此放弃写入。
     * <p>空输入框有两种报法：多数控件把 {@code getText()} 直接留成 null，少数（包括我们自己的
     * 聊天框）把提示语塞进 text 当成内容报。null 是"没有内容"而不是"读不到"——当成读不到，
     * 别的 app 里就一个字也打不出来；提示语当成内容拼回去，则把 hint 写成了真实文本，
     * 退格删的是提示语。{@code isShowingHintText} 是框架给的权威标志，等于 hint 这一层兜住
     * 不置标志的 ROM；自己刚写进去的值不算，否则用户真打了同样的字会被清空。</p>
     * <p>既不报内容也不报标志的自绘输入框会被当成空框覆盖，这是"至少在别的应用里能打字"
     * 和"绝不覆盖看不见的东西"之间的取舍，密码框除外。</p>
     */
    private static String readableText(AccessibilityNodeInfo node) {
        if (node.isPassword()) {
            return null;
        }
        CharSequence text = node.getText();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return text == null ? "" : text.toString();
        }
        if (node.isShowingHintText() || text == null) {
            return "";
        }
        String value = text.toString();
        if (value.isEmpty() || value.equals(lastText)) {
            return value;
        }
        CharSequence hint = node.getHintText();
        return hint != null && value.contentEquals(hint) ? "" : value;
    }

    private static boolean setText(AccessibilityNodeInfo node, String value, int caret) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return false;
        }
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
        try {
            boolean ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            if (!ok) {
                // 自绘引擎（Flutter / 自家渲染层）的无障碍桥常常挂着 ACTION_SET_TEXT 却不实现
                Log.d(TAG, "reject=action-refused " + describe(node));
            } else {
                lastText = value;
                lastCaret = caret;
                // 写完必须自己把光标放回去：不说的话，输入框多半停在 0 或把刚写的内容全选上，
                // 下一次按键就从错的位置开始
                selectQuietly(node, caret);
            }
            return ok;
        } catch (Exception ignored) {
            return false;
        } finally {
            recycleQuietly(node);
        }
    }

    private static void selectQuietly(AccessibilityNodeInfo node, int caret) {
        try {
            Bundle args = new Bundle();
            args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, caret);
            args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, caret);
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args);
        } catch (Exception ignored) {
            // 控件不支持设选区也没关系，记账已经记了，下一次照样从对的位置接着写
        }
    }

    /** 光标前一个字符的跨度，emoji 这种代理对要一次退两格 */
    private static int backOffset(String text, int caret) {
        if (caret <= 0) {
            return 0;
        }
        if (caret >= 2 && Character.isLowSurrogate(text.charAt(caret - 1))
                && Character.isHighSurrogate(text.charAt(caret - 2))) {
            return 2;
        }
        return 1;
    }

    private static int clampIndex(int index, int length) {
        if (index < 0) {
            return 0;
        }
        return index > length ? length : index;
    }

    private static void recycleQuietly(AccessibilityNodeInfo node) {
        if (node == null) {
            return;
        }
        try {
            node.recycle();
        } catch (Exception ignored) {
            // API 24 之后这是空实现，忽略即可
        }
    }
}
