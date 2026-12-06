# Android TV Remote v2 reference

The schemas and Apache 2.0 license in this directory are copied from
[tronikos/androidtvremote2](https://github.com/tronikos/androidtvremote2/tree/f49cf04703af1565e6216f1fc095b7d0477ca4a4)
at commit `f49cf04703af1565e6216f1fc095b7d0477ca4a4` (2026-11-02).
`polo.proto` identifies its original Google/AOSP pairing-protocol source.

LAMI independently implements only the pairing, keepalive and voice fields it uses in Kotlin.
These reference schemas are not generated into application code. Incoming protobuf frames are
bounded to 64 KiB, with unknown fixed/scalar fields skipped and malformed framing rejected.
The protocol is an interoperability implementation, not a supported Google SDK or a guarantee
that every Android TV Remote Service version and application accepts voice audio.
