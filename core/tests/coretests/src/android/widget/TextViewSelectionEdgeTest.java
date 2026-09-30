/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package android.widget;

import static android.widget.espresso.DragHandleUtils.onHandleView;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.longClick;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.ViewMatchers.isDisplayed;
import static androidx.test.espresso.matcher.ViewMatchers.withId;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.app.Instrumentation;
import android.os.SystemClock;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.textclassifier.TextClassifier;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.MediumTest;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.ActivityTestRule;

import com.android.frameworks.coretests.R;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.Collections;

/**
 * Tests dragging selection handles near the edges of a horizontally scrolling TextView, including
 * a TextView that does not start at the left edge of the screen.
 */
@RunWith(AndroidJUnit4.class)
@MediumTest
public class TextViewSelectionEdgeTest {
    private static final String LONG_TEXT = "abcdefghijklmnop";
    private static final String SHORT_TEXT = "abcde";
    private static final String WORDS_TEXT = TextUtils.join(" ", Collections.nCopies(60, "ab"));
    // Editor handles a selection handle within 4 touch slops of the viewport edge as being at
    // the edge. All test geometry is derived from the touch slop as well.
    private static final int EDGE_SLOP_IN_TOUCH_SLOPS = 4;
    private static final int VIEWPORT_IN_TOUCH_SLOPS = 16;
    private static final int MOVE_EVENTS = 10;
    private static final int HOLD_EVENTS = 10;

    @Rule
    public final ActivityTestRule<TextViewActivity> mActivityRule =
            new ActivityTestRule<>(TextViewActivity.class);

    private Instrumentation mInstrumentation;
    private EditText mEditText;
    private int mTouchSlop;

    @Before
    public void setUp() {
        mInstrumentation = InstrumentationRegistry.getInstrumentation();
        mEditText = mActivityRule.getActivity().findViewById(R.id.textview);
        mTouchSlop = ViewConfiguration.get(mEditText.getContext()).getScaledTouchSlop();
    }

    @Test
    public void startHandle_singleLineOverflow_movesInward() throws Throwable {
        checkStartHandleMovesInward(/* offsetView= */ false, LONG_TEXT);
    }

    @Test
    public void startHandle_singleLineOverflow_offsetView_movesInward() throws Throwable {
        checkStartHandleMovesInward(/* offsetView= */ true, LONG_TEXT);
    }

    @Test
    public void startHandle_shortText_offsetView_movesInward() throws Throwable {
        checkStartHandleMovesInward(/* offsetView= */ true, SHORT_TEXT);
    }

    @Test
    public void endHandle_heldNearRightEdge_scrollsText() throws Throwable {
        checkEndHandleScrollsNearRightEdge(/* offsetView= */ false);
    }

    @Test
    public void endHandle_heldNearRightEdge_offsetView_scrollsText() throws Throwable {
        checkEndHandleScrollsNearRightEdge(/* offsetView= */ true);
    }

    private void checkStartHandleMovesInward(boolean offsetView, String text) throws Throwable {
        final int padding = 2 * mTouchSlop;
        // Let LONG_TEXT overflow by half of the left padding, so that the text scrolls while its
        // first character, and so the start handle, stays inside the view.
        final int viewportWidth = setUpEditText(LONG_TEXT, padding) - padding / 2;
        assumeTrue("The screen is too narrow for this test",
                layOutEditText(viewportWidth + 2 * padding, offsetView));
        final int lineRight = setTextAndSelect(text, 0, text.length());

        final SelectionState before = getSelectionState();
        assertEquals(0, before.mStart);
        assertEquals(text.length(), before.mEnd);
        if (lineRight > viewportWidth) {
            assertTrue("The text must scroll but keep its start visible: " + before,
                    before.mScrollX > 0 && before.mScrollX <= padding);
        } else {
            assertEquals(0, before.mScrollX);
        }

        // Drag to the middle of the visible text, outside of both edge zones.
        final float targetX = padding + Math.min(viewportWidth, lineRight) / 2f;
        final SelectionState after =
                dragHandle(/* startHandle= */ true, targetX, /* holdEvents= */ 0)[0];
        assertTrue("Dragging the start handle inward must move it: " + before + " -> " + after,
                after.mStart > 0);
        assertEquals(text.length(), after.mEnd);
    }

    private void checkEndHandleScrollsNearRightEdge(boolean offsetView) throws Throwable {
        final int padding = 2 * mTouchSlop;
        final int viewportWidth = VIEWPORT_IN_TOUCH_SLOPS * mTouchSlop;
        setUpEditText(WORDS_TEXT, padding);
        assumeTrue("The screen is too narrow for this test",
                layOutEditText(viewportWidth + 2 * padding, offsetView));
        // Select up to the end of a word in the middle of the viewport, with more text to the
        // right of the viewport.
        final int[] wordEnd = new int[1];
        mActivityRule.runOnUiThread(() -> wordEnd[0] = WORDS_TEXT.indexOf(' ',
                mEditText.getLayout().getOffsetForHorizontal(0, viewportWidth / 2f)));
        setTextAndSelect(WORDS_TEXT, wordEnd[0] - 5, wordEnd[0]);

        final SelectionState before = getSelectionState();
        assertEquals(wordEnd[0], before.mEnd);
        assertEquals(0, before.mScrollX);

        // Drag into the right edge zone and keep the finger there.
        final float targetX =
                padding + viewportWidth - EDGE_SLOP_IN_TOUCH_SLOPS * mTouchSlop / 2f;
        final SelectionState[] states = dragHandle(/* startHandle= */ false, targetX, HOLD_EVENTS);
        final SelectionState reached = states[0];
        final SelectionState held = states[1];

        // While the handle is held at the edge, Editor extends the selection by one character per
        // move event and the TextView scrolls to follow it.
        final String message = "Holding the end handle near the right edge must scroll the text: "
                + before + " -> " + reached + " -> " + held;
        assertTrue(message, held.mEnd >= reached.mEnd + HOLD_EVENTS / 2);
        assertTrue(message, held.mScrollX > reached.mScrollX);
    }

    /** Shows {@code text} on a single line and returns the right edge of the laid out line. */
    private int setUpEditText(String text, int horizontalPadding) throws Throwable {
        mActivityRule.runOnUiThread(() -> {
            mEditText.setInputType(
                    InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            mEditText.setSingleLine(true);
            mEditText.setTextDirection(View.TEXT_DIRECTION_LTR);
            mEditText.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
            mEditText.setTextClassifier(TextClassifier.NO_OP);
            mEditText.setShowSoftInputOnFocus(false);
            mEditText.setTextSize(TypedValue.COMPLEX_UNIT_PX, 2 * mTouchSlop);
            mEditText.setPadding(horizontalPadding, mTouchSlop, horizontalPadding, mTouchSlop);
            mEditText.setText(text);
        });
        return getLineRight();
    }

    /**
     * Resizes the EditText and, if {@code offsetView}, moves it right by its own width. Returns
     * whether it fits on the screen.
     */
    private boolean layOutEditText(int width, boolean offsetView) throws Throwable {
        final boolean[] fits = new boolean[1];
        mActivityRule.runOnUiThread(() -> {
            final LinearLayout.LayoutParams lp =
                    (LinearLayout.LayoutParams) mEditText.getLayoutParams();
            // Keep the EditText at the left of its parent, also in RTL locales.
            lp.gravity = Gravity.LEFT;
            lp.width = width;
            lp.leftMargin = offsetView ? width : 0;
            // Leave room for the floating toolbar above the text.
            lp.topMargin = 8 * mTouchSlop;
            mEditText.setLayoutParams(lp);
            fits[0] = lp.leftMargin + width <= ((View) mEditText.getParent()).getWidth();
        });
        mInstrumentation.waitForIdleSync();
        return fits[0];
    }

    /**
     * Starts selection mode, selects the given range of {@code text} and returns the right edge
     * of the laid out line.
     */
    private int setTextAndSelect(String text, int start, int end) throws Throwable {
        mActivityRule.runOnUiThread(() -> mEditText.setText(text));
        onView(withId(R.id.textview)).perform(longClick());
        mActivityRule.runOnUiThread(() -> mEditText.setSelection(start, end));
        return getLineRight();
    }

    private int getLineRight() throws Throwable {
        mInstrumentation.waitForIdleSync();
        final int[] lineRight = new int[1];
        mActivityRule.runOnUiThread(() ->
                lineRight[0] = (int) Math.ceil(mEditText.getLayout().getLineRight(0)));
        return lineRight[0];
    }

    /**
     * Drags a selection handle until Editor sees it at {@code targetX}, in the coordinates of the
     * EditText, then keeps the finger there for {@code holdEvents} more move events. Returns the
     * selection states after the drag and after the hold, before the finger is lifted.
     */
    private SelectionState[] dragHandle(boolean startHandle, float targetX, int holdEvents)
            throws Throwable {
        final float[] downPoint = new float[2];
        onHandleView(startHandle
                ? com.android.internal.R.id.selection_start_handle
                : com.android.internal.R.id.selection_end_handle)
                .check(matches(isDisplayed()))
                .check((view, noViewFoundException) -> {
                    // The handle can extend past the edge of the screen, so touch the middle of
                    // the part of it that is over the EditText's parent.
                    final View parent = (View) mEditText.getParent();
                    final int[] location = new int[2];
                    parent.getLocationOnScreen(location);
                    final int parentLeft = location[0];
                    final int parentRight = location[0] + parent.getWidth();
                    view.getLocationOnScreen(location);
                    final int left = Math.max(location[0], parentLeft);
                    final int right = Math.min(location[0] + view.getWidth(), parentRight);
                    downPoint[0] = (left + right) / 2f;
                    downPoint[1] = location[1] + view.getHeight() / 2f;
                });
        final float[] handleX = new float[1];
        mActivityRule.runOnUiThread(() -> {
            final int offset =
                    startHandle ? mEditText.getSelectionStart() : mEditText.getSelectionEnd();
            handleX[0] = mEditText.getLayout().getPrimaryHorizontal(offset)
                    + mEditText.getTotalPaddingLeft() - mEditText.getScrollX();
        });
        // The handle follows the finger's displacement since ACTION_DOWN.
        final float endX = downPoint[0] + targetX - handleX[0];
        final float y = downPoint[1];
        final long downTime = SystemClock.uptimeMillis();
        injectTouch(downTime, MotionEvent.ACTION_DOWN, downPoint[0], y);
        try {
            for (int i = 1; i <= MOVE_EVENTS; i++) {
                injectTouch(downTime, MotionEvent.ACTION_MOVE,
                        downPoint[0] + (endX - downPoint[0]) * i / MOVE_EVENTS, y);
            }
            final SelectionState reached = getSelectionState();
            for (int i = 0; i < holdEvents; i++) {
                injectTouch(downTime, MotionEvent.ACTION_MOVE, endX, y);
            }
            return new SelectionState[] {reached, getSelectionState()};
        } finally {
            injectTouch(downTime, MotionEvent.ACTION_UP, endX, y);
        }
    }

    private void injectTouch(long downTime, int action, float x, float y) {
        final MotionEvent event =
                MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0);
        event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        mInstrumentation.sendPointerSync(event);
        event.recycle();
    }

    private SelectionState getSelectionState() {
        mInstrumentation.waitForIdleSync();
        final SelectionState[] state = new SelectionState[1];
        mInstrumentation.runOnMainSync(() -> state[0] = new SelectionState(
                mEditText.getSelectionStart(), mEditText.getSelectionEnd(),
                mEditText.getScrollX()));
        return state[0];
    }

    private static final class SelectionState {
        final int mStart;
        final int mEnd;
        final int mScrollX;

        SelectionState(int start, int end, int scrollX) {
            mStart = start;
            mEnd = end;
            mScrollX = scrollX;
        }

        @Override
        public String toString() {
            return "[selection " + mStart + "-" + mEnd + ", scrollX " + mScrollX + "]";
        }
    }
}
