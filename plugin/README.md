# @local/vibelight-lamp

Turns a phone screen into a tri-color flowing lamp for DeepSeek Harness. The Host
half is the TCP server of `docs/PROTOCOL.md` (default `0.0.0.0:8791`); the browser
half is one page in **Settings** with the pairing QR code.

Read `docs/DETAIL.md` for states, pairing, tools, configuration, and limits.

```text
index.js         Host plugin: TCP server, state machine, auto mode, tools, adb bootstrap
client.js        Browser plugin: the Settings page (settings.section)
qr.js            Pairing URI + QR matrix/SVG helpers
vendor/          Vendored qrcode-generator 2.0.4 (MIT) and its license
cordis.patch.yml Inserts the vibelight-lamp row
locale/*.json    meta.title / meta.description / meta.detail
docs/DETAIL.md   The bundle detail document
icon.svg         Icon
```

The lamp follows `agent/status`: `running` → `working`, running→`idle` → `idle` plus
`notify/task_done`. Pair over the LAN with the QR code, or over USB once
`adb reverse tcp:8791 tcp:8791` is active (loopback peers need no token).
