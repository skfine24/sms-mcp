package com.smsmcp.bridge;

import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.provider.Telephony;
import android.telephony.SmsManager;
import android.telephony.SubscriptionManager;

import com.smsmcp.mms.InvalidHeaderValueException;
import com.smsmcp.mms.pdu.CharacterSets;
import com.smsmcp.mms.pdu.EncodedStringValue;
import com.smsmcp.mms.pdu.PduBody;
import com.smsmcp.mms.pdu.PduComposer;
import com.smsmcp.mms.pdu.PduHeaders;
import com.smsmcp.mms.pdu.PduPart;
import com.smsmcp.mms.pdu.SendReq;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** All bridge operations: message queries, SMS/MMS sending, attachment extraction. */
public final class BridgeCore {

    private static final Uri SMS_ALL = Uri.parse("content://sms");
    private static final Uri SMS_INBOX = Uri.parse("content://sms/inbox");
    private static final Uri SMS_SENT = Uri.parse("content://sms/sent");
    private static final Uri MMS_ALL = Uri.parse("content://mms");
    private static final Uri MMS_PART = Uri.parse("content://mms/part");

    private static final String[] SMS_PROJECTION = new String[]{
            "_id", "thread_id", "address", "person", "date", "date_sent",
            "body", "type", "read", "status", "subject"
    };

    private static final String[] CALL_PROJECTION = new String[]{
            "_id", "number", "date", "duration", "type", "is_read", "name"
    };

    private BridgeCore() {
    }

    public static JSONObject handle(Context ctx, String method, JSONObject req, String token) throws Exception {
        switch (method) {
            case "ping":
                return ping(ctx);
            case "threads":
                return threads(ctx, req);
            case "messages":
                return messages(ctx, req);
            case "message":
                return message(ctx, req);
            case "search":
                return search(ctx, req);
            case "calls":
                return calls(ctx, req);
            case "send_sms":
                return sendSms(ctx, req, token);
            case "send_mms":
                return sendMms(ctx, req, token);
            case "mark_read":
                return markRead(ctx, req);
            case "mms_list":
                return mmsList(ctx, req);
            case "attachments":
                return attachments(ctx, req);
            case "result":
                return result(ctx, req);
            case "contact":
                return contact(ctx, req);
            default:
                throw new IllegalArgumentException("unknown method: " + method);
        }
    }

    // ---------------------------------------------------------------- helpers

    private static JSONObject ok() throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        return o;
    }

    private static String combine(String current, String extra) {
        if (current == null || current.isEmpty()) {
            return extra;
        }
        return "(" + current + ") AND (" + extra + ")";
    }

    private static String digits(String number) {
        if (number == null) {
            return "";
        }
        return number.replaceAll("[^0-9]", "");
    }

    private static String column(Cursor c, String name) {
        int idx = c.getColumnIndex(name);
        return idx < 0 ? null : c.getString(idx);
    }

    private static long columnLong(Cursor c, String name, long def) {
        int idx = c.getColumnIndex(name);
        if (idx < 0) {
            return def;
        }
        return c.isNull(idx) ? def : c.getLong(idx);
    }

    static byte[] readAll(File f) throws IOException {
        FileInputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            in.close();
        }
    }

    static void writeAll(File f, byte[] data) throws IOException {
        FileOutputStream out = new FileOutputStream(f);
        try {
            out.write(data);
        } finally {
            out.close();
        }
    }

    private static int defaultSubId(Context ctx) {
        try {
            int id = SubscriptionManager.getDefaultSmsSubscriptionId();
            if (id > 0) {
                return id;
            }
        } catch (Throwable ignored) {
        }
        try {
            int id = SubscriptionManager.getDefaultSubscriptionId();
            if (id > 0) {
                return id;
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private static SmsManager smsManager(Context ctx) {
        int subId = defaultSubId(ctx);
        if (subId > 0) {
            try {
                SmsManager sm = SmsManager.getSmsManagerForSubscriptionId(subId);
                if (sm != null) {
                    return sm;
                }
            } catch (Throwable ignored) {
            }
        }
        return SmsManager.getDefault();
    }

    private static String contactName(Context ctx, Map<String, String> cache, String number) {
        if (number == null || number.isEmpty()) {
            return null;
        }
        String key = digits(number);
        if (key.isEmpty()) {
            return null;
        }
        if (cache.containsKey(key)) {
            return cache.get(key);
        }
        String name = null;
        try {
            Uri uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number));
            android.database.Cursor c = ctx.getContentResolver().query(
                    uri, new String[]{ContactsContract.PhoneLookup.DISPLAY_NAME}, null, null, null);
            if (c != null) {
                try {
                    if (c.moveToFirst()) {
                        name = c.getString(0);
                    }
                } finally {
                    c.close();
                }
            }
        } catch (Throwable ignored) {
        }
        cache.put(key, name);
        return name;
    }

    private static JSONObject smsRow(Context ctx, Map<String, String> cache, android.database.Cursor c) throws Exception {
        JSONObject o = new JSONObject();
        String address = column(c, "address");
        o.put("id", columnLong(c, "_id", -1));
        o.put("thread_id", columnLong(c, "thread_id", -1));
        o.put("address", address == null ? "" : address);
        o.put("name", contactName(ctx, cache, address));
        o.put("date", columnLong(c, "date", 0));
        o.put("date_sent", columnLong(c, "date_sent", 0));
        String body = column(c, "body");
        o.put("body", body == null ? "" : body);
        o.put("type", columnLong(c, "type", 0));
        o.put("read", columnLong(c, "read", 0));
        o.put("status", columnLong(c, "status", -1));
        String subject = column(c, "subject");
        o.put("subject", subject == null ? JSONObject.NULL : subject);
        return o;
    }

    // ------------------------------------------------------------------- ping

    private static JSONObject ping(Context ctx) throws Exception {
        JSONObject o = ok();
        o.put("package", ctx.getPackageName());
        o.put("sdk", Build.VERSION.SDK_INT);
        o.put("android", Build.VERSION.RELEASE);
        o.put("model", Build.MODEL);
        o.put("manufacturer", Build.MANUFACTURER);
        try {
            o.put("default_sms_package", Telephony.Sms.getDefaultSmsPackage(ctx));
        } catch (Throwable t) {
            o.put("default_sms_package", JSONObject.NULL);
        }
        o.put("sub_id", defaultSubId(ctx));
        o.put("external_dir", BridgeProvider.rootDir(ctx).getAbsolutePath());
        o.put("counts", counts(ctx));
        return o;
    }

    private static JSONObject counts(Context ctx) throws Exception {
        JSONObject o = new JSONObject();
        o.put("inbox", count(ctx, SMS_INBOX));
        o.put("sent", count(ctx, SMS_SENT));
        o.put("mms", count(ctx, MMS_ALL));
        o.put("missed_calls", count(ctx, CallLog.Calls.CONTENT_URI,
                CallLog.Calls.TYPE + "=" + CallLog.Calls.MISSED_TYPE));
        return o;
    }

    private static int count(Context ctx, Uri uri) {
        return count(ctx, uri, null);
    }

    private static int count(Context ctx, Uri uri, String selection) {
        android.database.Cursor c = null;
        try {
            c = ctx.getContentResolver().query(uri, new String[]{"_id"}, selection, null, null);
            return c == null ? 0 : c.getCount();
        } catch (Throwable t) {
            return 0;
        } finally {
            if (c != null) {
                c.close();
            }
        }
    }

    // ---------------------------------------------------------------- threads

    private static JSONObject threads(Context ctx, JSONObject req) throws Exception {
        int limit = req.optInt("limit", 20);
        int maxRows = Math.max(200, limit * 40);

        LinkedHashMap<Long, JSONObject> groups = new LinkedHashMap<>();
        Map<String, String> cache = new HashMap<>();

        android.database.Cursor c = ctx.getContentResolver().query(
                SMS_ALL, SMS_PROJECTION, null, null, "date DESC LIMIT " + maxRows);
        if (c != null) {
            try {
                while (c.moveToNext()) {
                    long tid = columnLong(c, "thread_id", -1);
                    JSONObject entry = groups.get(tid);
                    if (entry == null) {
                        entry = smsRow(ctx, cache, c);
                        entry.put("count", 0);
                        entry.put("unread", 0);
                        groups.put(tid, entry);
                    }
                    int cnt = entry.getInt("count") + 1;
                    entry.put("count", cnt);
                    if (columnLong(c, "read", 1) == 0) {
                        entry.put("unread", entry.getInt("unread") + 1);
                    }
                    if (groups.size() >= limit && cnt > 200) {
                        break;
                    }
                }
            } finally {
                c.close();
            }
        }

        JSONArray arr = new JSONArray();
        int n = 0;
        for (JSONObject o : groups.values()) {
            arr.put(o);
            if (++n >= limit) {
                break;
            }
        }
        JSONObject out = ok();
        out.put("threads", arr);
        out.put("count", arr.length());
        return out;
    }

    // --------------------------------------------------------------- messages

    private static Uri folderUri(String folder) {
        if ("inbox".equals(folder)) {
            return SMS_INBOX;
        }
        if ("sent".equals(folder)) {
            return SMS_SENT;
        }
        return SMS_ALL;
    }

    private static JSONObject messages(Context ctx, JSONObject req) throws Exception {
        String folder = req.optString("folder", "inbox");
        Uri uri = folderUri(folder);
        String sel = null;
        List<String> args = new ArrayList<>();

        if ("all".equals(folder)) {
            sel = "type IN (1,2)";
        }
        if (req.has("address") && !req.isNull("address")) {
            String d = digits(req.optString("address"));
            sel = combine(sel, "address LIKE ?");
            args.add("%" + (d.isEmpty() ? req.optString("address") : d) + "%");
        }
        if (req.has("thread_id")) {
            sel = combine(sel, "thread_id=?");
            args.add(String.valueOf(req.optLong("thread_id")));
        }
        if (req.has("since")) {
            sel = combine(sel, "date>=?");
            args.add(String.valueOf(req.optLong("since")));
        }
        if (req.has("until")) {
            sel = combine(sel, "date<=?");
            args.add(String.valueOf(req.optLong("until")));
        }

        int limit = Math.max(1, Math.min(req.optInt("limit", 20), 500));
        int offset = Math.max(0, req.optInt("offset", 0));
        String sort = "date DESC LIMIT " + limit + " OFFSET " + offset;

        JSONArray arr = new JSONArray();
        Map<String, String> cache = new HashMap<>();
        android.database.Cursor c = ctx.getContentResolver().query(
                uri, SMS_PROJECTION, sel, args.isEmpty() ? null : args.toArray(new String[0]), sort);
        if (c != null) {
            try {
                while (c.moveToNext()) {
                    arr.put(smsRow(ctx, cache, c));
                }
            } finally {
                c.close();
            }
        }
        JSONObject out = ok();
        out.put("messages", arr);
        out.put("count", arr.length());
        out.put("folder", folder);
        return out;
    }

    private static JSONObject message(Context ctx, JSONObject req) throws Exception {
        long id = req.getLong("id");
        Map<String, String> cache = new HashMap<>();
        android.database.Cursor c = ctx.getContentResolver().query(
                SMS_ALL, SMS_PROJECTION, "_id=?", new String[]{String.valueOf(id)}, null);
        if (c == null) {
            throw new IOException("cursor null");
        }
        try {
            if (!c.moveToFirst()) {
                JSONObject out = ok();
                out.put("found", false);
                return out;
            }
            JSONObject o = smsRow(ctx, cache, c);
            o.put("found", true);
            JSONObject out = ok();
            out.put("found", true);
            out.put("message", o);
            return out;
        } finally {
            c.close();
        }
    }

    private static JSONObject search(Context ctx, JSONObject req) throws Exception {
        String q = req.optString("query", "");
        if (q.isEmpty()) {
            throw new IllegalArgumentException("query is empty");
        }
        String folder = req.optString("folder", "all");
        String sel = "body LIKE ? OR address LIKE ?";
        List<String> args = new ArrayList<>();
        args.add("%" + q + "%");
        args.add("%" + q + "%");
        if ("inbox".equals(folder) || "sent".equals(folder)) {
            sel = combine(sel, "type=" + ("inbox".equals(folder) ? "1" : "2"));
        }
        int limit = Math.max(1, Math.min(req.optInt("limit", 20), 200));
        String sort = "date DESC LIMIT " + limit;

        JSONArray arr = new JSONArray();
        Map<String, String> cache = new HashMap<>();
        android.database.Cursor c = ctx.getContentResolver().query(
                SMS_ALL, SMS_PROJECTION, sel, args.toArray(new String[0]), sort);
        if (c != null) {
            try {
                while (c.moveToNext()) {
                    arr.put(smsRow(ctx, cache, c));
                }
            } finally {
                c.close();
            }
        }
        JSONObject out = ok();
        out.put("messages", arr);
        out.put("count", arr.length());
        out.put("query", q);
        return out;
    }

    // ---------------------------------------------------------------- call log

    private static Integer callType(String kind) {
        if (kind == null || kind.isEmpty() || "all".equals(kind)) {
            return null;
        }
        if ("incoming".equals(kind)) {
            return CallLog.Calls.INCOMING_TYPE;
        }
        if ("outgoing".equals(kind)) {
            return CallLog.Calls.OUTGOING_TYPE;
        }
        if ("missed".equals(kind)) {
            return CallLog.Calls.MISSED_TYPE;
        }
        if ("voicemail".equals(kind)) {
            return CallLog.Calls.VOICEMAIL_TYPE;
        }
        if ("rejected".equals(kind)) {
            return CallLog.Calls.REJECTED_TYPE;
        }
        if ("blocked".equals(kind)) {
            return CallLog.Calls.BLOCKED_TYPE;
        }
        if ("answered_externally".equals(kind)) {
            return CallLog.Calls.ANSWERED_EXTERNALLY_TYPE;
        }
        throw new IllegalArgumentException(
                "unknown kind: " + kind
                        + " (all, incoming, outgoing, missed, voicemail, rejected, blocked, answered_externally)");
    }

    private static String callTypeLabel(long type) {
        switch ((int) type) {
            case CallLog.Calls.INCOMING_TYPE:
                return "incoming";
            case CallLog.Calls.OUTGOING_TYPE:
                return "outgoing";
            case CallLog.Calls.MISSED_TYPE:
                return "missed";
            case CallLog.Calls.VOICEMAIL_TYPE:
                return "voicemail";
            case CallLog.Calls.REJECTED_TYPE:
                return "rejected";
            case CallLog.Calls.BLOCKED_TYPE:
                return "blocked";
            case CallLog.Calls.ANSWERED_EXTERNALLY_TYPE:
                return "answered_externally";
            default:
                return "unknown";
        }
    }

    private static JSONObject callRow(Context ctx, Map<String, String> cache, android.database.Cursor c) throws Exception {
        JSONObject o = new JSONObject();
        String number = column(c, "number");
        o.put("id", columnLong(c, "_id", -1));
        o.put("number", number == null ? "" : number);
        String name = contactName(ctx, cache, number);
        if (name == null) {
            String cached = column(c, "name");
            name = cached == null || cached.isEmpty() ? null : cached;
        }
        o.put("name", name == null ? JSONObject.NULL : name);
        o.put("date", columnLong(c, "date", 0));
        o.put("duration", columnLong(c, "duration", 0));
        long type = columnLong(c, "type", 0);
        o.put("type", type);
        o.put("type_label", callTypeLabel(type));
        o.put("read", columnLong(c, "is_read", 1));
        return o;
    }

    private static JSONObject calls(Context ctx, JSONObject req) throws Exception {
        String kind = req.optString("kind", "all");
        Integer type = callType(kind);
        String sel = null;
        List<String> args = new ArrayList<>();
        if (type != null) {
            sel = combine(sel, "type=?");
            args.add(String.valueOf(type));
        }
        if (req.has("since")) {
            sel = combine(sel, "date>=?");
            args.add(String.valueOf(req.optLong("since")));
        }
        if (req.has("until")) {
            sel = combine(sel, "date<=?");
            args.add(String.valueOf(req.optLong("until")));
        }

        int limit = Math.max(1, Math.min(req.optInt("limit", 20), 500));
        int offset = Math.max(0, req.optInt("offset", 0));
        // Samsung's CallLog provider rejects LIMIT/OFFSET in the sort order,
        // so paging is applied while iterating the date-sorted cursor.
        String sort = "date DESC";

        JSONArray arr = new JSONArray();
        Map<String, String> cache = new HashMap<>();
        android.database.Cursor c = ctx.getContentResolver().query(
                CallLog.Calls.CONTENT_URI, CALL_PROJECTION, sel,
                args.isEmpty() ? null : args.toArray(new String[0]), sort);
        if (c != null) {
            try {
                int seen = 0;
                while (c.moveToNext()) {
                    if (seen++ < offset) {
                        continue;
                    }
                    arr.put(callRow(ctx, cache, c));
                    if (arr.length() >= limit) {
                        break;
                    }
                }
            } finally {
                c.close();
            }
        }
        JSONObject out = ok();
        out.put("calls", arr);
        out.put("count", arr.length());
        out.put("kind", kind);
        return out;
    }

    // ------------------------------------------------------------- send SMS

    private static JSONObject sendSms(Context ctx, JSONObject req, String token) throws Exception {
        String address = req.getString("address");
        String body = req.optString("body", "");
        if (address.trim().isEmpty()) {
            throw new IllegalArgumentException("address is empty");
        }

        SmsManager sm = smsManager(ctx);
        ArrayList<String> parts = sm.divideMessage(body);
        ArrayList<PendingIntent> sentIntents = new ArrayList<>();
        int base = Math.abs(token.hashCode() % 100000) * 10;
        for (int i = 0; i < parts.size(); i++) {
            Intent it = new Intent(BridgeProvider.ACTION_SENT);
            it.setPackage(ctx.getPackageName());
            it.putExtra("token", token);
            it.putExtra("kind", "sms");
            it.putExtra("part", i);
            sentIntents.add(PendingIntent.getBroadcast(ctx, base + i, it,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        }

        int subId = defaultSubId(ctx);
        if (subId > 0) {
            sm.sendMultipartTextMessage(address, null, parts, sentIntents, null);
        } else {
            sm.sendMultipartTextMessage(address, null, parts, sentIntents, null);
        }

        JSONObject out = ok();
        out.put("address", address);
        out.put("parts", parts.size());
        out.put("token", token);
        out.put("sub_id", subId);
        return out;
    }

    // ------------------------------------------------------------- send MMS

    private static String guessType(String name) {
        String n = name.toLowerCase();
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (n.endsWith(".png")) {
            return "image/png";
        }
        if (n.endsWith(".gif")) {
            return "image/gif";
        }
        if (n.endsWith(".webp")) {
            return "image/webp";
        }
        if (n.endsWith(".bmp")) {
            return "image/bmp";
        }
        if (n.endsWith(".mp4")) {
            return "video/mp4";
        }
        if (n.endsWith(".3gp")) {
            return "video/3gpp";
        }
        if (n.endsWith(".txt")) {
            return "text/plain";
        }
        return "application/octet-stream";
    }

    private static JSONObject sendMms(Context ctx, JSONObject req, String token) throws Exception {
        String address = req.getString("address");
        String subject = req.optString("subject", "");
        String text = req.optString("body", "");
        JSONArray images = req.optJSONArray("images");

        if (address.trim().isEmpty()) {
            throw new IllegalArgumentException("address is empty");
        }

        SendReq pdu = new SendReq();
        pdu.addTo(new EncodedStringValue(address));
        if (!subject.isEmpty()) {
            pdu.setSubject(new EncodedStringValue(subject));
        }
        pdu.setDate(System.currentTimeMillis() / 1000L);
        pdu.setMessageClass(PduHeaders.MESSAGE_CLASS_PERSONAL_STR.getBytes("UTF-8"));

        PduBody body = new PduBody();
        int index = 0;
        if (!text.isEmpty()) {
            PduPart part = new PduPart();
            part.setContentType("text/plain".getBytes("UTF-8"));
            part.setCharset(CharacterSets.UTF_8);
            part.setData(text.getBytes("UTF-8"));
            part.setContentId(("<text" + index + ">").getBytes("UTF-8"));
            part.setContentLocation(("text" + index + ".txt").getBytes("UTF-8"));
            body.addPart(part);
            index++;
        }
        if (images != null) {
            for (int i = 0; i < images.length(); i++) {
                String path = images.getString(i);
                File f = new File(path);
                if (!f.exists()) {
                    throw new IOException("image not found: " + path);
                }
                byte[] data = readAll(f);
                String name = f.getName();
                PduPart part = new PduPart();
                part.setContentType(guessType(name).getBytes("UTF-8"));
                part.setData(data);
                part.setContentId(("<image" + index + ">").getBytes("UTF-8"));
                part.setFilename(name.getBytes("UTF-8"));
                part.setContentLocation(name.getBytes("UTF-8"));
                body.addPart(part);
                index++;
            }
        }
        if (body.getPartsNum() == 0) {
            throw new IllegalArgumentException("MMS needs text or at least one image");
        }
        pdu.setBody(body);

        byte[] bytes = new PduComposer(ctx, pdu).make();
        if (bytes == null || bytes.length == 0) {
            throw new IOException("MMS PDU composition failed");
        }

        File pduFile = new File(BridgeProvider.pduDir(ctx), token + ".pdu");
        writeAll(pduFile, bytes);
        Uri uri = Uri.parse("content://" + BridgeProvider.AUTHORITY + "/pdu/" + token + ".pdu");

        Intent it = new Intent(BridgeProvider.ACTION_SENT);
        it.setPackage(ctx.getPackageName());
        it.putExtra("token", token);
        it.putExtra("kind", "mms");
        it.putExtra("part", 0);
        PendingIntent pi = PendingIntent.getBroadcast(ctx,
                Math.abs(token.hashCode() % 100000), it,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        SmsManager sm = smsManager(ctx);
        if (Build.VERSION.SDK_INT >= 31) {
            sm.sendMultimediaMessage(ctx, uri, null, null, pi, 0L);
        } else {
            sm.sendMultimediaMessage(ctx, uri, null, null, pi);
        }

        JSONObject out = ok();
        out.put("address", address);
        out.put("token", token);
        out.put("pdu_bytes", bytes.length);
        out.put("parts", body.getPartsNum());
        return out;
    }

    // -------------------------------------------------------------- mark read

    private static JSONObject markRead(Context ctx, JSONObject req) throws Exception {
        ContentValues cv = new ContentValues();
        cv.put("read", 1);
        int updated;
        if (req.has("id")) {
            updated = ctx.getContentResolver().update(SMS_ALL, cv, "_id=?",
                    new String[]{String.valueOf(req.getLong("id"))});
        } else if (req.has("address")) {
            String d = digits(req.optString("address"));
            updated = ctx.getContentResolver().update(SMS_ALL, cv, "address LIKE ?",
                    new String[]{"%" + d + "%"});
        } else if (req.has("thread_id")) {
            updated = ctx.getContentResolver().update(SMS_ALL, cv, "thread_id=?",
                    new String[]{String.valueOf(req.getLong("thread_id"))});
        } else {
            throw new IllegalArgumentException("id, address or thread_id required");
        }
        JSONObject out = ok();
        out.put("updated", updated);
        return out;
    }

    // --------------------------------------------------------------- MMS list

    private static String mmsAddress(Context ctx, long id) {
        android.database.Cursor c = null;
        String fallback = null;
        try {
            c = ctx.getContentResolver().query(
                    Uri.parse("content://mms/" + id + "/addr"),
                    new String[]{"address", "type"}, null, null, null);
            if (c != null) {
                while (c.moveToNext()) {
                    int type = c.getInt(c.getColumnIndex("type"));
                    String address = c.getString(c.getColumnIndex("address"));
                    if (address == null || address.isEmpty() || "insert-address-token".equals(address)) {
                        continue;
                    }
                    if (type == 151) {
                        return address;
                    }
                    if (type == 137 && fallback == null) {
                        fallback = address;
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) {
                c.close();
            }
        }
        return fallback;
    }

    private static JSONObject mmsList(Context ctx, JSONObject req) throws Exception {
        int limit = Math.max(1, Math.min(req.optInt("limit", 20), 200));
        String sel = null;
        if (req.has("box")) {
            sel = "msg_box=" + req.optInt("box", 1);
        }
        JSONArray arr = new JSONArray();
        android.database.Cursor c = ctx.getContentResolver().query(
                MMS_ALL, new String[]{"_id", "date", "sub", "read", "msg_box"},
                sel, null, "date DESC LIMIT " + limit);
        if (c != null) {
            try {
                while (c.moveToNext()) {
                    long id = c.getLong(c.getColumnIndex("_id"));
                    JSONObject o = new JSONObject();
                    o.put("id", id);
                    long date = c.getLong(c.getColumnIndex("date"));
                    o.put("date", date * 1000L);
                    String sub = column(c, "sub");
                    o.put("subject", sub == null ? "" : sub);
                    String ct = column(c, "ct");
                    o.put("content_type", ct == null ? "" : ct);
                    o.put("read", columnLong(c, "read", 0));
                    o.put("msg_box", columnLong(c, "msg_box", 0));
                    String addr = mmsAddress(ctx, id);
                    o.put("address", addr == null ? "" : addr);
                    arr.put(o);
                }
            } finally {
                c.close();
            }
        }
        JSONObject out = ok();
        out.put("messages", arr);
        out.put("count", arr.length());
        return out;
    }

    // ------------------------------------------------------------ attachments

    private static String extensionFor(String ct) {
        if (ct == null) {
            return "bin";
        }
        if (ct.startsWith("image/jpeg")) {
            return "jpg";
        }
        if (ct.startsWith("image/png")) {
            return "png";
        }
        if (ct.startsWith("image/gif")) {
            return "gif";
        }
        if (ct.startsWith("image/webp")) {
            return "webp";
        }
        if (ct.startsWith("video/")) {
            return ct.contains("mp4") ? "mp4" : "3gp";
        }
        if (ct.startsWith("audio/")) {
            return "amr";
        }
        if (ct.startsWith("text/")) {
            return "txt";
        }
        return "bin";
    }

    private static JSONObject attachments(Context ctx, JSONObject req) throws Exception {
        long mmsId = req.getLong("mms_id");
        JSONArray arr = new JSONArray();
        android.database.Cursor c = ctx.getContentResolver().query(
                MMS_PART, new String[]{"_id", "ct", "text", "_data"},
                "mid=?", new String[]{String.valueOf(mmsId)}, null);
        if (c != null) {
            try {
                while (c.moveToNext()) {
                    long partId = c.getLong(c.getColumnIndex("_id"));
                    String ct = column(c, "ct");
                    String text = column(c, "text");
                    JSONObject o = new JSONObject();
                    o.put("part_id", partId);
                    o.put("content_type", ct == null ? "" : ct);

                    if (ct != null && ct.startsWith("application/smil")) {
                        continue;
                    }
                    if (text != null && !text.isEmpty()) {
                        o.put("text", text);
                        o.put("path", JSONObject.NULL);
                        arr.put(o);
                        continue;
                    }
                    if (ct == null || ct.startsWith("text/")) {
                        o.put("text", text == null ? "" : text);
                        o.put("path", JSONObject.NULL);
                        arr.put(o);
                        continue;
                    }

                    File out = new File(BridgeProvider.attDir(ctx),
                            mmsId + "_" + partId + "." + extensionFor(ct));
                    InputStream in = null;
                    FileOutputStream fos = null;
                    try {
                        in = ctx.getContentResolver().openInputStream(
                                Uri.withAppendedPath(MMS_PART, String.valueOf(partId)));
                        if (in == null) {
                            throw new IOException("cannot open part " + partId);
                        }
                        fos = new FileOutputStream(out);
                        byte[] buf = new byte[16384];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            fos.write(buf, 0, n);
                        }
                    } finally {
                        if (in != null) {
                            in.close();
                        }
                        if (fos != null) {
                            fos.close();
                        }
                    }
                    o.put("path", out.getAbsolutePath());
                    o.put("size", out.length());
                    arr.put(o);
                }
            } finally {
                c.close();
            }
        }
        JSONObject out = ok();
        out.put("mms_id", mmsId);
        out.put("attachments", arr);
        out.put("count", arr.length());
        return out;
    }

    // ---------------------------------------------------------------- result

    private static JSONObject result(Context ctx, JSONObject req) throws Exception {
        String token = req.getString("token");
        File f = new File(BridgeProvider.resultDir(ctx), token + ".json");
        JSONArray events = new JSONArray();
        if (f.exists()) {
            events = new JSONArray(new String(readAll(f), "UTF-8"));
        }
        boolean allOk = events.length() > 0;
        for (int i = 0; i < events.length(); i++) {
            if (!events.getJSONObject(i).optBoolean("ok", false)) {
                allOk = false;
            }
        }
        JSONObject out = ok();
        out.put("token", token);
        out.put("events", events);
        out.put("count", events.length());
        out.put("all_ok", allOk);
        return out;
    }

    private static JSONObject contact(Context ctx, JSONObject req) throws Exception {
        Map<String, String> cache = new HashMap<>();
        JSONObject out = ok();
        out.put("number", req.optString("number", ""));
        out.put("name", contactName(ctx, cache, req.optString("number", "")));
        return out;
    }
}
