// SPDX-License-Identifier: GPL-2.0-or-later
package moe.sui.study;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;

import moe.sui.anki.GameStudyQueue;

/** Local, per-login card destination shared by the two Android game readers. */
@android.annotation.SuppressLint("ViewConstructor") // Programmatic only. The reader supplies the login provider.
public final class GameCardDestination extends RadioGroup {
    /** Non-secret login identifier (the reader hashes its encrypted file), never the token. */
    public interface Login { String credential(Context app); }
    public interface Token { String read(Context app); }
    public interface Result { void resolved(boolean bookSync, String error); }

    private static final String[] MODES = {"auto", "anki", "bookSync"};
    private static final String[] LABELS = {"Automatic (account default)", "AnkiDroid", "Book Sync"};
    private final Login login;
    private final RadioButton[] options = new RadioButton[MODES.length];
    private final TextView title, queueStatus;
    private String account;

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("reader_card_destination", Context.MODE_PRIVATE);
    }

    static boolean automatic(Context context, String credential) {
        return MODES[0].equals(prefs(context).getString(credential, MODES[0]));
    }

    public GameCardDestination(Context context, Login login, int textColor, boolean saveImmediately) {
        super(context);
        this.login = login;
        setOrientation(VERTICAL);
        title = new TextView(context);
        title.setTextColor(textColor);
        title.setTextSize(16);
        title.setPadding(0, Math.round(12 * getResources().getDisplayMetrics().density), 0, 0);
        addView(title);
        for (int i = 0; i < options.length; ++i) {
            RadioButton option = new RadioButton(context);
            option.setId(View.generateViewId());
            option.setText(LABELS[i]);
            option.setTextColor(textColor);
            option.setMinHeight(Math.round(44 * getResources().getDisplayMetrics().density));
            options[i] = option;
            addView(option);
        }
        queueStatus = new TextView(context);
        queueStatus.setTextColor(textColor);
        queueStatus.setTextSize(15);
        queueStatus.setGravity(android.view.Gravity.CENTER_VERTICAL);
        queueStatus.setMinHeight(Math.round(48 * getResources().getDisplayMetrics().density));
        queueStatus.setOnClickListener(view -> GameCardDelivery.retryNow());
        addView(queueStatus);
        refresh();
        if (saveImmediately) setOnCheckedChangeListener((group, id) -> save());
    }

    private void refresh() {
        String current = login.credential(getContext());
        if (current.equals(account)) return;
        account = current;
        queueStatus.setVisibility(GONE);
        title.setText(current.isEmpty() ? "Cards go to AnkiDroid. Connect Book Sync for more options."
                : "Save cards to");
        String choice = prefs(getContext()).getString(account, MODES[0]);
        int selected = 0;
        for (int i = 0; i < options.length; ++i) {
            options[i].setVisibility(account.isEmpty() ? GONE : VISIBLE);
            if (MODES[i].equals(choice)) selected = i;
        }
        check(options[selected].getId());
    }

    void status(String owner, GameStudyQueue.Status status) {
        if (!owner.equals(account)) return;
        if (status == null || status.empty()) {
            queueStatus.setVisibility(GONE);
            return;
        }
        String message = "On this device · " + status.pending + " queued";
        if (status.conflicts > 0) message += " · " + status.conflicts + " duplicate";
        if (status.failed > 0) message += " · " + status.failed + " failed";
        if (status.pending + status.conflicts > 0) message += "  ·  Retry";
        queueStatus.setText(message);
        queueStatus.setVisibility(VISIBLE);
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        GameCardDelivery.show(this);
    }

    @Override protected void onVisibilityChanged(View changed, int visibility) {
        super.onVisibilityChanged(changed, visibility);
        // Construction can dispatch visibility changes before all the choices exist.
        if (account != null && visibility == VISIBLE) { refresh(); GameCardDelivery.show(this); }
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (account != null && focused) refresh();
    }

    public void save() {
        if (!account.equals(login.credential(getContext()))) { refresh(); return; }
        if (account.isEmpty()) return;
        for (int i = 0; i < options.length; ++i) {
            if (options[i].isChecked()) prefs(getContext()).edit().putString(account, MODES[i]).apply();
        }
    }

    /** Called after pinning the requested frame. Never block the UI on token decryption or HTTP. */
    public static void resolve(Context context, String account, Login login, Token token, Result result) {
        Context app = context.getApplicationContext();
        if (!account.equals(login.credential(app))) {
            result.resolved(false, "Book Sync changed. Reopen this line and retry.");
            return;
        }
        String mode = prefs(app).getString(account, MODES[0]);
        if (account.isEmpty() || MODES[1].equals(mode) || MODES[2].equals(mode)) {
            result.resolved(!account.isEmpty() && MODES[2].equals(mode), null);
            return;
        }
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            try {
                boolean bookSync = GameCardDelivery.defaultBookSync(app, account, token);
                main.post(() -> {
                    if (!account.equals(login.credential(app)) || !mode.equals(prefs(app).getString(account, MODES[0]))) {
                        result.resolved(false, "Card destination changed. Reopen this line and retry.");
                    } else {
                        result.resolved(bookSync, null);
                    }
                });
            } catch (Exception failed) {
                main.post(() -> result.resolved(false, "Could not verify Book Sync. Retry or select a card destination in settings."));
            }
        }, "StudyDestination").start();
    }
}
