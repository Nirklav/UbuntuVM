package dev.ubuntuvm.app;

import android.text.Editable;
import android.text.Selection;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.InputMethodManager;

final class DesktopInputConnection extends BaseInputConnection {
    private final DesktopView view;
    private final RfbSession session;
    private int batchDepth;
    private boolean closed;

    DesktopInputConnection(DesktopView view, RfbSession session) {
        super(view, true);
        this.view = view;
        this.session = session;
    }

    @Override
    public boolean beginBatchEdit() {
        if (closed || !view.isShowing(session)) return false;
        batchDepth++;
        return true;
    }

    @Override
    public boolean endBatchEdit() {
        if (batchDepth == 0) return false;
        if (--batchDepth > 0) return true;
        Editable text = getEditable();
        InputMethodManager ime = view.getContext().getSystemService(InputMethodManager.class);
        ime.updateSelection(view, Selection.getSelectionStart(text), Selection.getSelectionEnd(text),
                getComposingSpanStart(text), getComposingSpanEnd(text));
        return false;
    }

    @Override
    public boolean commitText(CharSequence text, int newCursorPosition) {
        if (!beginBatchEdit()) return false;
        try {
            super.commitText(text, newCursorPosition);
            return sendPendingText();
        } finally {
            endBatchEdit();
        }
    }

    @Override
    public boolean finishComposingText() {
        if (!beginBatchEdit()) return false;
        try {
            super.finishComposingText();
            return sendPendingText();
        } finally {
            endBatchEdit();
        }
    }

    private boolean sendPendingText() {
        Editable text = getEditable();
        if (text.length() == 0) return true;
        boolean accepted = session.typeText(text);
        text.clear();
        Selection.setSelection(text, 0);
        return accepted;
    }

    @Override
    public boolean deleteSurroundingText(int beforeLength, int afterLength) {
        if (closed || !view.isShowing(session) || beforeLength < 0 || afterLength < 0) return false;
        if (beforeLength == 0 && afterLength == 0) return true;
        return finishComposingText() && session.deleteText(beforeLength, afterLength);
    }

    @Override
    public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
        return deleteSurroundingText(beforeLength, afterLength);
    }

    @Override
    public boolean performEditorAction(int actionCode) {
        return finishComposingText() && session.typeText("\n");
    }

    @Override
    public void closeConnection() {
        super.closeConnection();
        closed = true;
    }
}
