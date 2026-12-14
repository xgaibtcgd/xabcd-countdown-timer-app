package com.morningmission.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The grown-ups PIN pad: big number keys that open as soon as the last digit is right.
 *
 * <p>Replaces the text-field dialog with its separate Continue tap. Nothing about the PIN
 * itself changes: it is still checked by {@link PinSecurity#verify}, so an existing PIN
 * keeps working. The check runs off the main thread, because PBKDF2 at 120,000
 * iterations takes a noticeable moment on a phone and the keys must not freeze.
 *
 * <p>Which length to check at: {@link PinSecurity#pinLength} once known, otherwise every
 * allowed length (4, 5 and 6) as the digits arrive, which is only ever the case for a PIN
 * set before this build, and only until it is first entered.
 *
 * <p>Five wrong PINs in a row pause the pad for thirty seconds, so a child tapping at
 * random cannot simply keep going. The count lives for the app's lifetime only.
 */
final class PinPad {

    interface Listener {
        void onUnlocked();
    }

    private static final int MAX_FAILS = 5;
    private static final long PAUSE_MS = 30_000L;

    /** Wrong PINs in a row, across pads. Reset by a right one. */
    private static int fails;
    /** {@link SystemClock#elapsedRealtime} until which the pad will not take digits. */
    private static long pausedUntil;

    private final Activity activity;
    private final SharedPreferences prefs;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final StringBuilder entry = new StringBuilder();

    private AlertDialog dialog;
    private TextView dots;
    private TextView note;
    private String message;
    /** Length of the entry currently being checked, or 0. */
    private int checking;
    /** Lengths of the current entry already checked and found wrong. */
    private int checkedMask;
    private boolean done;

    private PinPad(Activity activity, SharedPreferences prefs, Listener listener) {
        this.activity = activity;
        this.prefs = prefs;
        this.listener = listener;
    }

    static void show(Activity activity, SharedPreferences prefs, String title, String message,
                     Listener listener) {
        new PinPad(activity, prefs, listener).open(title, message);
    }

    private void open(String title, String message) {
        this.message = message;
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = dp(16);
        box.setPadding(pad, pad / 2, pad, pad / 2);

        note = new TextView(activity);
        note.setTextSize(16);
        note.setGravity(Gravity.CENTER);
        note.setTextColor(Color.rgb(38, 54, 94));
        box.addView(note);

        dots = new TextView(activity);
        dots.setTextSize(30);
        dots.setGravity(Gravity.CENTER);
        dots.setLetterSpacing(0.25f);
        dots.setTextColor(Color.rgb(38, 54, 94));
        dots.setPadding(0, dp(8), 0, dp(12));
        box.addView(dots);

        String[] keys = {"1", "2", "3", "4", "5", "6", "7", "8", "9", "", "0", "⌫"};
        for (int row = 0; row < 4; row++) {
            LinearLayout line = new LinearLayout(activity);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setGravity(Gravity.CENTER);
            for (int col = 0; col < 3; col++) {
                line.addView(key(keys[row * 3 + col]));
            }
            box.addView(line);
        }

        dialog = new AlertDialog.Builder(activity)
                .setTitle(title)
                .setView(box)
                .setNegativeButton("Cancel", null)
                .create();
        dialog.setOnDismissListener(d -> {
            done = true;
            main.removeCallbacksAndMessages(null);
        });
        refresh();
        dialog.show();
        if (pausedNow()) tickPause();
    }

    private android.view.View key(String label) {
        int size = dp(76);
        int gap = dp(6);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
        lp.setMargins(gap, gap, gap, gap);
        if (label.isEmpty()) {
            android.view.View spacer = new android.view.View(activity);
            spacer.setLayoutParams(lp);
            return spacer;
        }
        Button button = new Button(activity);
        button.setLayoutParams(lp);
        button.setText(label);
        button.setTextSize(28);
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setTextColor(Color.rgb(38, 54, 94));
        button.setAllCaps(false);
        button.setPadding(0, 0, 0, 0);
        GradientDrawable round = new GradientDrawable();
        round.setShape(GradientDrawable.OVAL);
        round.setColor(Color.rgb(232, 239, 248));
        button.setBackground(round);
        boolean back = "⌫".equals(label);
        button.setContentDescription(back ? "Delete" : label);
        button.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            if (back) delete();
            else digit(label.charAt(0));
        });
        return button;
    }

    // ------------------------------------------------------------------ input

    private void digit(char d) {
        if (done || pausedNow()) return;
        if (entry.length() >= maxLength()) return;
        if (entry.length() == 0) {
            // A fresh try clears the last one's "not right".
            note.setTextColor(Color.rgb(38, 54, 94));
            note.setText(message);
        }
        entry.append(d);
        refresh();
        maybeCheck();
    }

    private void delete() {
        if (done || pausedNow() || entry.length() == 0) return;
        // Changing the entry while a check runs makes that check's answer stale; it is
        // dropped when it lands, because it no longer matches the entry.
        entry.setLength(entry.length() - 1);
        checkedMask &= (1 << (entry.length() + 1)) - 1;
        refresh();
    }

    private int maxLength() {
        int known = PinSecurity.pinLength(prefs);
        return known > 0 ? known : 6;
    }

    private boolean isCheckLength(int length) {
        int known = PinSecurity.pinLength(prefs);
        return known > 0 ? length == known : length >= 4 && length <= 6;
    }

    /** Starts a check if the entry is at a length worth checking and none is running. */
    private void maybeCheck() {
        if (done || checking != 0) return;
        int length = entry.length();
        if (!isCheckLength(length) || (checkedMask & (1 << length)) != 0) return;
        final String attempt = entry.toString();
        checking = length;
        new Thread(() -> {
            boolean ok = PinSecurity.verify(prefs, attempt);
            main.post(() -> onChecked(attempt, ok));
        }, "pin-check").start();
    }

    private void onChecked(String attempt, boolean ok) {
        checking = 0;
        if (done) return;
        if (ok && entry.toString().startsWith(attempt)) {
            // Right, even if a digit or two more was typed while it was being checked.
            done = true;
            fails = 0;
            PinSecurity.rememberLength(prefs, attempt.length());
            dialog.dismiss();
            listener.onUnlocked();
            return;
        }
        if (!entry.toString().equals(attempt)) {
            // The entry moved on while this ran. Remember the answer only if the
            // attempt is still the start of what is there now.
            if (!ok && entry.toString().startsWith(attempt)) {
                checkedMask |= 1 << attempt.length();
            }
            maybeCheck();
            return;
        }
        checkedMask |= 1 << attempt.length();
        if (attempt.length() < maxLength()) return;   // a longer PIN may still be coming
        wrong();
    }

    private void wrong() {
        fails++;
        entry.setLength(0);
        checkedMask = 0;
        if (dots != null) dots.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        if (fails >= MAX_FAILS) {
            fails = 0;
            pausedUntil = SystemClock.elapsedRealtime() + PAUSE_MS;
            tickPause();
        } else {
            note.setText("That PIN is not right. Try again.");
            note.setTextColor(Color.rgb(196, 52, 52));
            refresh();
        }
    }

    // ------------------------------------------------------------------ pause

    private static boolean pausedNow() {
        return SystemClock.elapsedRealtime() < pausedUntil;
    }

    private void tickPause() {
        if (done) return;
        long left = pausedUntil - SystemClock.elapsedRealtime();
        if (left <= 0) {
            note.setTextColor(Color.rgb(38, 54, 94));
            note.setText(message);
            refresh();
            return;
        }
        note.setTextColor(Color.rgb(196, 52, 52));
        note.setText("Too many tries. Wait " + ((left + 999) / 1000) + " seconds.");
        refresh();
        main.postDelayed(this::tickPause, 250L);
    }

    // ------------------------------------------------------------------ drawing

    private void refresh() {
        if (note.getText().length() == 0) note.setText(message);
        int known = PinSecurity.pinLength(prefs);
        int shown = known > 0 ? known : Math.max(4, entry.length());
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < shown; i++) {
            if (i > 0) text.append(' ');
            text.append(i < entry.length() ? '●' : '○');
        }
        dots.setText(text);
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
