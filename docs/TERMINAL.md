# ARKITAK Terminal: status (Phase 1)

Honest status per feature of the specification. Nothing here is claimed as verified on a device yet:
the first GitHub build and a device test are the next step.

| Area | Status | Notes |
|---|---|---|
| Command line screen (full screen, output, input, history, quick keys, font size, Ctrl+C) | Implemented (untested on device) | `TerminalActivity`, Settings -> ARKITAK Terminal; status/navigation bars hidden |
| Termux connection check (`bridge`, status chip, guided fix for the one-time permission) | Implemented (untested on device) | classifies every failure (permission, allow-external-apps, background start, timeout) and shows the exact fix |
| Floating status window (command, status, last lines; drag by the title bar) | Implemented (untested on device) | shown while the terminal screen is closed, e.g. when ARKITAK runs commands by voice; needs 'Display over other apps' |
| Wi-Fi device list (`lan`, `netinfo`) | Implemented (untested on device) | subnet read from Android's API, `nmap -sn` in Termux; no ARP scan without root, so some devices may be missing; scans outside private ranges need confirmation |
| Android engine (`/system/bin/sh`, toybox) | Partially implemented | No PTY: no vim/top/less, no stdin. No git/node/python in Android's own shell |
| Termux engine (git, node, npm, python, pkg, ssh, claude) | Requires external app | Uses Termux's official `RUN_COMMAND` intent. Needs Termux (F-Droid/GitHub build), the RUN_COMMAND permission, and `allow-external-apps = true` set once inside Termux |
| Working folder / `cd` / `export` kept between commands | Implemented | per engine |
| Package manager | Via Termux `pkg` | `setup tools` installs git, nodejs, python, curl, wget, openssh, ripgrep, unzip, zip, nmap |
| Claude Code | Requires external server + account | `setup claude` runs `npm install -g @anthropic-ai/claude-code` in Termux; compatibility with Android/Termux is not verified. ARKITAK uses print mode (`claude -p`), file edits only, no shell |
| Local hosting + browser preview | Implemented (untested on device) | `serve`/`preview` (static files, 127.0.0.1 only); in Termux mode `preview` starts `python3 -m http.server`; `bg <cmd>` runs a Node server detached |
| ARKITAK voice tools | Implemented (untested on device) | `terminal_run`, `terminal_output`, `open_terminal`, `ask_claude_code` |
| Terminal agent (full multi-step task completion) | Implemented (untested on device) | `terminal_task(goal)` plans, runs, reads real output, fixes errors and keeps going until done/blocked, instead of stopping after one step; `terminal_task_status`, `terminal_task_stop`; terminal built-in: `task <goal>` / `task stop` |
| Terminal agent safety model | Implemented | ordinary/moderate commands run with no pause; a CommandRisk-flagged risky command is announced with a 6s grace period before running (user can say stop); CommandRisk.forbidden() commands (whole-device wipe, format, raw device write, fork bomb, removing Termux/ARKITAK) are never run by the agent at all -- a 'stop' said afterwards cannot undo those, so they are blocked before, not after |
| Command risk analyzer + confirmation | Implemented | destructive/privileged/publishing commands are not run until the user confirms |
| Secret redaction in output, history, logs, AI results | Implemented | pattern based (API keys, tokens, private keys) |
| First-run setup offer | Implemented | opens the setup menu once after the first scan |
| Own Linux userland / PRoot | Blocked by Android | Android 10+ blocks running downloaded binaries from app storage for apps targeting API 29+; ARKITAK targets 34 |
| PTY, ANSI colors, tabs/panes | Planned | needs a native PTY (JNI) or a terminal-emulator library |
| ADB, SSH keys, plugins, backup | Planned | |

## Files
`app/src/main/java/com/jarvis/assistant/terminal/`: `TerminalActivity`, `TerminalSession`, `TerminalHub`, `TermuxBridge`, `TerminalSetup`, `LocalHttpServer`, `CommandRisk`, `SecretRedactor`.

## Built-in commands
`help clear history status engine bridge netinfo lan setup download unzip serve unserve servers open preview bg bglog export`
