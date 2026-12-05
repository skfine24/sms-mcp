package com.smsmcp.bridge;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * ADB-facing bridge. Only the adb shell user (uid 2000) and root may call it.
 * Requests arrive base64-encoded in the "req" extra, results are written to a
 * JSON file under the app's external files directory so that adb can pull them.
 */
public class BridgeProvider extends ContentProvider {
    public static final String AUTHORITY = "com.smsmcp.bridge";
    public static final String ACTION_SENT = "com.smsmcp.bridge.SENT";
    private static final String TAG = "SmsBridge";

    @Override
    public boolean onCreate() {
        return true;
    }

    public static File rootDir(Context ctx) {
        File f = ctx.getExternalFilesDir(null);
        if (f == null) {
            f = ctx.getFilesDir();
        }
        return f;
    }

    public static File inDir(Context ctx) {
        return ensure(new File(rootDir(ctx), "in"));
    }

    public static File outDir(Context ctx) {
        return ensure(new File(rootDir(ctx), "out"));
    }

    public static File pduDir(Context ctx) {
        return ensure(new File(rootDir(ctx), "pdu"));
    }

    public static File resultDir(Context ctx) {
        return ensure(new File(rootDir(ctx), "results"));
    }

    public static File attDir(Context ctx) {
        return ensure(new File(rootDir(ctx), "att"));
    }

    private static File ensure(File dir) {
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        int uid = Binder.getCallingUid();
        if (uid != 2000 && uid != 0) {
            throw new SecurityException("SMS bridge: caller uid " + uid + " is not allowed");
        }

        Context ctx = getContext();
        String token = (arg == null || arg.isEmpty()) ? "req" : arg;
        JSONObject res;
        try {
            JSONObject req = new JSONObject();
            String b64 = extras != null ? extras.getString("req") : null;
            if (b64 != null && !b64.isEmpty()) {
                req = new JSONObject(new String(Base64.decode(b64, Base64.NO_WRAP), StandardCharsets.UTF_8));
            }
            res = BridgeCore.handle(ctx, method, req, token);
        } catch (Throwable t) {
            Log.e(TAG, "call failed: " + method, t);
            try {
                res = new JSONObject();
                res.put("ok", false);
                res.put("error", t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage()));
            } catch (Exception e) {
                res = new JSONObject();
            }
        }

        File outFile = new File(outDir(ctx), token + ".json");
        try {
            FileOutputStream fos = new FileOutputStream(outFile);
            fos.write(res.toString().getBytes(StandardCharsets.UTF_8));
            fos.close();
        } catch (IOException e) {
            Log.e(TAG, "failed to write result file", e);
        }

        Bundle b = new Bundle();
        b.putString("path", outFile.getAbsolutePath());
        b.putString("ok", String.valueOf(res.optBoolean("ok", false)));
        return b;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        List<String> segs = uri.getPathSegments();
        if (segs == null || segs.size() != 2 || !"pdu".equals(segs.get(0))) {
            throw new FileNotFoundException("unsupported uri: " + uri);
        }
        String name = segs.get(1);
        if (!name.matches("[A-Za-z0-9._-]+")) {
            throw new FileNotFoundException("bad pdu name");
        }
        File f = new File(pduDir(getContext()), name);
        if (!f.exists()) {
            throw new FileNotFoundException("pdu not found: " + name);
        }
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        return "application/vnd.wap.mms-message";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
