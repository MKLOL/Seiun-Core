// SPDX-License-Identifier: GPL-2.0-or-later
package moe.sui.study;

import android.Manifest;
import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import moe.sui.anki.GameStudyQueue;
import moe.sui.anki.StudyNote;

import java.io.IOException;
import java.lang.ref.WeakReference;

/** Game apps keep a local login identifier and encrypt the actual credential separately. */
public final class GameCardDelivery {
    private GameCardDelivery() {}
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile Application app;
    private static GameCardDestination.Login login;
    private static GameCardDestination.Token token;
    private static WeakReference<GameCardDestination> panel = new WeakReference<>(null);
    private static boolean busy, retryRequested, manualRequested, foreground;
    private static final Runnable retry = () -> run(false);

    /** Install once from the application or the first reader window. */
    public static void install(Context context, GameCardDestination.Login owner, GameCardDestination.Token source) {
        if (app != null) return;
        login = owner;
        token = source;
        app = (Application)context.getApplicationContext();
        foreground = true;
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityResumed(Activity activity) { foreground = true; wake(); }
            @Override public void onActivityPaused(Activity activity) { foreground = false; }
            @Override public void onActivityStarted(Activity activity) {}
            @Override public void onActivityStopped(Activity activity) {}
            @Override public void onActivityCreated(Activity activity, Bundle state) {}
            @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
            @Override public void onActivityDestroyed(Activity activity) {}
        });
        listenForReconnect();
        wake();
    }

    // Some hosts omit this optional permission. The timer and lifecycle paths remain available.
    @android.annotation.SuppressLint("MissingPermission")
    private static void listenForReconnect() {
        if (Build.VERSION.SDK_INT >= 24 && app.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE)
                == PackageManager.PERMISSION_GRANTED) {
            try {
                ConnectivityManager manager = (ConnectivityManager)app.getSystemService(Context.CONNECTIVITY_SERVICE);
                manager.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
                    @Override public void onAvailable(Network network) { wake(); }
                });
            } catch (RuntimeException unavailable) { /* Foreground retry still applies. */ }
        }
    }

    public static void wake() {
        MAIN.post(() -> {
            MAIN.removeCallbacks(retry);
            MAIN.postDelayed(retry, 1000);
        });
    }

    static void show(GameCardDestination view) {
        panel = new WeakReference<>(view);
        if (app != null) wake();
    }

    static void retryNow() { run(true); }

    private static SharedPreferences bindings(Context context) {
        return context.getSharedPreferences("game_card_libraries", Context.MODE_PRIVATE);
    }

    /** Preserve the original owner even if a custom alias later moves to another library. */
    private static GameStudyQueue queue(Context context, String credential, GameCardDestination.Token source)
            throws Exception {
        if (credential.isEmpty()) throw new IOException("Reconnect Book Sync.");
        SharedPreferences prefs = bindings(context);
        String library = prefs.getString(credential, null);
        if (library == null) {
            // PPSSPP also has a verified binding for logins predating the queue.
            library = context.getSharedPreferences("reader-stats-bindings", Context.MODE_PRIVATE)
                    .getString(credential, null);
            if (library == null) library = StudyNote.library(source.read(context));
            if (login != null && !credential.equals(login.credential(context))) throw new IOException("Account changed.");
            if (!prefs.edit().putString(credential, library).commit()) throw new IOException("Cannot save library.");
        }
        return new GameStudyQueue(context.getNoBackupFilesDir(), library);
    }

    private static String verify(Context context, String credential, GameCardDestination.Token source) throws Exception {
        String bearer = source.read(context);
        String owner = bindings(context).getString(credential, null);
        if (owner == null || !owner.equals(StudyNote.library(bearer)) ||
                (login != null && !credential.equals(login.credential(context))))
            throw new IOException("Book Sync changed. Reconnect to the original library.");
        return bearer;
    }

    static boolean defaultBookSync(Context context, String credential, GameCardDestination.Token source)
            throws Exception {
        return queue(context, credential, source).defaultBookSync(() -> verify(context, credential, source));
    }

    /** Worker only. Disk errors before persistence must fail the tap, never show a queued receipt. */
    public static GameStudyQueue.Result add(Context context, String credential, StudyNote card) throws IOException {
        try {
            if (app == null || !credential.equals(login.credential(context))) throw new IOException("Account changed.");
            GameStudyQueue outbox = queue(context, credential, token);
            if (!credential.equals(login.credential(context))) throw new IOException("Account changed.");
            GameStudyQueue.Result result = outbox.add(card, () -> verify(context, credential, token));
            if (result == GameStudyQueue.Result.QUEUED) wake();
            return result;
        } catch (Exception failed) {
            throw new IOException("Could not save this card locally. Check storage and reconnect Book Sync.", failed);
        }
    }

    // The timer only runs with a backlog or an unverified first login. Foreground and connectivity
    // callbacks also kick delivery on devices that suspend the app between attempts.
    private static void run(boolean manual) {
        if (app == null) return;
        if (busy) { retryRequested = true; manualRequested |= manual; return; }
        String account = login.credential(app);
        if (account.isEmpty()) return;
        busy = true;
        new Thread(() -> {
            GameStudyQueue.Status status = null;
            boolean again = false;
            try {
                GameStudyQueue outbox = queue(app, account, token);
                status = outbox.status();
                if (status.pending > 0 || (manual && status.conflicts > 0))
                    status = outbox.flush(() -> verify(app, account, token), manual);
                again = status.pending > 0;
                if (GameCardDestination.automatic(app, account) && outbox.cachedDefault() == null)
                    outbox.defaultBookSync(() -> verify(app, account, token));
            } catch (Exception unavailable) { again = true; }
            GameStudyQueue.Status result = status;
            boolean retryLater = again;
            MAIN.post(() -> {
                busy = false;
                GameCardDestination view = panel.get();
                if (view != null) view.status(account, result);
                if (retryRequested) {
                    boolean requested = manualRequested;
                    retryRequested = manualRequested = false;
                    run(requested);
                }
                else if (!account.equals(login.credential(app))) wake();
                else if (retryLater && foreground) {
                    MAIN.removeCallbacks(retry);
                    MAIN.postDelayed(retry, 60000);
                }
            });
        }, "StudyCardDelivery").start();
    }
}
