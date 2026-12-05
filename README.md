# SMS MCP

**Version:** 0.1.0

Read, send, forward and inspect SMS/MMS and call logs on a USB-connected
Android phone from OpenCode.

## Architecture

```
OpenCode  ->  sms_mcp (Python, stdio MCP)
                  |
                  | adb shell content call / adb push / adb pull
                  v
          com.smsmcp.bridge (companion APK)
                  |
                  v
          Telephony SMS/MMS providers + CallLog + SmsManager
```

* The companion APK exposes `content://com.smsmcp.bridge`. `call()` accepts only the
  adb shell user (uid 2000) and root.
* Requests are base64-encoded JSON in the `req` extra. Results are written to
  `/storage/emulated/0/Android/data/com.smsmcp.bridge/files/out/<token>.json`
  and pulled with `adb pull`.
* SMS is sent with `SmsManager.sendMultipartTextMessage`; the real result is
  reported through a broadcast receiver and polled by the MCP.
* Photo MMS is composed as a WAP MMS PDU (`m-send.req`) and sent with
  `SmsManager.sendMultimediaMessage`.
* Photo viewing reads MMS parts through the telephony provider and pulls the
  binary to this PC.

## Layout

```
sms-mcp\
  android\              bridge APK sources + build/install scripts
    src\com\smsmcp\bridge\   BridgeProvider, BridgeCore, SentReceiver
    src\com\smsmcp\mms\      vendored AOSP MMS PDU library (renamed package)
    build.ps1                aapt2 + javac + d8 + zipalign + apksigner (no Gradle)
    install.ps1              install APK and grant runtime permissions
  sms_mcp\              Python MCP server
    bridge.py             adb + provider client
    server.py             MCP tools
  photos\               downloaded MMS attachments (local only, ignored)
  .venv\                virtual environment (local only, ignored)
```

## Install

Run from the repository root:

```powershell
# 1. build the APK (Android SDK build-tools + JDK 11+ required)
powershell -ExecutionPolicy Bypass -File android\build.ps1

# 2. install it and grant READ_SMS / SEND_SMS / RECEIVE_MMS / READ_CONTACTS / READ_CALL_LOG
powershell -ExecutionPolicy Bypass -File android\install.ps1
```

The MCP is registered in `opencode.jsonc`:

```json
"sms": {
  "type": "local",
  "command": ["<repo>\\.venv\\Scripts\\python.exe", "-m", "sms_mcp"],
  "environment": { "SMS_SERIAL": "<adb serial>" }
}
```

`SMS_SERIAL` is optional; the server picks the first connected device.
`SMS_ADB` can override the adb executable path.

## Tools

| Tool | Description |
| --- | --- |
| `sms_status` | Connection, bridge, permissions, message counts |
| `sms_threads` | Conversation list with last message and unread count |
| `sms_list_messages` | Inbox / sent / all with address, thread, time filters |
| `sms_read` | Read one message or the latest messages from a number |
| `sms_search` | Search SMS body and address |
| `sms_contact` | Resolve a number to a contact name |
| `sms_calls` | Call log with kind (missed / incoming / outgoing / …), time filters |
| `sms_send` | Send SMS (auto multipart), waits for the real result |
| `sms_forward` | Forward an existing message to another number |
| `sms_send_photo` | Send photos as MMS |
| `sms_list_mms` | List MMS messages |
| `sms_attachments` | List MMS text/image parts |
| `sms_save_photo` | Download MMS photos to this PC |

## Limitations

* The phone must stay connected with USB debugging authorized.
* MMS sending needs mobile data and carrier MMS support.
* `sms_search` covers the SMS table only; MMS text parts are not indexed.
* Call log access is read-only; missed calls are counted in `sms_status`.
* Sending uses the phone's default SMS subscription (`SubscriptionManager.getDefaultSmsSubscriptionId`).
* Samsung stores the MMS `sub`/`text` columns as raw UTF-8 bytes; the MCP re-decodes them.

## Rebuilding after changes

`android\build.ps1` writes `android\build\sms-bridge.apk` and signs it with
`android\sms-bridge.keystore` (not committed; the build script creates one if
absent). Reinstall with `install.ps1`; `pm grant` permissions survive
`adb install -r`.
