package app.keelbridge;

import android.inputmethodservice.InputMethodService;
import android.view.KeyEvent;
import android.view.inputmethod.InputConnection;

/**
 * KEEL Bridge keyboard (v0.10.0): accessibility cannot inject hardware key
 * events, but an IME can send them to the focused field through its
 * InputConnection. Owner selects "KEEL Bridge keys" as the keyboard
 * when your agent needs WASD/arrows/enter in a game or form; switching back
 * is the owner's normal keyboard switch. No visible keyboard UI: it
 * exists purely as a key-event pipe, and only while selected.
 */
public class KeelImeService extends InputMethodService {
    public static volatile KeelImeService instance;

    @Override public void onCreate() { super.onCreate(); instance = this; }
    @Override public void onDestroy() { instance = null; super.onDestroy(); }

    /** Send one key down+up. Returns false when no field is bound. */
    public boolean sendKey(int keyCode) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return false;
        long now = System.currentTimeMillis();
        boolean down = ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
        boolean up = ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
        return down && up;
    }

    public boolean commit(String text) {
        InputConnection ic = getCurrentInputConnection();
        return ic != null && ic.commitText(text, 1);
    }

    /** Common names -> keycodes, so the client can say "w" / "enter". */
    public static int keyCodeFor(String name) {
        if (name == null) return -1;
        String n = name.trim().toLowerCase();
        if (n.length() == 1) {
            char c = n.charAt(0);
            if (c >= 'a' && c <= 'z') return KeyEvent.KEYCODE_A + (c - 'a');
            if (c >= '0' && c <= '9') return KeyEvent.KEYCODE_0 + (c - '0');
            if (c == ' ') return KeyEvent.KEYCODE_SPACE;
        }
        switch (n) {
            case "enter": return KeyEvent.KEYCODE_ENTER;
            case "space": return KeyEvent.KEYCODE_SPACE;
            case "tab": return KeyEvent.KEYCODE_TAB;
            case "esc": case "escape": return KeyEvent.KEYCODE_ESCAPE;
            case "backspace": case "del": return KeyEvent.KEYCODE_DEL;
            case "delete": return KeyEvent.KEYCODE_FORWARD_DEL;
            case "up": return KeyEvent.KEYCODE_DPAD_UP;
            case "down": return KeyEvent.KEYCODE_DPAD_DOWN;
            case "left": return KeyEvent.KEYCODE_DPAD_LEFT;
            case "right": return KeyEvent.KEYCODE_DPAD_RIGHT;
            case "shift": return KeyEvent.KEYCODE_SHIFT_LEFT;
            case "ctrl": return KeyEvent.KEYCODE_CTRL_LEFT;
            case "alt": return KeyEvent.KEYCODE_ALT_LEFT;
            default:
                try { return Integer.parseInt(n); }
                catch (NumberFormatException e) { return -1; }
        }
    }
}
