package dev.ubuntuvm.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.util.SparseIntArray;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.PointerIcon;
import android.view.View;

final class DesktopView extends View {
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF image = new RectF();
    private final SparseIntArray heldKeys = new SparseIntArray();
    private RfbSession session;

    DesktopView(Context context) {
        super(context);
        setFocusableInTouchMode(true);
        setContentDescription(context.getText(R.string.vm_desktop));
        setBackgroundColor(0xff100f11);
    }

    void connect(RfbSession.Connector connector, Runnable frameReady, Runnable failed) {
        if (session != null) return;
        RfbSession[] opening = new RfbSession[1];
        opening[0] = new RfbSession(this::postInvalidateOnAnimation, () -> post(() -> {
            if (session == opening[0]) {
                disconnect();
                failed.run();
            }
        }), icon -> post(() -> {
            if (session == opening[0]) {
                setPointerIcon(icon != null ? icon
                        : PointerIcon.getSystemIcon(getContext(), PointerIcon.TYPE_NULL));
            }
        }));
        session = opening[0];
        session.start(connector, () -> post(() -> {
            if (session == opening[0]) frameReady.run();
        }));
    }

    void disconnect() {
        if (session != null) session.close();
        session = null;
        image.setEmpty();
        setPointerIcon(null);
        heldKeys.clear();
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (session == null) return;
        boolean firstDraw = image.isEmpty();
        session.draw(canvas, image, paint, getWidth(), getHeight());
        if (firstDraw && !image.isEmpty()) setPointerIcon(getPointerIcon());
    }

    @Override
    public PointerIcon onResolvePointerIcon(MotionEvent event, int pointerIndex) {
        if (!image.contains(event.getX(pointerIndex), event.getY(pointerIndex))) return null;
        return super.onResolvePointerIcon(event, pointerIndex);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (session == null || image.isEmpty()) return false;
        requestFocus();
        int action = event.getActionMasked();
        boolean touch = event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER;
        int buttons = mouseButtons(event);
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) buttons = 0;
        else if (touch) buttons = 1;
        sendPointer(event, buttons, 0);
        if (touch && action == MotionEvent.ACTION_UP) performClick();
        return true;
    }

    @Override
    public boolean performClick() {
        super.performClick();
        return true;
    }

    @Override
    public boolean onHoverEvent(MotionEvent event) {
        if (session == null || image.isEmpty() || event.getActionMasked() != MotionEvent.ACTION_HOVER_MOVE) {
            return super.onHoverEvent(event);
        }
        sendPointer(event, mouseButtons(event), 0);
        return true;
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if (session == null || image.isEmpty()) return super.onGenericMotionEvent(event);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_SCROLL -> {
                float scroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
                if (scroll == 0) return super.onGenericMotionEvent(event);
                sendPointer(event, mouseButtons(event), scroll > 0 ? 8 : 16);
                return true;
            }
            case MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> {
                sendPointer(event, mouseButtons(event), 0);
                return true;
            }
            default -> {
                return super.onGenericMotionEvent(event);
            }
        }
    }

    private static int mouseButtons(MotionEvent event) {
        int state = event.getButtonState();
        int buttons = state & MotionEvent.BUTTON_PRIMARY;
        if ((state & MotionEvent.BUTTON_SECONDARY) != 0) buttons |= 4;
        if ((state & MotionEvent.BUTTON_TERTIARY) != 0) buttons |= 2;
        return buttons;
    }

    private void sendPointer(MotionEvent event, int buttons, int wheel) {
        session.pointer((event.getX() - image.left) / image.width(),
                (event.getY() - image.top) / image.height(), buttons, wheel);
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent event) {
        if (session == null) return super.onKeyDown(code, event);
        int keysym = heldKeys.get(code, 0);
        if (keysym == 0) {
            keysym = keysym(code, event);
            if (keysym == 0) return super.onKeyDown(code, event);
            heldKeys.put(code, keysym);
        }
        session.key(keysym, true);
        return true;
    }

    @Override
    public boolean onKeyUp(int code, KeyEvent event) {
        int keysym = heldKeys.get(code, 0);
        if (session == null || keysym == 0) return super.onKeyUp(code, event);
        heldKeys.delete(code);
        session.key(keysym, false);
        return true;
    }

    @Override
    public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused) releaseKeys();
    }

    @Override
    protected void onFocusChanged(boolean focused, int direction, Rect previous) {
        super.onFocusChanged(focused, direction, previous);
        if (!focused) releaseKeys();
    }

    private void releaseKeys() {
        if (session != null) {
            for (int index = 0; index < heldKeys.size(); index++) {
                session.key(heldKeys.valueAt(index), false);
            }
        }
        heldKeys.clear();
    }

    private static int keysym(int code, KeyEvent event) {
        return switch (code) {
            case KeyEvent.KEYCODE_DEL -> 0xff08;
            case KeyEvent.KEYCODE_TAB -> 0xff09;
            case KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> 0xff0d;
            case KeyEvent.KEYCODE_ESCAPE -> 0xff1b;
            case KeyEvent.KEYCODE_MOVE_HOME -> 0xff50;
            case KeyEvent.KEYCODE_DPAD_LEFT -> 0xff51;
            case KeyEvent.KEYCODE_DPAD_UP -> 0xff52;
            case KeyEvent.KEYCODE_DPAD_RIGHT -> 0xff53;
            case KeyEvent.KEYCODE_DPAD_DOWN -> 0xff54;
            case KeyEvent.KEYCODE_PAGE_UP -> 0xff55;
            case KeyEvent.KEYCODE_PAGE_DOWN -> 0xff56;
            case KeyEvent.KEYCODE_MOVE_END -> 0xff57;
            case KeyEvent.KEYCODE_FORWARD_DEL -> 0xffff;
            case KeyEvent.KEYCODE_SHIFT_LEFT -> 0xffe1;
            case KeyEvent.KEYCODE_SHIFT_RIGHT -> 0xffe2;
            case KeyEvent.KEYCODE_CTRL_LEFT -> 0xffe3;
            case KeyEvent.KEYCODE_CTRL_RIGHT -> 0xffe4;
            case KeyEvent.KEYCODE_ALT_LEFT -> 0xffe9;
            case KeyEvent.KEYCODE_ALT_RIGHT -> 0xffea;
            default -> {
                if (code >= KeyEvent.KEYCODE_F1 && code <= KeyEvent.KEYCODE_F12) {
                    yield 0xffbe + code - KeyEvent.KEYCODE_F1;
                }
                int ch = event.getUnicodeChar(event.getMetaState() & ~KeyEvent.META_CTRL_MASK);
                if (ch < 32 || (ch & KeyCharacterMap.COMBINING_ACCENT) != 0) yield 0;
                yield ch <= 255 ? ch : 0x01000000 | ch;
            }
        };
    }
}
