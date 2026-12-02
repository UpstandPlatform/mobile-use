"""Exercise the CLI, stdio MCP, and Python driver on a disposable Android emulator."""

import argparse
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import time
from uuid import uuid4

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "sdk" / "python"))
from mobile_use import APIError, Client
from mobile_use.computer import ComputerDriver


class MCP:
    def __init__(self, process):
        self.process = process
        self.number = 0
        self.call("initialize", {
            "protocolVersion": "2025-03-26", "capabilities": {},
            "clientInfo": {"name": "mobile-use-e2e", "version": "1.0"},
        })
        self.send({"jsonrpc": "2.0", "method": "notifications/initialized"})

    def send(self, message):
        self.process.stdin.write(json.dumps(message) + "\n")
        self.process.stdin.flush()

    def call(self, method, params):
        self.number += 1
        self.send({"jsonrpc": "2.0", "id": self.number, "method": method, "params": params})
        line = self.process.stdout.readline()
        assert line, f"MCP process exited during {method}"
        reply = json.loads(line)
        assert reply.get("id") == self.number and "result" in reply, reply
        return reply["result"]

    def computer(self, session_id, actions, **kwargs):
        result = self.call("tools/call", {"name": "computer_use", "arguments": {
            "session_id": session_id, "operation_id": uuid4().hex, "actions": actions, **kwargs,
        }})
        assert not result.get("isError"), result["content"][0]
        text, image = result["content"]
        assert image["type"] == "image" and image["mimeType"] == "image/png"
        assert image["data"].startswith("iVBORw0KGgo"), "MCP should provide the PNG as native image content"
        return json.loads(text["text"])


def adb(serial, *args):
    return subprocess.check_output(["adb", "-s", serial, *args], timeout=30)


def verify(args, root, origin):
    env = dict(os.environ, MOBILE_USE_CONFIG_DIR=str(root), MOBILE_USE_URL=origin)
    env.pop("MOBILE_USE_TOKEN", None)

    def cli(*command, expected=0, payload=None):
        result = subprocess.run([args.binary, *command], env=env, input=payload, text=True,
                                capture_output=True, timeout=30)
        assert result.returncode == expected, result.stderr
        return json.loads(result.stdout) if result.stdout else None

    subprocess.run([args.binary, "init"], env=env, check=True, capture_output=True, timeout=15)
    credentials = json.loads((root / "config.json").read_text())
    owner = Client(origin, credentials["admin_token"])
    agent = Client(origin, credentials["agent_token"])
    with (root / "daemon.log").open("w+") as log:
        daemon = subprocess.Popen(
            [args.binary, "serve", "--no-companion", "--no-open", "--android-control-helper",
             "--origin", origin, "--listen", origin.removeprefix("http://")],
            env=env, stdout=log, stderr=log,
        )
        try:
            for _ in range(40):
                try:
                    devices = [d for d in owner.devices() if d["online"] and d["virtual"]]
                    if len(devices) == 1 and devices[0]["capabilities"].get("multi_touch"):
                        break
                except OSError:
                    pass
                time.sleep(.35)
            else:
                log.seek(0)
                raise AssertionError("Disposable Android with control helper not found. " + log.read())
            device = devices[0]
            capabilities = ["screen", "ui_tree", "touch", "text"]
            owner._request("PUT", "/v1/devices/" + device["id"], {
                "owner": "local-owner", "profile": "personal",
                "grants": [{"subject": "local-agent", "capabilities": capabilities}],
            })
            session = cli("computer", "start", device["id"], "Verify the Android fixture", *capabilities)
            session_id = session["id"]
            path = "/v1/sessions/" + session_id
            assert cli("computer", "status", session_id)["state"] == "pending_approval"
            try:
                agent.computer(session_id, [])
            except APIError as error:
                assert error.code == "SESSION_INACTIVE", error
            else:
                raise AssertionError("Read before owner approval succeeded")
            owner._request("POST", path + "/approve")
            assert cli("computer", "status", session_id)["state"] == "active"

            subprocess_env = dict(env, MOBILE_USE_TOKEN=credentials["agent_token"])
            with subprocess.Popen([args.binary, "mcp"], env=subprocess_env, text=True,
                                  stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=log) as process:
                try:
                    mcp = MCP(process)
                    names = {tool["name"] for tool in mcp.call("tools/list", {})["tools"]}
                    assert "computer_use" in names
                    for _ in range(6):
                        owner._request("POST", path + "/presence")
                        initial = mcp.computer(session_id, [], tree=True)["observation"]
                        text = next((node for node in initial.get("nodes", [])
                                     if node.get("role", "").endswith("EditText")
                                     and node.get("label") == "Native test input"), None)
                        if initial.get("app_id") == "org.mobileuse.fixture" and text:
                            break
                        time.sleep(.35)
                    else:
                        raise AssertionError("Native fixture field was not visible")
                    frame = {key: initial[key] for key in ("frame_id", "width", "height")}
                    bounds = text["bounds"]
                    owner._request("POST", path + "/presence")
                    acted = mcp.computer(session_id, [
                        {"type": "click", "button": "left", "x": bounds["x"] + bounds["width"] // 2,
                         "y": bounds["y"] + bounds["height"] // 2},
                        {"type": "wait"},
                        {"type": "type", "text": "Hello from mobile-use"},
                    ], frame=frame)
                    assert acted["computer"]["completed"] == 3
                    owner._request("POST", path + "/presence")
                    observed = mcp.computer(session_id, [], tree=True)
                    assert any(node.get("label") == "Hello from mobile-use" for node in observed["observation"]["nodes"])
                finally:
                    process.terminate()
                    process.wait(timeout=10)

            owner._request("POST", path + "/presence")
            driver = ComputerDriver(agent, session_id)
            image = driver.screenshot()
            assert image["image_url"].startswith("data:image/png;base64,iVBORw0KGgo")
            owner._request("POST", path + "/presence")
            driver.keypress({"type": "keypress", "keys": ["BACKSPACE"]})
            owner._request("POST", path + "/presence")
            screenshot = root / "screen.png"
            shot = cli("computer", "run", "--image", str(screenshot), session_id, "-",
                       payload=json.dumps({"actions": [{"type": "screenshot"}], "tree": True}))
            assert screenshot.read_bytes().startswith(b"\x89PNG\r\n\x1a\n")
            assert "image" not in shot["observation"]
            assert any(node.get("label") == "Hello from mobile-us" for node in shot["observation"]["nodes"])
            assert cli("computer", "end", session_id)["state"] == "ended"
            cli("computer", "run", session_id, expected=1)
        finally:
            daemon.terminate()
            daemon.wait(timeout=10)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--binary", type=Path, required=True)
    parser.add_argument("--fixture", type=Path, required=True)
    parser.add_argument("--helper", type=Path, required=True)
    args = parser.parse_args()
    args.binary = args.binary.resolve()

    lines = subprocess.check_output(["adb", "devices"], text=True, timeout=20).splitlines()
    devices = [line.split()[0] for line in lines[1:] if line.endswith("\tdevice")]
    assert len(devices) == 1, "The test requires exactly one connected disposable emulator"
    serial = devices[0]
    assert adb(serial, "shell", "getprop", "ro.kernel.qemu").strip() == b"1"
    adb(serial, "install", "-r", str(args.helper))
    adb(serial, "install", "-r", str(args.fixture))
    adb(serial, "shell", "wm", "dismiss-keyguard")
    adb(serial, "shell", "am", "force-stop", "org.mobileuse.fixture")
    adb(serial, "shell", "am", "start", "-W", "-n", "org.mobileuse.fixture/.BrowserFixtureActivity")

    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        origin = f"http://127.0.0.1:{listener.getsockname()[1]}"
    with tempfile.TemporaryDirectory(prefix="mobile-use-e2e-") as directory:
        verify(args, Path(directory), origin)
    print("Passed approved Android input and final screenshot through CLI, MCP and Python SDK.")


if __name__ == "__main__":
    main()
