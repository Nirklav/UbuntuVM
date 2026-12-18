package dev.ubuntuvm.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.hardware.input.InputManager;
import android.text.InputType;
import android.util.SparseIntArray;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.PointerIcon;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.Toast;

final class DesktopView extends FrameLayout implements InputManager.InputDeviceListener {
    private static final float TOUCHPAD_GAIN = 1.5f;
    private static final int NO_MOUSE = -1;
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint fallbackCursorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path fallbackCursor = new Path();
    private final RectF image = new RectF();
    private final RectF cursorArea = new RectF();
    private final SparseIntArray heldKeys = new SparseIntArray();
    private final SparseIntArray extraModifiers = new SparseIntArray();
    private final InputManager inputManager;
    private final TouchpadGesture touchpad;
    private final SharedFramebufferView sharedDisplay;
    private RfbSession session;
    private RfbSession.Cursor cursor;
    private int mouseDeviceId = NO_MOUSE;
    private float pointerX = 0.5f;
    private float pointerY = 0.5f;
    private boolean appWindow;
    private boolean directTouch;
    private int directPointer = -1;
    private Runnable extraModifiersChanged = () -> {};
    private final Runnable resizeDisplay = () -> {
        if (session != null && getWidth() > 0 && getHeight() > 0) {
            session.requestSize(windowSize(getWidth(), getHeight()));
        }
    };

    DesktopView(Context context) {
        super(context);
        inputManager = context.getSystemService(InputManager.class);
        float density = context.getResources().getDisplayMetrics().density;
        touchpad = new TouchpadGesture(ViewConfiguration.get(context), density, this::sendTouchpadPointer);
        fallbackCursor.moveTo(0, 0);
        fallbackCursor.lineTo(0, 16 * density);
        fallbackCursor.lineTo(4 * density, 12 * density);
        fallbackCursor.lineTo(7 * density, 18 * density);
        fallbackCursor.lineTo(10 * density, 16.5f * density);
        fallbackCursor.lineTo(7 * density, 10.5f * density);
        fallbackCursor.lineTo(13 * density, 10.5f * density);
        fallbackCursor.close();
        fallbackCursorPaint.setStrokeWidth(1.5f * density);
        fallbackCursorPaint.setStrokeJoin(Paint.Join.ROUND);
        setFocusableInTouchMode(true);
        setDefaultFocusHighlightEnabled(false);
        setContentDescription(context.getText(R.string.vm_desktop));
        setBackgroundColor(0xff100f11);
        sharedDisplay = new SharedFramebufferView(context);
        addView(sharedDisplay, new LayoutParams(-1, -1));
    }

    static WindowInsets applyWindowInsetsPadding(View view, WindowInsets insets) {
        Insets safe = insets.getInsets(WindowInsets.Type.systemBars()
                | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
        view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
        return insets;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        inputManager.registerInputDeviceListener(this, null);
    }

    @Override
    protected void onDetachedFromWindow() {
        inputManager.unregisterInputDeviceListener(this);
        releaseInput();
        mouseDeviceId = NO_MOUSE;
        super.onDetachedFromWindow();
    }

    @Override
    public void onInputDeviceAdded(int id) {}

    @Override
    public void onInputDeviceRemoved(int id) {
        if (id == mouseDeviceId) useMouse(NO_MOUSE);
    }

    @Override
    public void onInputDeviceChanged(int id) {}

    void connect(RfbSession.Connector connector, Runnable frameReady, Runnable failed) {
        if (session != null) return;
        RfbSession opening = new RfbSession(false);
        attachSession(opening, frameReady, failed);
        opening.start(connector);
    }

    void attachSession(RfbSession session, Runnable frameReady, Runnable failed) {
        this.session = session;
        appWindow = session.resizesWindow();
        if (appWindow) resizeDisplay.run();
        sharedDisplay.onHardwareReady(session::refreshWindow);
        session.setListener(new RfbSession.Listener() {
            @Override
            public void redraw() {
                postInvalidateOnAnimation();
            }

            @Override
            public void firstFrame() {
                if (mouseDeviceId == NO_MOUSE) session.pointer(pointerX, pointerY, 0, 0);
                frameReady.run();
                getContext().getSystemService(InputMethodManager.class).restartInput(DesktopView.this);
            }

            @Override
            public void disconnected() {
                detachSession();
                failed.run();
            }

            @Override
            public void textRejected() {
                Toast.makeText(getContext(), R.string.vm_guest_app_text_rejected, Toast.LENGTH_SHORT).show();
            }

            @Override
            public void cursorChanged(RfbSession.Cursor shape) {
                cursor = shape;
                setPointerIcon(shape != null ? PointerIcon.create(shape.bitmap(), shape.hotspotX(), shape.hotspotY())
                        : PointerIcon.getSystemIcon(getContext(), PointerIcon.TYPE_NULL));
                postInvalidateOnAnimation();
            }

            @Override
            public void sharedModeChanged(SharedFramebufferView.Mode mode) {
                sharedDisplay.show(mode);
            }
        }, sharedDisplay);
        session.refreshWindow();
        invalidate();
    }

    record Pointer(float x, float y) {}

    Pointer pointerPosition() {
        return new Pointer(pointerX, pointerY);
    }

    void setPointerPosition(Pointer position) {
        pointerX = position.x();
        pointerY = position.y();
    }

    static RfbSession.Size windowSize(int width, int height) {
        float scale = Math.min(1f, Math.min(2560f / width, 1440f / height));
        return new RfbSession.Size(Math.max(320, Math.round(width * scale)),
                Math.max(240, Math.round(height * scale)));
    }

    void closeApp() {
        if (session != null) session.closeApp();
    }

    boolean isShowing(RfbSession current) {
        return session == current;
    }

    void setDirectTouch(boolean direct) {
        if (directTouch == direct) return;
        touchpad.cancel();
        releaseDirectTouch();
        directTouch = direct;
    }

    void onExtraModifiersChanged(Runnable listener) {
        extraModifiersChanged = listener;
    }

    boolean isExtraModifierActive(int code) {
        return extraModifiers.indexOfKey(code) >= 0;
    }

    void toggleExtraModifier(int code, int keysym) {
        if (session == null) return;
        boolean pressed = !isExtraModifierActive(code);
        if (pressed) extraModifiers.put(code, keysym);
        else extraModifiers.delete(code);
        if (heldKeys.indexOfKey(code) < 0) session.key(code, keysym, pressed, false);
        extraModifiersChanged.run();
    }

    void clearExtraModifiers() {
        if (extraModifiers.size() == 0) return;
        if (session != null) {
            for (int index = 0; index < extraModifiers.size(); index++) {
                int code = extraModifiers.keyAt(index);
                if (heldKeys.indexOfKey(code) < 0) session.key(code, extraModifiers.valueAt(index), false, false);
            }
        }
        extraModifiers.clear();
        extraModifiersChanged.run();
    }

    void pressExtraKey(int code, int keysym) {
        if (session == null || heldKeys.indexOfKey(code) >= 0) return;
        session.key(code, keysym, true, false);
        session.key(code, keysym, false, false);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldWidth, int oldHeight) {
        super.onSizeChanged(w, h, oldWidth, oldHeight);
        if (appWindow) {
            removeCallbacks(resizeDisplay);
            postDelayed(resizeDisplay, 200);
        }
    }

    void disconnect() {
        RfbSession current = session;
        detachSession();
        if (current != null) current.close();
    }

    void detachSession() {
        removeCallbacks(resizeDisplay);
        releaseInput();
        mouseDeviceId = NO_MOUSE;
        if (session != null) session.setListener(null, null);
        sharedDisplay.onHardwareReady(null);
        session = null;
        appWindow = false;
        sharedDisplay.show(null);
        cursor = null;
        pointerX = pointerY = 0.5f;
        image.setEmpty();
        setPointerIcon(null);
        invalidate();
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        boolean firstDraw = image.isEmpty();
        if (session != null) session.draw(canvas, image, paint, getWidth(), getHeight());
        sharedDisplay.fit(image);
        super.dispatchDraw(canvas);
        if (firstDraw && !image.isEmpty()) setPointerIcon(getPointerIcon());
        if (mouseDeviceId == NO_MOUSE && !image.isEmpty()) drawTouchCursor(canvas);
    }

    private void drawTouchCursor(Canvas canvas) {
        float x = image.left + pointerX * (image.width() - 1);
        float y = image.top + pointerY * (image.height() - 1);
        int save = canvas.save();
        canvas.clipRect(image);
        if (cursor == null) {
            canvas.translate(x, y);
            fallbackCursorPaint.setColor(0xff000000);
            fallbackCursorPaint.setStyle(Paint.Style.STROKE);
            canvas.drawPath(fallbackCursor, fallbackCursorPaint);
            fallbackCursorPaint.setColor(0xffffffff);
            fallbackCursorPaint.setStyle(Paint.Style.FILL);
            canvas.drawPath(fallbackCursor, fallbackCursorPaint);
        } else {
            x -= cursor.hotspotX();
            y -= cursor.hotspotY();
            cursorArea.set(x, y, x + cursor.bitmap().getWidth(), y + cursor.bitmap().getHeight());
            canvas.drawBitmap(cursor.bitmap(), null, cursorArea, paint);
        }
        canvas.restoreToCount(save);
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
        if (event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)
                && event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER) {
            useMouse(NO_MOUSE);
            if (directTouch) sendDirectTouch(event);
            else if (touchpad.onTouchEvent(event)) performClick();
            return true;
        }
        int action = event.getActionMasked();
        int buttons = mouseButtons(event);
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) buttons = 0;
        sendAbsolutePointer(event, buttons, 0);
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
        sendAbsolutePointer(event, mouseButtons(event), 0);
        return true;
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if (session == null || image.isEmpty()) return super.onGenericMotionEvent(event);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_SCROLL -> {
                float scroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
                if (scroll == 0) return super.onGenericMotionEvent(event);
                sendAbsolutePointer(event, mouseButtons(event), scroll > 0 ? 8 : 16);
                return true;
            }
            case MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> {
                sendAbsolutePointer(event, mouseButtons(event), 0);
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

    private void sendAbsolutePointer(MotionEvent event, int buttons, int wheel) {
        touchpad.cancel();
        releaseDirectTouch();
        if (event.isFromSource(InputDevice.SOURCE_MOUSE) || event.isFromSource(InputDevice.SOURCE_TOUCHPAD)) {
            useMouse(event.getDeviceId());
        }
        sendPointerAt(event.getX(), event.getY(), buttons, wheel);
    }

    private void sendDirectTouch(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_CANCEL) {
            releaseDirectTouch();
            return;
        }
        if (action == MotionEvent.ACTION_DOWN && image.contains(event.getX(), event.getY())) {
            directPointer = event.getPointerId(0);
        }
        if (directPointer == -1) return;
        int index = event.findPointerIndex(directPointer);
        if (index < 0) {
            releaseDirectTouch();
            return;
        }
        boolean released = (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP)
                && index == event.getActionIndex();
        sendPointerAt(event.getX(index), event.getY(index), released ? 0 : 1, 0);
        if (released) {
            directPointer = -1;
            if (action == MotionEvent.ACTION_UP) performClick();
        }
    }

    private void releaseDirectTouch() {
        if (directPointer == -1) return;
        directPointer = -1;
        if (session != null) session.pointer(pointerX, pointerY, 0, 0);
    }

    private void sendPointerAt(float x, float y, int buttons, int wheel) {
        pointerX = clamp((x - image.left) / image.width());
        pointerY = clamp((y - image.top) / image.height());
        session.pointer(pointerX, pointerY, buttons, wheel);
        if (mouseDeviceId == NO_MOUSE) postInvalidateOnAnimation();
    }

    private void sendTouchpadPointer(float dx, float dy, int buttons, int wheel) {
        if (session == null || image.isEmpty()) return;
        pointerX = clamp(pointerX + TOUCHPAD_GAIN * dx / image.width());
        pointerY = clamp(pointerY + TOUCHPAD_GAIN * dy / image.height());
        session.pointer(pointerX, pointerY, buttons, wheel);
        if (dx != 0 || dy != 0) postInvalidateOnAnimation();
    }

    private void useMouse(int deviceId) {
        boolean wasUsingMouse = mouseDeviceId != NO_MOUSE;
        mouseDeviceId = deviceId;
        if (wasUsingMouse != (deviceId != NO_MOUSE)) postInvalidateOnAnimation();
    }

    private static float clamp(float coordinate) {
        return Math.max(0, Math.min(1, coordinate));
    }

    @Override
    public boolean onCheckIsTextEditor() {
        return session != null;
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo info) {
        if (session == null) return null;
        // Some keyboards still compose words with NO_SUGGESTIONS alone.
        info.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        info.imeOptions = EditorInfo.IME_ACTION_NONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING;
        info.initialSelStart = 0;
        info.initialSelEnd = 0;
        return new DesktopInputConnection(this, session);
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent event) {
        if (session == null) return super.onKeyDown(code, event);
        int keysym = heldKeys.get(code, 0);
        boolean repeat = keysym != 0;
        if (keysym == 0) {
            keysym = keysym(code, event);
            if (keysym == 0) return super.onKeyDown(code, event);
            heldKeys.put(code, keysym);
        }
        if (!isExtraModifierActive(code)) session.key(code, keysym, true, repeat);
        return true;
    }

    @Override
    public boolean onKeyUp(int code, KeyEvent event) {
        int keysym = heldKeys.get(code, 0);
        if (session == null || keysym == 0) return super.onKeyUp(code, event);
        heldKeys.delete(code);
        if (!isExtraModifierActive(code)) session.key(code, keysym, false, false);
        return true;
    }

    @Override
    public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused) releaseInput();
    }

    @Override
    protected void onFocusChanged(boolean focused, int direction, Rect previous) {
        super.onFocusChanged(focused, direction, previous);
        if (!focused) releaseInput();
    }

    private void releaseInput() {
        touchpad.cancel();
        releaseDirectTouch();
        clearExtraModifiers();
        if (session != null) {
            if (appWindow && mouseDeviceId != NO_MOUSE) session.pointer(pointerX, pointerY, 0, 0);
            for (int index = 0; index < heldKeys.size(); index++) {
                session.key(heldKeys.keyAt(index), heldKeys.valueAt(index), false, false);
            }
        }
        heldKeys.clear();
    }

    private static int keysym(int code, KeyEvent event) {
        return switch (code) {
            case KeyEvent.KEYCODE_DEL -> RfbMessages.BACKSPACE;
            case KeyEvent.KEYCODE_TAB -> RfbMessages.TAB;
            case KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> RfbMessages.RETURN;
            case KeyEvent.KEYCODE_ESCAPE -> 0xff1b;
            case KeyEvent.KEYCODE_MOVE_HOME -> 0xff50;
            case KeyEvent.KEYCODE_DPAD_LEFT -> 0xff51;
            case KeyEvent.KEYCODE_DPAD_UP -> 0xff52;
            case KeyEvent.KEYCODE_DPAD_RIGHT -> 0xff53;
            case KeyEvent.KEYCODE_DPAD_DOWN -> 0xff54;
            case KeyEvent.KEYCODE_PAGE_UP -> 0xff55;
            case KeyEvent.KEYCODE_PAGE_DOWN -> 0xff56;
            case KeyEvent.KEYCODE_MOVE_END -> 0xff57;
            case KeyEvent.KEYCODE_FORWARD_DEL -> RfbMessages.DELETE;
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
                yield RfbMessages.characterKeysym(ch);
            }
        };
    }
}
