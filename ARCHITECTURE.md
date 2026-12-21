# Ariana OS - System Architecture

## Overview

Ariana OS is an AI-agent-first, intent-driven operating system layer built directly on top of Android 6.0 (AOSP Marshmallow, API 23). It replaces the traditional app-grid home launcher paradigm with an AI orchestrator that perceives screen state, reasons about user intent via a cloud API, and executes actions through privileged system tools.

## System Architecture Diagram

```
 ┌─────────────────────────────────────────────────────────────────┐
 │                     Cloud AI Orchestrator                       │
 │            (Multi-step Reasoning & Planning Engine)             │
 │          JSON-RPC Tool Calls / Intent Resolution                │
 └───────────────────────────┬─────────────────────────────────────┘
                             │ HTTPS / TLS 1.2 (BoringSSL)
                             │ AgentNetworkClient.java
 ╔═══════════════════════════╧═════════════════════════════════════╗
 ║                 ArianaLauncher (Java / API 23)                  ║
 ║  ┌────────────────┐ ┌──────────────────┐ ┌──────────────────┐  ║
 ║  │  Agent Core UI │ │  AgentOrchestrat │ │AgentNetworkClient│  ║
 ║  │  (Canvas/HW    │ │  or.java         │ │   .java          │  ║
 ║  │   Accelerated) │ │  (Command Router)│ │  (HttpURLConn)   │  ║
 ║  └────────┬───────┘ └────────┬─────────┘ └──────────────────┘  ║
 ║           │                  │                                   ║
 ║  ┌────────┴──────────────────┴──────────────────────────────┐   ║
 ║  │              ArianaAssistService.java                     │   ║
 ║  │         (AccessibilityService + Screen Perception)        │   ║
 ║  │   - Recursive UI tree traversal -> JSON serialization     │   ║
 ║  │   - Screen context packaging for cloud AI                 │   ║
 ║  └──────────────────────────┬───────────────────────────────┘   ║
 ║                             │  LocalSocket IPC                   ║
 ║  ┌──────────────────────────┴───────────────────────────────┐   ║
 ║  │              DaemonClient.java                            │   ║
 ║  │         (Unix Socket Client for arianad)                  │   ║
 ║  └──────────────────────────┬───────────────────────────────┘   ║
 ╚═════════════════════════════╧═══════════════════════════════════╝
                               │ /dev/socket/arianad
                               │ (Unix Stream Socket, 0660)
 ╔═════════════════════════════╧═══════════════════════════════════╗
 ║                 arianad (C++11 Native Daemon)                   ║
 ║  ┌──────────────┐  ┌──────────────┐  ┌──────────────────────┐  ║
 ║  │ Socket Server │  │ Command      │  │  Input Injector      │  ║
 ║  │ (POSIX UDS,  │  │ Router       │  │  (/dev/input/eventN) │  ║
 ║  │  epoll-based)│  │ (JSON parse) │  │  (uinput write)      │  ║
 ║  └──────┬───────┘  └──────┬───────┘  └──────────┬───────────┘  ║
 ║         │                 │                      │              ║
 ║  ┌──────┴─────────────────┴──────────────────────┴───────────┐  ║
 ║  │              System Tool Executor                          │  ║
 ║  │  - am start (launch intents)                               │  ║
 ║  │  - settings put (modify system settings)                   │  ║
 ║  │  - input tap/swipe (input command fallback)                │  ║
 ║  └───────────────────────────────────────────────────────────┘  ║
 ║                             │                                   ║
 ║          SELinux: u:r:arianad:s0  (Mandatory Access Control)    ║
 ╚═════════════════════════════╧═══════════════════════════════════╝
                               │
 ┌─────────────────────────────┴───────────────────────────────────┐
 │                    Linux Kernel (3.10 / 3.18)                   │
 │                                                                 │
 │   /dev/input/*    SELinux     Binder IPC     init / ueventd     │
 │   (evdev)         (enforcing) (servicemanager) (process mgmt)   │
 └─────────────────────────────────────────────────────────────────┘
```

## Component Descriptions

### 1. Cloud AI Orchestrator (Remote)

The reasoning engine runs entirely off-device. It receives structured payloads containing:
- User intent (text/voice transcription)
- Current screen state (accessibility tree serialized as JSON)
- Device context (active package, connectivity, battery)

It returns JSON-RPC tool call instructions that the on-device orchestrator dispatches. No model weights or inference run on-device.

### 2. ArianaLauncher (Java / API 23)

The user-facing system Home application. Registered as `android.intent.category.HOME` to replace the stock Launcher3.

| Sub-component | Role |
|---|---|
| `MainActivity.java` | Dark cybernetic UI with agent core visualizer (Canvas), task cards (RecyclerView), confirmation cards, and voice/text input bar |
| `AgentOrchestratorService.java` | Foreground service coordinating screen capture, cloud dispatch, and tool execution |
| `AgentNetworkClient.java` | HTTPS client using `HttpURLConnection` with TLS 1.2 to communicate with the cloud AI |
| `DaemonClient.java` | `LocalSocket` IPC client for sending commands to `arianad` |
| `BootReceiver.java` | `BOOT_COMPLETED` receiver that verifies `arianad` socket availability |

### 3. ArianaAssistService (AccessibilityService)

A privileged `AccessibilityService` that:
- Recursively traverses the live `AccessibilityNodeInfo` tree
- Serializes visible text, content descriptions, class names, bounds, clickability, and scroll state into a compact JSON structure
- Provides this screen snapshot to the orchestrator for packaging with user intent before cloud dispatch

### 4. arianad (C++11 Native Daemon)

A privileged native daemon launched by Android's `init` process at boot time. Runs as `system:system` with groups `shell` and `input`.

**Capabilities:**
- Listens on `/dev/socket/arianad` (Unix stream socket, `epoll`-based)
- Parses incoming JSON commands from `DaemonClient`
- Routes commands to tool executors:
  - `dispatch_touch` / `dispatch_swipe`: write events to `/dev/input/eventN`
  - `open_app`: execute `am start -n <component>`
  - `set_setting`: execute `settings put <namespace> <key> <value>`
  - `exec_shell`: general privileged shell command execution
  - `ping`: health check

**Security boundary:** `arianad` is completely network-isolated. The `neverallow` rules in its SELinux policy prevent any TCP/UDP socket creation. All external communication flows through the Java layer.

## Data Flow: User Request Lifecycle

```
1. User speaks or types intent
       │
       ▼
2. MainActivity captures input (SpeechRecognizer / EditText)
       │
       ▼
3. AgentOrchestratorService receives intent string
       │
       ├──► ArianaAssistService.getScreenJson()
       │         │
       │         ▼
       │    Traverse AccessibilityNodeInfo tree
       │    Serialize to JSON: { nodes: [...], activePackage, timestamp }
       │         │
       │         ▼
       │    Return screen context JSON
       │
       ▼
4. AgentNetworkClient.dispatch(intent, screenJson)
       │
       ▼
5. HTTPS POST to Cloud AI API
       │  Request:  { intent, screen_state, device_context }
       │  Response: { tool_calls: [ {name, params}, ... ] }
       │
       ▼
6. Parse tool_calls array
       │
       ├──► Privileged actions (touch, app launch, settings)
       │         │
       │         ▼
       │    DaemonClient.send(command) ──► /dev/socket/arianad
       │         │
       │         ▼
       │    arianad routes + executes
       │
       ├──► Sensitive actions (payment, delete, permission grant)
       │         │
       │         ▼
       │    Show ConfirmationCard in UI
       │    Require physical tap or FingerprintManager auth
       │    On confirm ──► DaemonClient.send(command)
       │
       └──► UI-only actions (show info, update card)
                │
                ▼
           Update RecyclerView adapter directly
```

## IPC Protocol

### Socket: `/dev/socket/arianad`

**Transport:** Unix stream socket, namespace `RESERVED` (Android init-managed).

**Framing:** Newline-delimited JSON. Each message is a single JSON object terminated by `\n`. The daemon reads until newline, parses, executes, and writes a response JSON followed by `\n`.

**Request format:**
```json
{
  "cmd": "<command_name>",
  "id": "<request_uuid>",
  "params": { ... }
}
```

**Response format:**
```json
{
  "id": "<request_uuid>",
  "status": "ok" | "error",
  "result": { ... }
}
```

### Command Reference

| Command | Params | Description |
|---|---|---|
| `ping` | none | Health check; returns `{"status":"ok"}` |
| `dispatch_touch` | `x`, `y` | Inject tap at screen coordinates via `/dev/input` |
| `dispatch_swipe` | `x1`, `y1`, `x2`, `y2`, `duration_ms` | Inject swipe gesture |
| `dispatch_key` | `keycode` | Inject key event (BACK, HOME, etc.) |
| `open_app` | `package`, `activity` (optional) | Launch app via `am start` |
| `set_setting` | `namespace`, `key`, `value` | Modify system/secure/global setting |
| `exec_shell` | `command` | Execute arbitrary shell command (guarded) |

## Security Model

### Principle of Least Privilege

```
                    ┌─────────────────────┐
                    │  Cloud AI           │  No device access
                    │  (untrusted input)  │  Responses validated
                    └────────┬────────────┘
                             │
                    ┌────────┴────────────┐
                    │  ArianaLauncher     │  system_app domain
                    │  (Java userspace)   │  Network access: YES
                    │                     │  Direct /dev: NO
                    └────────┬────────────┘
                             │
                    ┌────────┴────────────┐
                    │  arianad            │  arianad domain
                    │  (C++ native)       │  Network access: NO
                    │                     │  /dev/input: YES
                    │                     │  Shell exec: YES
                    └─────────────────────┘
```

**Key security boundaries:**

1. **Network isolation of arianad:** SELinux `neverallow` rules prevent arianad from creating any network sockets. All cloud communication is handled by the Java layer, which validates responses before forwarding tool calls.

2. **App data isolation:** `neverallow` rules prevent arianad from accessing `/data/data/*`. It can only interact with system-level APIs and input devices.

3. **Confirmation gating:** Sensitive tool calls (financial actions, permission changes, data deletion) are intercepted by `ConfirmationCard` in the launcher UI. These require physical tap or `FingerprintManager` biometric authentication before execution.

4. **Command allowlisting:** The arianad command router validates all incoming commands against a known set. Unknown commands are rejected.

5. **Socket permissions:** The socket is created with mode `0660`, owned by `system:system`. Only processes in `system_app` or `platform_app` SELinux domains can connect.

### SELinux Policy Summary

| File | Purpose |
|---|---|
| `arianad.te` | Type enforcement rules: domain declaration, socket/input/shell permissions, neverallow network/appdata |
| `file_contexts` | Maps `/system/bin/arianad` to `arianad_exec` and `/dev/socket/arianad` to `arianad_socket` |
| `service_contexts` | Maps `arianad` service name to `arianad_socket` context |

## File Inventory

### Native Daemon
| Path | Description |
|---|---|
| `system/core/arianad/arianad.cpp` | Main daemon: socket server, command router, input injector, shell executor |
| `system/core/arianad/include/arianad.h` | Shared constants and function declarations |
| `system/core/arianad/Android.mk` | AOSP build rules (Android 6.0 make-based build system) |

### Launcher Application
| Path | Description |
|---|---|
| `packages/apps/ArianaLauncher/AndroidManifest.xml` | Manifest: HOME category, accessibility service, permissions |
| `packages/apps/ArianaLauncher/Android.mk` | AOSP build rules for system app |
| `packages/apps/ArianaLauncher/src/com/ariana/launcher/MainActivity.java` | Main launcher activity with agent UI |
| `packages/apps/ArianaLauncher/src/com/ariana/launcher/BootReceiver.java` | Boot completion handler |
| `packages/apps/ArianaLauncher/src/com/ariana/launcher/ui/AgentCoreView.java` | Custom Canvas view for AI agent visualizer |
| `packages/apps/ArianaLauncher/src/com/ariana/launcher/ui/ConfirmationCard.java` | Sensitive action confirmation with biometric auth |
| `packages/apps/ArianaLauncher/src/com/ariana/launcher/service/ArianaAssistService.java` | Accessibility service for screen perception |
| `packages/apps/ArianaLauncher/src/com/ariana/launcher/service/AgentOrchestratorService.java` | Foreground service coordinating intent -> cloud -> execution |
| `packages/apps/ArianaLauncher/src/com/ariana/launcher/ipc/DaemonClient.java` | Unix socket IPC client for arianad |
| `packages/apps/ArianaLauncher/src/com/ariana/launcher/net/AgentNetworkClient.java` | HTTPS client for cloud AI communication |
| `packages/apps/ArianaLauncher/src/com/ariana/launcher/agent/ToolCallRouter.java` | Routes parsed cloud tool calls to appropriate executor |
| `packages/apps/ArianaLauncher/res/layout/activity_main.xml` | Main launcher layout |
| `packages/apps/ArianaLauncher/res/layout/item_task_card.xml` | RecyclerView item for agent task cards |
| `packages/apps/ArianaLauncher/res/values/colors.xml` | Dark cybernetic color palette |
| `packages/apps/ArianaLauncher/res/values/styles.xml` | Theme definitions |
| `packages/apps/ArianaLauncher/res/xml/accessibility_config.xml` | Accessibility service configuration |

### SELinux & Init
| Path | Description |
|---|---|
| `device/generic/common/sepolicy/arianad.te` | SELinux type enforcement policy |
| `device/generic/common/sepolicy/file_contexts` | File -> SELinux context mappings |
| `device/generic/common/sepolicy/service_contexts` | Service -> SELinux context mappings |
| `device/generic/common/init/init.arianad.rc` | Init daemon configuration |

## Building & Integration

### Prerequisites
- Full AOSP 6.0 (Marshmallow) source tree checked out
- Lunch target configured (e.g., `aosp_arm-userdebug`)

### Integration Steps

1. **Copy arianad into AOSP tree:**
   ```bash
   cp -r system/core/arianad/ $AOSP_ROOT/system/core/arianad/
   ```

2. **Copy ArianaLauncher into AOSP tree:**
   ```bash
   cp -r packages/apps/ArianaLauncher/ $AOSP_ROOT/packages/apps/ArianaLauncher/
   ```

3. **Copy SELinux policy files:**
   ```bash
   cp device/generic/common/sepolicy/arianad.te $AOSP_ROOT/device/<vendor>/<device>/sepolicy/
   cat device/generic/common/sepolicy/file_contexts >> $AOSP_ROOT/device/<vendor>/<device>/sepolicy/file_contexts
   cat device/generic/common/sepolicy/service_contexts >> $AOSP_ROOT/device/<vendor>/<device>/sepolicy/service_contexts
   ```

4. **Copy init configuration:**
   ```bash
   cp device/generic/common/init/init.arianad.rc $AOSP_ROOT/device/<vendor>/<device>/
   ```
   Add to device makefile:
   ```makefile
   PRODUCT_COPY_FILES += device/<vendor>/<device>/init.arianad.rc:root/init.arianad.rc
   ```

5. **Add to device product makefile (`device.mk`):**
   ```makefile
   PRODUCT_PACKAGES += arianad ArianaLauncher
   ```

6. **Build:**
   ```bash
   source build/envsetup.sh
   lunch <target>
   make -j$(nproc) arianad ArianaLauncher
   ```

7. **Flash and verify:**
   ```bash
   adb shell getprop init.svc.arianad   # should return "running"
   adb shell ls -lZ /dev/socket/arianad  # verify SELinux context
   ```
