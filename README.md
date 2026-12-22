# Orb

Orb lets you see and control your Omarchy desktop from an Android phone. You can tap, type, and talk to it, and an AI agent on your computer can do tasks for you while you watch and approve each step.

Your phone connects straight to your computer over SSH, on your home network or through Tailscale. No cloud service sits in between.

## What you can do

- Watch your desktop live on your phone.
- Tap, double-tap, long-press, scroll with two fingers, and pinch to zoom. An optional trackpad mode moves a cursor instead.
- Type with the phone keyboard, a modifier strip (Ctrl, Alt, `F1`–`F12`), or a Bluetooth keyboard.
- Speak a task and let the AI agent installed on your computer carry it out. The phone asks you to approve its actions, and you can take over at any time.
- Stop the agent from the computer with `orbctl stop`.

## What you need

On the computer:

- Omarchy with Hyprland
- `gliff-server 0.5.1`, `wtype`, `grim`, and AT-SPI
- An SSH server the phone can reach
- A Rust toolchain, to build the Orb host
- An AI agent CLI (see [Supported agents](#supported-agents))

On the phone:

- Android 12 or newer

## Set up

### 1. Install the host on your computer

```bash
git clone https://github.com/sarrietav-dev/orb.git
cd orb
./scripts/install-host.sh
orbctl doctor
systemctl --user daemon-reload
systemctl --user enable --now orb-host
```

`orbctl doctor` checks that Hyprland, Gliff, `wtype`, `grim`, AT-SPI, and your agents are in place. Fix anything it reports before you continue.

### 2. Install the app on your phone

Download `app-debug.apk` from the [latest release](https://github.com/sarrietav-dev/orb/releases/latest) and install it. With a USB cable and USB debugging on, run:

```bash
adb install app-debug.apk
```

To build the app yourself, run `./gradlew :app:assembleDebug` in `android/` (needs Java 21; `.mise.toml` pins the versions).

### 3. Connect the phone to the computer

1. Put both devices on the same Tailscale network and note the computer's MagicDNS name, such as `omarchy.tailnet.ts.net`.
2. On the computer, print the SSH host key fingerprint so you can check it later:
   ```bash
   ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub -E sha256
   ```
3. Create a separate Ed25519 key for Orb instead of reusing your personal key. Add the public key to `~/.ssh/authorized_keys`. You can limit it to `orbctl rpc --stdio` and `gliff-server --stdio*`.
4. In the app, open **Add Computer**, enter the host name, and paste the private key (OpenSSH PEM format).
5. Tap **Verify Host Key & Connect** and compare the `SHA256:...` fingerprint with step 2. If they match, tap **Trust & Connect**.

Orb refuses to connect if the host key ever changes.

## Supported agents

Orb picks up your default Omarchy agent from `~/.config/omarchy/defaults/agent` and detects the agent CLIs you have installed. It works with Claude, OpenCode, ACP agents, Pi, and Codex. Ollama works as a local model through `omp`, `pi`, or `opencode`.

To choose one yourself, run `orb-host --agent <id>`. See [docs/agent-strategies.md](docs/agent-strategies.md) for details.

## Project layout

| Path | Contents |
|---|---|
| `android/` | The Android app (Kotlin, Compose) |
| `host/` | The Rust host server and the `orbctl` command |
| `scripts/` | Install, uninstall, and doctor scripts, plus the systemd unit |
| `docs/` | [Architecture decisions](docs/architectural-decisions.md), [agent strategies](docs/agent-strategies.md), [dependency pins](docs/dependency-pins.md), the [Phase 0 report](docs/phase-0-compatibility-report-2026-12-22.md), and screenshots |
| `tests/` | Emulator test scripts and Gliff wire fixtures |

## License

[MIT](LICENSE)
