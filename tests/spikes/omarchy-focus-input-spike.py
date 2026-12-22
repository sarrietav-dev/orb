#!/usr/bin/env python3
"""Phase 0 Spike: Omarchy Hyprland Focus, AT-SPI, Visible Click & Unicode Input Probe.

Runs strictly against a temporary unused Hyprland workspace (workspace 9) using
ephemeral GTK3 (Wayland & XWayland), Qt6 (PyQt6), Chromium, and terminal (foot + nvim)
windows. Uses Hypruse v0.17.0's `hyprctl` Lua dispatcher and virtual pointer click
so it works natively on Hyprland 0.57.2+.
"""

from __future__ import annotations

import json
import os
import subprocess
import sys
import tempfile
import time
from pathlib import Path
from typing import Any

REPO_ROOT = Path(__file__).resolve().parents[2]
HYPRUSE_SRC = REPO_ROOT / ".tmp" / "upstream" / "hypruse" / "src"
sys.path.insert(0, str(HYPRUSE_SRC))

os.environ.setdefault("XDG_RUNTIME_DIR", f"/run/user/{os.getuid()}")
os.environ.setdefault("WAYLAND_DISPLAY", "wayland-1")
os.environ.setdefault("DBUS_SESSION_BUS_ADDRESS", f"unix:path=/run/user/{os.getuid()}/bus")


def detect_hyprland_sig() -> str:
    sig = os.environ.get("HYPRLAND_INSTANCE_SIGNATURE")
    if sig:
        return sig
    out = subprocess.check_output(["hyprctl", "instances"], text=True)
    for line in out.splitlines():
        if line.startswith("instance "):
            return line.split()[1].rstrip(":")
    raise RuntimeError("No running Hyprland instance found")


HYPR_SIG = detect_hyprland_sig()
os.environ["HYPRLAND_INSTANCE_SIGNATURE"] = HYPR_SIG

from hypruse import hyprctl as hctl  # noqa: E402
from hypruse import input as hinput  # noqa: E402


def gdbus_get_prop(dest: str, path: str, iface: str, prop: str) -> str:
    res = subprocess.run(
        [
            "gdbus", "call", "--session",
            "--dest", dest, "--object-path", path,
            "--method", "org.freedesktop.DBus.Properties.Get",
            iface, prop,
        ],
        capture_output=True, text=True, check=False,
    )
    return res.stdout.strip() if res.returncode == 0 else f"ERR: {res.stderr.strip()}"


def gdbus_a11y_bus_addr() -> str:
    res = subprocess.run(
        [
            "gdbus", "call", "--session",
            "--dest", "org.a11y.Bus", "--object-path", "/org/a11y/bus",
            "--method", "org.a11y.Bus.GetAddress",
        ],
        capture_output=True, text=True, check=False,
    )
    if res.returncode != 0:
        return ""
    s = res.stdout.strip()
    return s.split("'")[1] if "'" in s else s


def atspi_list_focused(timeout_s: float = 2.0) -> dict[str, Any]:
    """Query the AT-SPI bus in a fresh subprocess."""
    code = r"""
import json, gi
gi.require_version('Atspi', '2.0')
from gi.repository import Atspi

def walk(obj, depth=0, app_name="", out=None):
    if out is None: out = []
    if depth > 14 or obj is None or len(out) > 20:
        return out
    try:
        states = obj.get_state_set()
        if states.contains(Atspi.StateType.FOCUSED):
            is_editable = states.contains(Atspi.StateType.EDITABLE)
            is_protected = states.contains(Atspi.StateType.PROTECTED)
            role = obj.get_role()
            out.append({
                "app": app_name,
                "role_num": int(role),
                "role_name": obj.get_role_name(),
                "name": obj.get_name(),
                "editable": bool(is_editable),
                "protected": bool(is_protected),
                "is_password_role": int(role) == int(Atspi.Role.PASSWORD_TEXT),
            })
        n = min(obj.get_child_count(), 60)
        for i in range(n):
            walk(obj.get_child_at_index(i), depth + 1, app_name, out)
    except Exception:
        pass
    return out

desktop = Atspi.get_desktop(0)
found = []
apps = []
n_apps = desktop.get_child_count()
for i in range(n_apps):
    try:
        app = desktop.get_child_at_index(i)
        name = app.get_name()
        apps.append(name)
        walk(app, 0, name, found)
    except Exception:
        pass
print(json.dumps({"apps_count": n_apps, "apps": apps, "focused": found}))
"""
    try:
        res = subprocess.run(
            ["/usr/bin/python3", "-c", code],
            capture_output=True, text=True, timeout=timeout_s + 2.0, check=False,
        )
        if res.returncode != 0:
            return {"error": res.stderr.strip()[:200]}
        return json.loads(res.stdout)
    except Exception as exc:
        return {"error": str(exc)}


def wait_for_window(cls_substr: str, timeout_s: float = 8.0) -> dict[str, Any] | None:
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        clients = hctl.query("clients")
        for c in clients:
            if (
                cls_substr.lower() in str(c.get("class", "")).lower()
                or cls_substr.lower() in str(c.get("title", "")).lower()
            ):
                return c
        time.sleep(0.15)
    return None


def wtype_text(text: str) -> tuple[bool, str]:
    res = subprocess.run(["wtype", "--", text], capture_output=True, text=True, check=False)
    return res.returncode == 0, res.stderr.strip()


def run_gtk_probe(backend: str, a11y_env: dict[str, str], tmpdir: Path, do_click: bool = False) -> dict[str, Any]:
    tag = f"{backend}_{'a11y' if a11y_env else 'default'}"
    out_file = tmpdir / f"gtk_{tag}.json"
    script = tmpdir / f"gtk_probe_{tag}.py"
    script.write_text(f"""
import json, sys, gi
gi.require_version('Gtk', '3.0')
from gi.repository import Gtk, GLib

out_path = sys.argv[1]
state = {{"entry_text": "", "pw_text": "", "button_clicks": 0, "focused": None, "btn_center": None}}

win = Gtk.Window(title="ORB_GTK_PROBE_{backend.upper()}")
win.set_default_size(420, 220)
box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8, margin=16)
entry = Gtk.Entry()
entry.set_placeholder_text("editable")
pw = Gtk.Entry()
pw.set_visibility(False)
pw.set_placeholder_text("password")
btn = Gtk.Button(label="NonEditableButton")

def save():
    alloc = btn.get_allocation()
    if alloc.width > 0:
        state["btn_center"] = [alloc.x + alloc.width // 2, alloc.y + alloc.height // 2]
    with open(out_path, "w") as f:
        json.dump(state, f)

def on_btn(_):
    state["button_clicks"] += 1
    save()

def on_focus(_w, _ev, label):
    state["focused"] = label
    save()
    return False

def on_changed(_):
    state["entry_text"] = entry.get_text()
    state["pw_text"] = pw.get_text()
    save()

entry.connect("focus-in-event", on_focus, "entry")
pw.connect("focus-in-event", on_focus, "password")
btn.connect("focus-in-event", on_focus, "button")
btn.connect("clicked", on_btn)
entry.connect("changed", on_changed)
pw.connect("changed", on_changed)

box.pack_start(entry, False, False, 0)
box.pack_start(pw, False, False, 0)
box.pack_start(btn, False, False, 0)
win.add(box)
win.show_all()
entry.grab_focus()
GLib.timeout_add(300, lambda: (save(), False)[1])
GLib.timeout_add_seconds(20, Gtk.main_quit)
Gtk.main()
""")
    env = os.environ.copy()
    env["GDK_BACKEND"] = backend
    if backend == "x11":
        env["DISPLAY"] = ":0"
    env.update(a11y_env)

    proc = subprocess.Popen(
        ["/usr/bin/python3", str(script), str(out_file)],
        env=env, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE,
    )
    try:
        win = wait_for_window(f"ORB_GTK_PROBE_{backend.upper()}", 6.0)
        if not win:
            return {"ok": False, "error": "window did not appear"}
        hctl.dispatch("focuswindow", f"address:{win['address']}")
        time.sleep(0.5)
        a11y_entry = atspi_list_focused()

        sample_unicode = "hola ñ á é í ó ú ü Ñ ¿¡"
        ok_type, err_type = wtype_text(sample_unicode)
        time.sleep(0.35)

        subprocess.run(["wtype", "-k", "Tab"], check=False)
        time.sleep(0.35)
        a11y_pw = atspi_list_focused()

        subprocess.run(["wtype", "-k", "Tab"], check=False)
        time.sleep(0.35)
        a11y_btn = atspi_list_focused()

        visible_click_ok = False
        click_coords = None
        if do_click and out_file.exists():
            cur = json.loads(out_file.read_text())
            bc = cur.get("btn_center")
            if bc:
                # Re-query window origin for exact global logical coordinates
                win_now = wait_for_window(f"ORB_GTK_PROBE_{backend.upper()}", 2.0) or win
                gx = int(win_now["at"][0]) + int(bc[0])
                gy = int(win_now["at"][1]) + int(bc[1])
                click_coords = [gx, gy]
                before = int(cur.get("button_clicks", 0))
                try:
                    hinput.click(gx, gy, "left")
                    time.sleep(0.3)
                    after = int(json.loads(out_file.read_text()).get("button_clicks", 0))
                    visible_click_ok = after > before
                except Exception as exc:
                    err_type = f"{err_type} click_err={exc}".strip()

        app_state = json.loads(out_file.read_text()) if out_file.exists() else {}
        return {
            "ok": True,
            "backend": backend,
            "xwayland": bool(win.get("xwayland", False)),
            "a11y_env": a11y_env,
            "unicode_sent": sample_unicode,
            "unicode_received": app_state.get("entry_text", ""),
            "unicode_exact_match": app_state.get("entry_text", "") == sample_unicode,
            "wtype_ok": ok_type,
            "wtype_err": err_type,
            "visible_click_tested": do_click,
            "visible_click_coords": click_coords,
            "visible_click_ok": visible_click_ok,
            "button_clicks": app_state.get("button_clicks", 0),
            "atspi_entry": a11y_entry,
            "atspi_password": a11y_pw,
            "atspi_button": a11y_btn,
        }
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=3)
        except subprocess.TimeoutExpired:
            proc.kill()
        time.sleep(0.2)


def run_qt_probe(a11y_env: dict[str, str], tmpdir: Path) -> dict[str, Any]:
    out_file = tmpdir / f"qt_{'a11y' if a11y_env else 'default'}.json"
    script = tmpdir / "qt_probe_app.py"
    script.write_text("""
import json, sys
from PyQt6.QtWidgets import QApplication, QWidget, QVBoxLayout, QLineEdit, QPushButton
from PyQt6.QtCore import QTimer

out_path = sys.argv[1]
app = QApplication(sys.argv)
w = QWidget()
w.setWindowTitle("ORB_QT_PROBE")
w.resize(420, 220)
lay = QVBoxLayout(w)
le = QLineEdit()
pw = QLineEdit()
pw.setEchoMode(QLineEdit.EchoMode.Password)
btn = QPushButton("NonEditableQtButton")
state = {"entry_text": "", "button_clicks": 0}
def save():
    state["entry_text"] = le.text()
    open(out_path, "w").write(json.dumps(state))
le.textChanged.connect(lambda _: save())
btn.clicked.connect(lambda: (state.__setitem__("button_clicks", state["button_clicks"]+1), save()))
lay.addWidget(le); lay.addWidget(pw); lay.addWidget(btn)
w.show(); le.setFocus()
QTimer.singleShot(20000, app.quit)
app.exec()
""")
    env = os.environ.copy()
    env.update(a11y_env)
    proc = subprocess.Popen(
        ["/usr/bin/python3", str(script), str(out_file)],
        env=env, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE,
    )
    try:
        win = wait_for_window("ORB_QT_PROBE", 6.0)
        if not win:
            return {"ok": False, "error": "Qt window did not appear"}
        hctl.dispatch("focuswindow", f"address:{win['address']}")
        time.sleep(0.5)
        a11y_entry = atspi_list_focused()
        sample_unicode = "hola ñ á é í ó ú ü Ñ ¿¡"
        wtype_text(sample_unicode)
        time.sleep(0.35)
        subprocess.run(["wtype", "-k", "Tab"], check=False)
        time.sleep(0.35)
        a11y_pw = atspi_list_focused()
        subprocess.run(["wtype", "-k", "Tab"], check=False)
        time.sleep(0.35)
        a11y_btn = atspi_list_focused()
        app_state = json.loads(out_file.read_text()) if out_file.exists() else {}
        return {
            "ok": True,
            "a11y_env": a11y_env,
            "xwayland": bool(win.get("xwayland", False)),
            "unicode_sent": sample_unicode,
            "unicode_received": app_state.get("entry_text", ""),
            "unicode_exact_match": app_state.get("entry_text", "") == sample_unicode,
            "atspi_entry": a11y_entry,
            "atspi_password": a11y_pw,
            "atspi_button": a11y_btn,
        }
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=3)
        except subprocess.TimeoutExpired:
            proc.kill()
        time.sleep(0.2)


def run_chromium_probe(force_a11y: bool, tmpdir: Path) -> dict[str, Any]:
    profile = tmpdir / f"chr_{'force' if force_a11y else 'default'}"
    profile.mkdir(parents=True, exist_ok=True)
    html = tmpdir / "input_test.html"
    html.write_text(
        "<!doctype html><html><head><title>ORB_CHR_PROBE</title></head>"
        "<body><input id='t' type='text' autofocus placeholder='text'/>"
        "<br/><input id='p' type='password' placeholder='pw'/></body></html>"
    )
    cmd = [
        "chromium",
        f"--user-data-dir={profile}",
        "--no-first-run",
        "--no-default-browser-check",
        "--new-window",
    ]
    if force_a11y:
        cmd.append("--force-renderer-accessibility")
    cmd.append(f"file://{html}")

    proc = subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        win = wait_for_window("ORB_CHR_PROBE", 10.0)
        if not win:
            return {"ok": False, "error": "Chromium window did not appear"}
        hctl.dispatch("focuswindow", f"address:{win['address']}")
        time.sleep(1.2)
        a11y_text = atspi_list_focused()
        subprocess.run(["wtype", "-k", "Tab"], check=False)
        time.sleep(0.5)
        a11y_pw = atspi_list_focused()
        return {
            "ok": True,
            "force_renderer_accessibility": force_a11y,
            "xwayland": bool(win.get("xwayland", False)),
            "atspi_text_input": a11y_text,
            "atspi_password_input": a11y_pw,
        }
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=3)
        except subprocess.TimeoutExpired:
            proc.kill()
        time.sleep(0.3)


def run_terminal_probe(tmpdir: Path) -> dict[str, Any]:
    out_file = tmpdir / "term_text.txt"
    proc = subprocess.Popen(
        ["foot", "-T", "ORB_TERM_PROBE", "sh", "-c", f"cat > {out_file}"],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )
    try:
        win = wait_for_window("ORB_TERM_PROBE", 6.0)
        if not win:
            return {"ok": False, "error": "foot window did not appear"}
        hctl.dispatch("focuswindow", f"address:{win['address']}")
        time.sleep(0.5)
        a11y_term = atspi_list_focused()
        wtype_text("echo-ok")
        subprocess.run(["wtype", "-k", "Return"], check=False)
        time.sleep(0.25)
        subprocess.run(["wtype", "-M", "ctrl", "-k", "d", "-m", "ctrl"], check=False)
        time.sleep(0.3)
        got = out_file.read_text().strip() if out_file.exists() else ""
        return {
            "ok": True,
            "terminal": "foot",
            "atspi_term": a11y_term,
            "text_received": got,
            "ctrl_d_closed_cleanly": proc.poll() is not None,
        }
    finally:
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=2)
            except subprocess.TimeoutExpired:
                proc.kill()
        time.sleep(0.2)


def run_nvim_probe() -> dict[str, Any]:
    proc = subprocess.Popen(
        ["foot", "-T", "ORB_NVIM_PROBE", "nvim", "-u", "NONE"],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )
    try:
        win = wait_for_window("ORB_NVIM_PROBE", 6.0)
        if not win:
            return {"ok": False, "error": "nvim window did not appear"}
        hctl.dispatch("focuswindow", f"address:{win['address']}")
        time.sleep(0.6)
        a11y_nvim = atspi_list_focused()
        return {
            "ok": True,
            "terminal": "foot+nvim",
            "atspi_nvim": a11y_nvim,
        }
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=2)
        except subprocess.TimeoutExpired:
            proc.kill()
        time.sleep(0.2)


def run_hypruse_readonly_smoke(hypruse_repo: Path) -> dict[str, Any]:
    env = os.environ.copy()
    env["HYPRUSE_READONLY"] = "1"
    env["HYPRUSE_BACKGROUND"] = "0"
    env["HYPRUSE_CLIPBOARD"] = "0"
    env["HYPRUSE_SCREENSHOT_MODE"] = "file"
    proc = subprocess.Popen(
        ["uv", "run", "--offline", "hypruse"],
        cwd=str(hypruse_repo),
        env=env,
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    assert proc.stdin and proc.stdout
    try:
        def send(obj: dict[str, Any]) -> None:
            proc.stdin.write(json.dumps(obj) + "\n")
            proc.stdin.flush()

        def recv() -> dict[str, Any]:
            line = proc.stdout.readline()
            return json.loads(line) if line else {}

        send({
            "jsonrpc": "2.0", "id": 1, "method": "initialize",
            "params": {
                "protocolVersion": "2024-11-05",
                "capabilities": {},
                "clientInfo": {"name": "orb-spike", "version": "0.1.0"},
            },
        })
        init_rsp = recv()
        send({"jsonrpc": "2.0", "method": "notifications/initialized"})
        send({"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}})
        tools_rsp = recv()
        tool_names = [t["name"] for t in tools_rsp.get("result", {}).get("tools", [])]

        send({"jsonrpc": "2.0", "id": 3, "method": "tools/call", "params": {"name": "desktop", "arguments": {}}})
        desktop_rsp = recv()
        desktop_text = ""
        for item in desktop_rsp.get("result", {}).get("content", []):
            if item.get("type") == "text":
                desktop_text = item.get("text", "")
                break

        send({"jsonrpc": "2.0", "id": 4, "method": "tools/call", "params": {"name": "screenshot", "arguments": {}}})
        shot_rsp = recv()
        shot_preview = str(shot_rsp.get("result", {}).get("content", []))[:400]

        return {
            "ok": len(tool_names) > 0 and bool(desktop_text),
            "server_info": init_rsp.get("result", {}).get("serverInfo"),
            "readonly_tools": tool_names,
            "desktop_state_preview": desktop_text[:500],
            "screenshot_file_mode_preview": shot_preview,
        }
    except Exception as exc:
        return {"ok": False, "error": str(exc)}
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=3)
        except subprocess.TimeoutExpired:
            proc.kill()


def main() -> None:
    out_path = REPO_ROOT / "docs" / "artifacts" / "omarchy-focus-input-results.json"
    out_path.parent.mkdir(parents=True, exist_ok=True)

    orig_ws = hctl.query("activeworkspace").get("id", 1)
    report: dict[str, Any] = {
        "timestamp": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "hyprland_instance": HYPR_SIG,
        "hyprland_provider": hctl.provider(),
        "original_workspace": orig_ws,
        "temp_workspace": 9,
        "a11y_bus": {
            "address": gdbus_a11y_bus_addr(),
            "is_enabled": gdbus_get_prop("org.a11y.Bus", "/org/a11y/bus", "org.a11y.Status", "IsEnabled"),
            "screen_reader_enabled": gdbus_get_prop("org.a11y.Bus", "/org/a11y/bus", "org.a11y.Status", "ScreenReaderEnabled"),
            "env_GTK_A11Y": os.environ.get("GTK_A11Y", ""),
            "env_QT_ACCESSIBILITY": os.environ.get("QT_ACCESSIBILITY", ""),
        },
        "hypruse_readonly_smoke": run_hypruse_readonly_smoke(REPO_ROOT / ".tmp" / "upstream" / "hypruse"),
        "probes": {},
    }

    with tempfile.TemporaryDirectory(prefix="orb-omarchy-spike-") as td:
        tmp = Path(td)
        try:
            hctl.dispatch("workspace", "9")
            time.sleep(0.35)
            report["probes"]["gtk3_wayland_default"] = run_gtk_probe("wayland", {}, tmp, do_click=False)
            report["probes"]["gtk3_wayland_a11y"] = run_gtk_probe("wayland", {"GTK_A11Y": "atspi", "NO_AT_BRIDGE": "0"}, tmp, do_click=True)
            report["probes"]["gtk3_xwayland_a11y"] = run_gtk_probe("x11", {"GTK_A11Y": "atspi", "NO_AT_BRIDGE": "0"}, tmp, do_click=False)
            report["probes"]["qt6_default"] = run_qt_probe({}, tmp)
            report["probes"]["qt6_a11y"] = run_qt_probe({"QT_ACCESSIBILITY": "1"}, tmp)
            report["probes"]["chromium_default"] = run_chromium_probe(False, tmp)
            report["probes"]["chromium_force_a11y"] = run_chromium_probe(True, tmp)
            report["probes"]["terminal_foot"] = run_terminal_probe(tmp)
            report["probes"]["terminal_foot_nvim"] = run_nvim_probe()
        finally:
            hctl.dispatch("workspace", str(orig_ws))

    out_path.write_text(json.dumps(report, indent=2, ensure_ascii=False))
    print(json.dumps(report, indent=2, ensure_ascii=False))


if __name__ == "__main__":
    main()
