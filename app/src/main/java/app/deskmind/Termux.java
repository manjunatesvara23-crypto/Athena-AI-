package app.deskmind;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.*;
import android.content.pm.PackageManager;
import android.os.*;
import java.util.*;

/** Runs commands in Termux. Nothing is sent until the user approves it in a native dialog. */
class Termux {
    static final String PERMISSION = "com.termux.permission.RUN_COMMAND";
    static final int REQUEST = 6;
    private static final String HOME = "/data/data/com.termux/files/home";
    private static final String BASH = "/data/data/com.termux/files/usr/bin/bash";

    private final Activity activity;
    private final Emitter out;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Map<String, AlertDialog> dialogs = new HashMap<>();
    private final Set<String> waiting = new HashSet<>();
    private final String action;
    private int requestCode = (int) (System.currentTimeMillis() & 0xffffff);

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            String id = intent.getStringExtra("id");
            if (id == null || !waiting.remove(id)) return;
            Bundle r = intent.getBundleExtra("result");
            if (r == null) { out.emit(id, "error", "Termux returned no result."); return; }
            StringBuilder text = new StringBuilder("Exit code: " + r.getInt("exitCode", -1) + "\n");
            for (String key : new String[]{"stdout", "stderr", "errmsg"}) {
                String value = r.getString(key, "");
                if (!value.isEmpty()) text.append(key).append(":\n").append(value).append('\n');
            }
            out.emit(id, "data", text.toString());
            out.emit(id, "end", "");
        }
    };

    Termux(Activity activity, Emitter out) {
        this.activity = activity;
        this.out = out;
        action = activity.getPackageName() + ".TERMUX_RESULT";
        IntentFilter filter = new IntentFilter(action);
        if (Build.VERSION.SDK_INT >= 33) activity.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else activity.registerReceiver(receiver, filter);
    }

    private boolean installed() {
        try { activity.getPackageManager().getPackageInfo("com.termux", 0); return true; }
        catch (PackageManager.NameNotFoundException e) { return false; }
    }

    private boolean allowed() { return activity.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED; }

    /** Returns a message describing what is still needed. */
    String setup() {
        if (!installed()) return "Termux is not installed.";
        if (allowed()) return "";
        activity.requestPermissions(new String[]{PERMISSION}, REQUEST);
        return "Allow Athena AI to run commands in Termux. If no prompt appears, grant it in Android app settings.";
    }

    void request(String id, String kind, String target, String content) {
        String problem = setup();
        if (!problem.isEmpty()) { out.emit(id, "error", problem); return; }
        String script, title;
        if (kind.equals("write")) { script = "mkdir -p -- \"$(dirname -- \"$1\")\" && cat > \"$1\""; title = "Write this file?"; }
        else if (kind.equals("read")) { script = "head -c 20000 -- \"$1\""; title = "Let the AI read this file?"; }
        else if (kind.equals("run")) { script = "timeout 120 bash -c \"$1\""; title = "Run this command in Termux?"; }
        else { out.emit(id, "error", "Unknown action"); return; }
        String shown = kind.equals("write") ? target + "\n\n" + content : target;
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(title)
                .setMessage("Folder: ~/athena\n\n" + shown)
                .setPositiveButton("Allow", (d, w) -> send(id, script, target, kind.equals("write") ? content : ""))
                .setNegativeButton("Deny", (d, w) -> out.emit(id, "error", "The user declined this action."))
                .setOnCancelListener(d -> out.emit(id, "error", "The user declined this action."))
                .setOnDismissListener(d -> dialogs.remove(id))
                .create();
        dialogs.put(id, dialog);
        dialog.show();
    }

    private void send(String id, String script, String target, String stdin) {
        Intent result = new Intent(action).setPackage(activity.getPackageName()).putExtra("id", id);
        int flags = PendingIntent.FLAG_ONE_SHOT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
        Intent run = new Intent("com.termux.RUN_COMMAND")
                .setClassName("com.termux", "com.termux.app.RunCommandService")
                .putExtra("com.termux.RUN_COMMAND_PATH", BASH)
                .putExtra("com.termux.RUN_COMMAND_ARGUMENTS",
                        new String[]{"-c", "mkdir -p \"$HOME/athena\" && cd \"$HOME/athena\" && " + script, "athena", target})
                .putExtra("com.termux.RUN_COMMAND_STDIN", stdin)
                .putExtra("com.termux.RUN_COMMAND_WORKDIR", HOME)
                .putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
                .putExtra("com.termux.RUN_COMMAND_PENDING_INTENT",
                        PendingIntent.getBroadcast(activity, requestCode++, result, flags));
        try {
            waiting.add(id);
            activity.startForegroundService(run);
            handler.postDelayed(() -> {
                if (waiting.remove(id)) out.emit(id, "error",
                        "No reply from Termux. Check that allow-external-apps is true and Termux can run in the background.");
            }, 140000);
        } catch (Exception e) {
            waiting.remove(id);
            out.emit(id, "error", "Could not reach Termux: " + e.getMessage());
        }
    }

    void cancel(String id) {
        waiting.remove(id);
        AlertDialog d = dialogs.remove(id);
        if (d != null) d.dismiss();
    }

    void close() {
        for (AlertDialog d : new ArrayList<>(dialogs.values())) d.dismiss();
        activity.unregisterReceiver(receiver);
    }
}
