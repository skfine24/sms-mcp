# Change Log

## 2026-12-05 - Publish v0.1.0 to GitHub

**Summary**

Published the project as a public GitHub repository at
`https://github.com/skfine24/sms-mcp` with version `0.1.0`.

**Files Changed**

* `.gitignore` - exclude `.venv`, `photos`, build outputs, keystore, `__pycache__`
* `README.md` - version 0.1.0, repo-relative paths, keystore note
* `log.md` - repo-relative paths, removed personal paths and carrier name
* `sms_mcp/__init__.py` - version 0.1.0
* `sms_mcp/server.py` - docstring path generalized

**Reason**

The user requested git registration and specified version 0.1.0.

**Design Decisions**

* Personal data is excluded from the repository: `photos/` (downloaded MMS
  images), `android/sms-bridge.keystore` (signing key), `.venv/`, build
  artifacts and `__pycache__`.
* Commit author uses the GitHub noreply address to avoid publishing a personal
  email address.
* The vendored AOSP MMS library keeps its Apache-2.0 headers.

**Validation**

* `git ls-files` contains no photos, keystore, `.venv`, build outputs or
  `__pycache__` files.
* Public repository created, initial commit pushed, and tag `v0.1.0` pushed.

## 2026-12-05 - Add call log (missed calls) support

**Summary**

Added `sms_calls` to read the phone's call log (missed / incoming / outgoing /
voicemail / rejected / blocked) and included the missed-call count in
`sms_status`.

**Files Changed**

* `android\AndroidManifest.xml` - added `READ_CALL_LOG`
* `android\src\com\smsmcp\bridge\BridgeCore.java` - `calls` method,
  call type mapping, contact lookup, missed-call count
* `android\install.ps1` - grant `READ_CALL_LOG`
* `sms_mcp\server.py` - `sms_calls` tool, `_call_view`, missed count
* `README.md` - tool table, permissions, limitations
* `android\build\sms-bridge.apk` - rebuilt (86,419 bytes)
* `android\build\sms-bridge-1.0.apk.bak` - previous APK backup

**Reason**

The SMS MCP had no call-log tool, so missed calls could only be read with a
direct `adb shell content query` call.

**Root Cause / Design Decisions**

* The bridge only implemented SMS/MMS methods; CallLog was never wired in.
* `READ_CALL_LOG` is a runtime permission; `install.ps1` now grants it.
* Samsung's CallLog provider rejects `LIMIT`/`OFFSET` in the sort order
  ("Invalid token LIMIT"), so paging is applied while iterating the
  date-sorted cursor instead of in the SQL sort string.
* Contact names come from PhoneLookup first, then the CallLog cached name.
* Call log access is read-only; no mutation tools were added.

**Validation**

* APK rebuilt and reinstalled; `READ_CALL_LOG: granted=true`.
* Bridge `calls` method: missed=3, all=4, matching the direct shell query.
* Invalid kind returns `IllegalArgumentException: unknown kind: bogus ...`.
* `sms_status` counts: inbox 17, sent 142, mms 6, missed_calls 3.
* Python tools verified: `sms_calls` (missed / all / offset / since),
  `sms_threads`, `sms_list_messages`, `sms_read`, `sms_contact`, `sms_list_mms`.
* The new tool appears in OpenCode after the `sms` MCP server is restarted.

## 2026-12-04 - SMS MCP server (initial build)

**Summary**

Built a new MCP server that reads, sends, forwards and inspects SMS/MMS on a
USB-connected Android phone (Samsung Galaxy A34 / SM-A346N, Android 16).

**Files Changed**

* `android\AndroidManifest.xml` - bridge APK manifest
* `android\src\com\smsmcp\bridge\BridgeProvider.java` - ADB-only ContentProvider entry point
* `android\src\com\smsmcp\bridge\BridgeCore.java` - queries, SMS/MMS sending, attachments
* `android\src\com\smsmcp\bridge\SentReceiver.java` - send-result broadcast receiver
* `android\src\com\smsmcp\mms\**` - vendored AOSP MMS PDU library (Apache-2.0, package renamed)
* `android\build.ps1` - Gradle-free APK build (aapt2, javac, d8, zipalign, apksigner)
* `android\install.ps1` - install + permission grant
* `sms_mcp\bridge.py` - adb/provider client
* `sms_mcp\server.py` - 12 MCP tools
* `README.md`, `requirements.txt`
* `opencode.jsonc` (OpenCode config) - registered `sms` MCP server

**Reason**

The user requested an MCP that supports message checking, sending, reading,
forwarding, photo sending and photo viewing for an Android phone connected to
this PC.

**Root Cause / Design Decisions**

* `adb shell` on this ROM has `READ_SMS`, `SEND_SMS`, `RECEIVE_MMS` and
  `READ_CONTACTS` granted, so message reading and MMS attachment extraction work
  without a companion app.
* Direct `service call isms` sending is version/ROM dependent (transaction codes
  differ and the caller package check rejects the shell package), so sending is
  done through a small companion APK using the public `SmsManager` API.
* MMS requires a WAP `m-send.req` PDU; the AOSP PDU library was vendored.
* The vendored `com.google.android.mms.pdu` package collides with the platform
  `framework.jar` copy, which shadows app classes. The package was renamed to
  `com.smsmcp.mms.pdu` to avoid `NoSuchMethodError`.
* Each MMS part needs a name/filename/content-location; the text part was given
  a content location so PDU composition succeeds.
* Samsung stores MMS `sub`/`text` as raw UTF-8 bytes surfaced as Latin-1; the
  Python layer re-decodes them.
* `BridgeCore.message` returns `found` at the top level as well as inside the
  message object.

**Validation**

* SMS sent to a test number: broadcast result `RESULT_OK` (-1), message
  appears in the sent folder (id 155).
* Photo MMS sent: 30,786-byte PDU, 2 parts, `RESULT_OK`, stored as MMS id 10 with
  a 30,515-byte JPEG part identical to the source image.
* Forward: message 147 forwarded with a prefix, `RESULT_OK`.
* Read/search/threads/MMS list/attachments/save-photo verified against real data.
* Saved JPEG validated (`FF D8 FF E0` JFIF header).
* MCP registered and called end-to-end through OpenCode (`sms_status`,
  `sms_send_photo`, `sms_read`, `sms_forward`).
