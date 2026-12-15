package com.fgsqw.lanshare.service;

import android.inputmethodservice.InputMethodService;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.fgsqw.lanshare.R;

/**
 * LANShare 远程键盘输入法。
 * <p>
 * 普通应用拿不到 INJECT_EVENTS，合成不了 KeyEvent，而无障碍只能"改文本"。要拿到真键盘语义
 * （逐字符、退格、方向键、Enter 触发搜索、Ctrl/Alt 组合键、密码框），唯一合规的入口就是自己
 * 当一个输入法：系统会把焦点编辑器的输入连接交给我们，我们再把网页发来的按键转成
 * {@link InputConnection} 调用或 {@link KeyEvent}。
 * </p>
 * <p>
 * 这个输入法没有按键面板，只在屏幕下方留一条提示栏——用户看得见"当前是远程键盘"，
 * 点一下就能切回本机输入法，不会出现"键盘凭空消失还以为手机坏了"的情况。
 * </p>
 *
 * @author fgsq
 * @version 1.0
 */
public class LanInputMethodService extends InputMethodService {

    private static final String PACKAGE = "com.fgsqw.lanshare";
    private static final String CLASS = "com.fgsqw.lanshare.service.LanInputMethodService";

    /** 系统把本输入法切到前台时持有实例，网页按键就是经这里落到当前编辑框的 */
    private static volatile LanInputMethodService instance;

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
    }

    @Override
    public void onDestroy() {
        if (instance == this) {
            instance = null;
        }
        super.onDestroy();
    }

    @Override
    public void onStartInput(EditorInfo attribute, boolean restarting) {
        super.onStartInput(attribute, restarting);
        instance = this;
    }

    /**
     * 本输入法是否正在接管输入。注意返回 true 只代表"被选中"，
     * 具体能否写入还要看当前有没有活动的输入连接（{@link #connection()}）。
     */
    public static boolean isActive() {
        return instance != null;
    }

    /** 稳定的组件 id，用于和 Settings.Secure.DEFAULT_INPUT_METHOD 比对 */
    public static String componentId() {
        return PACKAGE + "/" + CLASS.substring(PACKAGE.length());
    }

    /**
     * 判断系统报来的输入法 id 是不是本输入法。
     * <p>
     * 系统存的是 flattenToShortString 的结果：服务和输入法同包时类名会缩写成 ".service.Xxx"，
     * 实测小米上是 {@code com.sohu.inputmethod.sogou/.SogouIME} 这种形式。个别 ROM 报全名，
     * 所以两种写法都认，别只比缩写——比不中就等于永远认为输入法没接管。
     * </p>
     */
    public static boolean isThisComponent(String id) {
        return componentId().equals(id) || (PACKAGE + "/" + CLASS).equals(id);
    }

    /** 当前活动输入连接，没有焦点编辑器时为 null */
    private static InputConnection connection() {
        LanInputMethodService service = instance;
        if (service == null) {
            return null;
        }
        try {
            return service.getCurrentInputConnection();
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * 把一段文本提交到当前编辑框（中文、长文本、粘贴内容都走这里）。
     *
     * @return 提交成功返回 true
     */
    public static boolean commitText(String text) {
        InputConnection connection = connection();
        if (connection == null || text == null || text.isEmpty()) {
            return false;
        }
        try {
            return connection.commitText(text, 1);
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * 发送一对按下/抬起按键事件，让目标应用按自己的键盘处理逻辑响应（删除、方向、回车、快捷键）。
     *
     * @param keyCode   {@link KeyEvent} 的键码
     * @param metaState {@link KeyEvent} 的修饰键掩码
     * @return 已发出返回 true
     */
    public static boolean sendKey(int keyCode, int metaState) {
        InputConnection connection = connection();
        if (connection == null) {
            return false;
        }
        try {
            long now = System.currentTimeMillis();
            KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState);
            KeyEvent up = new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, metaState);
            // 按下和抬起都要送出去，目标应用才会按自己的键盘逻辑响应（回车搜索、Ctrl+A 全选）
            boolean sent = connection.sendKeyEvent(down);
            return connection.sendKeyEvent(up) || sent;
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * 提示栏：既告诉用户"输入已被远程键盘接管"，也是切回本机输入法的入口。
     */
    @Override
    public View onCreateInputView() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER);
        bar.setBackgroundColor(0xCC202124);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        bar.setPadding(pad, pad, pad, pad);

        TextView tip = new TextView(this);
        tip.setText(R.string.remote_ime_banner);
        tip.setTextColor(0xFFFFFFFF);
        tip.setTextSize(14);
        bar.addView(tip, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView action = new TextView(this);
        action.setText(R.string.remote_ime_switch_back);
        action.setTextColor(0xFF8AB4F8);
        action.setTextSize(14);
        action.setPadding(pad, 0, 0, 0);
        action.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickAnotherKeyboard();
            }
        });
        bar.addView(action, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        return bar;
    }

    /** 我们没有按键面板，但必须让系统把这条提示栏显示出来 */
    @Override
    public boolean onEvaluateInputViewShown() {
        return true;
    }

    private void pickAnotherKeyboard() {
        try {
            Object manager = getSystemService(INPUT_METHOD_SERVICE);
            if (manager instanceof InputMethodManager) {
                ((InputMethodManager) manager).showInputMethodPicker();
            }
        } catch (Exception ignored) {
            // 某些定制 ROM 会限制从输入法里拉起选择器，提示栏留着手动切换即可
        }
    }
}
