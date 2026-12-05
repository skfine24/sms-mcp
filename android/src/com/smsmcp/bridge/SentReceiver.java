package com.smsmcp.bridge;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;

/** Records SMS/MMS send results so the MCP can poll for the real outcome. */
public class SentReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context ctx, Intent intent) {
        String token = intent.getStringExtra("token");
        if (token == null || token.isEmpty()) {
            return;
        }

        JSONObject event = new JSONObject();
        try {
            int code = getResultCode();
            event.put("code", code);
            event.put("ok", code == Activity.RESULT_OK);
            event.put("kind", String.valueOf(intent.getStringExtra("kind")));
            event.put("part", intent.getIntExtra("part", -1));
            event.put("time", System.currentTimeMillis());
        } catch (Exception ignored) {
        }

        File file = new File(BridgeProvider.resultDir(ctx), token + ".json");
        JSONArray events = new JSONArray();
        try {
            if (file.exists()) {
                events = new JSONArray(new String(BridgeCore.readAll(file), StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
        events.put(event);
        try {
            BridgeCore.writeAll(file, events.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }
}
