package dev.ubuntuvm.app;

import android.view.MotionEvent;
import android.view.ViewConfiguration;

final class TouchpadGesture {
    private static final int LEFT = 1;
    private static final int RIGHT = 4;
    private static final int WHEEL_UP = 8;
    private static final int WHEEL_DOWN = 16;

    interface Pointer {
        void send(float dx, float dy, int buttons, int wheel);
    }

    private enum Phase { IDLE, MOVE, SCROLL, FINISH_TWO_FINGER_TAP }

    private final float touchSlop;
    private final float doubleTapSlop;
    private final float scrollStep;
    private final Pointer pointer;
    private Phase phase = Phase.IDLE;
    private int firstPointerId;
    private boolean tap;
    private boolean dragOnMove;
    private boolean dragging;
    private float startX, startY, secondX, secondY;
    private float previousX, previousY, scroll;
    private float lastTapX, lastTapY;
    private long lastTapTime = -1;

    TouchpadGesture(ViewConfiguration config, float density, Pointer pointer) {
        touchSlop = config.getScaledTouchSlop();
        doubleTapSlop = config.getScaledDoubleTapSlop();
        scrollStep = 24 * density;
        this.pointer = pointer;
    }

    boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> begin(event);
            case MotionEvent.ACTION_POINTER_DOWN -> {
                if (phase == Phase.MOVE && !dragging && event.getPointerCount() == 2) {
                    int first = firstPointerIndex(event);
                    int second = 1 - first;
                    tap &= near(event.getX(first), event.getY(first), startX, startY, touchSlop);
                    phase = Phase.SCROLL;
                    startX = event.getX(first);
                    startY = event.getY(first);
                    secondX = event.getX(second);
                    secondY = event.getY(second);
                    previousY = (startY + secondY) / 2;
                    scroll = 0;
                } else {
                    cancel();
                }
            }
            case MotionEvent.ACTION_MOVE -> update(event);
            case MotionEvent.ACTION_POINTER_UP -> {
                if (phase == Phase.SCROLL) {
                    checkTwoFingerTap(event);
                    if (event.getActionIndex() == firstPointerIndex(event)) {
                        startX = secondX;
                        startY = secondY;
                    }
                    phase = Phase.FINISH_TWO_FINGER_TAP;
                }
            }
            case MotionEvent.ACTION_UP -> {
                return finish(event);
            }
            case MotionEvent.ACTION_CANCEL -> cancel();
        }
        return false;
    }

    private void begin(MotionEvent event) {
        firstPointerId = event.getPointerId(0);
        startX = previousX = event.getX();
        startY = previousY = event.getY();
        long interval = event.getEventTime() - lastTapTime;
        dragOnMove = lastTapTime >= 0 && interval >= 0 && interval <= ViewConfiguration.getDoubleTapTimeout()
                && near(startX, startY, lastTapX, lastTapY, doubleTapSlop);
        lastTapTime = -1;
        phase = Phase.MOVE;
        tap = true;
    }

    private void update(MotionEvent event) {
        float x = event.getX();
        float y = event.getY();
        switch (phase) {
            case MOVE -> {
                if (tap && near(x, y, startX, startY, touchSlop)) return;
                tap = false;
                if (dragOnMove && !dragging) {
                    dragging = true;
                    pointer.send(0, 0, LEFT, 0);
                }
                pointer.send(x - previousX, y - previousY, dragging ? LEFT : 0, 0);
                previousX = x;
                previousY = y;
            }
            case SCROLL -> {
                checkTwoFingerTap(event);
                float centerY = (y + event.getY(1)) / 2;
                scroll += centerY - previousY;
                previousY = centerY;
                int steps = (int) (scroll / scrollStep);
                if (steps == 0) return;
                scroll -= steps * scrollStep;
                tap = false;
                for (int i = 0; i < Math.abs(steps); i++) {
                    pointer.send(0, 0, 0, steps > 0 ? WHEEL_UP : WHEEL_DOWN);
                }
            }
            case FINISH_TWO_FINGER_TAP -> tap &= near(x, y, startX, startY, touchSlop);
            case IDLE -> { }
        }
    }

    private void checkTwoFingerTap(MotionEvent event) {
        int first = firstPointerIndex(event);
        int second = 1 - first;
        tap &= near(event.getX(first), event.getY(first), startX, startY, touchSlop)
                && near(event.getX(second), event.getY(second), secondX, secondY, touchSlop);
    }

    private int firstPointerIndex(MotionEvent event) {
        return event.getPointerId(0) == firstPointerId ? 0 : 1;
    }

    private boolean finish(MotionEvent event) {
        Phase completed = phase;
        boolean tapped = tap && (completed == Phase.MOVE || completed == Phase.FINISH_TWO_FINGER_TAP)
                && near(event.getX(), event.getY(), startX, startY, touchSlop)
                && event.getEventTime() - event.getDownTime() < ViewConfiguration.getLongPressTimeout();
        cancel();
        if (!tapped) return false;
        int button = completed == Phase.MOVE ? LEFT : RIGHT;
        pointer.send(0, 0, button, 0);
        pointer.send(0, 0, 0, 0);
        if (button == LEFT) {
            lastTapTime = event.getEventTime();
            lastTapX = event.getX();
            lastTapY = event.getY();
        }
        return true;
    }

    void cancel() {
        if (dragging) pointer.send(0, 0, 0, 0);
        dragging = false;
        dragOnMove = false;
        phase = Phase.IDLE;
        lastTapTime = -1;
    }

    private static boolean near(float x, float y, float originX, float originY, float radius) {
        float dx = x - originX;
        float dy = y - originY;
        return dx * dx + dy * dy <= radius * radius;
    }
}
