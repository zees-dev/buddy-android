# Buddy 2.9 fork update

Integrate upstream v2.9.0 at f2e4d02cffc09c2a875566a2b3ac2d81c47c0632 into develop from 3ad14bcb17dec123a3dc08ced5b4d6a30a3289c5. Build 2.9.0-zees.1 (497) with the existing signer. Keep the pinned formula library and speech interface. Omit the optional Qwen engine.

Keep the [fork contract](../../UPSTREAM.md), [approval rules](../../../SECURITY.md) and [persistent Exit](notification-exit.md). The Android installer and sensitive screens stay human-controlled. Only authenticated loopback clients may operate the phone. No wireless-debugging automation, direct tailnet or browser listener, silent installation, remote commands or recorded routine execution. Imported chats cannot grant permissions or schedule actions. Linux files stay out of backups.

Use Buddy’s Codex default for the existing phone-link profile. Select codex-home/gpt-6.1-terra once if it still uses the original native ai_gateway and Sol 6.1. Keep explicit per-chat selections, other provider configurations, reasoning and credentials. No alternate account or automatic downgrade.

Check helper fixtures, native and Android release builds, the fork’s client and version tests, actionlint, ShellCheck against upstream, and the Android 17 in-place update, model selection, MCP authorization, app navigation and Exit. Verify signer, version and 16 KB alignment from the committed build. Physical installation requires the owner’s Android confirmation. Verify the phone connection and a new bubble reply separately.
