package dev.tramp.localauthtest;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import dev.tramp.server.ITrampService;
import dev.tramp.server.ITrampServiceCallback;

/** Manual consent fixture: no hello, discovery, handles, ports or MIDI operations. */
public final class ConsentActivity extends Activity {
    private volatile ITrampService service;
    private TextView status;
    private boolean offered;
    private volatile int connectionId = -1;
    private volatile boolean busy;
    private final ServiceConnection binding = new ServiceConnection() {
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ITrampService.Stub.asInterface(binder);
            attempt();
        }
        public void onServiceDisconnected(ComponentName name) {
            service = null;
            status.setText("Service disconnected");
        }
    };
    public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(40, 120, 40, 120);
        status = new TextView(this);
        status.setText("Connecting to TRAMP");
        root.addView(status);
        Button retry = new Button(this);
        retry.setText("Connect again"); retry.setOnClickListener(v -> attempt());
        root.addView(retry);
        Button review = new Button(this);
        review.setText("Review access"); review.setOnClickListener(v -> review());
        root.addView(review);
        setContentView(root);
        bindService(new Intent().setComponent(new ComponentName("dev.tramp.server", "dev.tramp.service.TrampService")), binding, BIND_AUTO_CREATE);
    }
    public void onResume() { super.onResume(); if (service != null) attempt(); }
    private void review() {
        startActivity(new Intent("dev.tramp.action.REVIEW_LOCAL_ACCESS")
            .setComponent(new ComponentName("dev.tramp.server", "dev.tramp.server.ui.MainActivity"))
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
    }
    private void attempt() {
        if (service == null || busy) return;
        busy = true;
        new Thread(() -> {
            try {
                if (connectionId >= 0) service.close(connectionId);
                connectionId = service.open(new ITrampServiceCallback.Stub() {
                    public void onRecord(byte[] record) { }
                });
                runOnUiThread(() -> status.setText("Authorized: Binder connection opened; no MIDI acquired"));
            } catch (Exception failure) {
                connectionId = -1;
                runOnUiThread(() -> {
                    status.setText("Not authorized: " + failure.getMessage());
                    if (!offered && failure instanceof SecurityException) { offered = true; review(); }
                });
            } finally { busy = false; }
        }, "local-consent-fixture").start();
    }
    public void onDestroy() {
        new Thread(() -> { try { if (service != null && connectionId >= 0) service.close(connectionId); } catch (Exception ignored) {} }).start();
        try { unbindService(binding); } catch (Exception ignored) {}
        super.onDestroy();
    }
}
