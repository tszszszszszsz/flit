#!/usr/bin/env python3
"""PTY smoke for the installed `flit` shell.

Evidence level: SIM-HARN only. A PTY is a presentation surface, not a trust
observation: no DEVICE row, no peer-side confirmation and no radio walk is
claimed here. Number-key selection is not exercised because the smoke seeds no
peers; that path stays covered by the in-memory PURE seam tests.
"""

import os
import pty
import re
import select
import subprocess
import sys
import time

FLIT = os.path.expanduser("~/.local/bin/flit")
TIMEOUT = 20.0


def read_until(fd, needles):
    buf = b""
    deadline = time.monotonic() + TIMEOUT
    while time.monotonic() < deadline:
        ready, _, _ = select.select([fd], [], [], 0.2)
        if fd not in ready:
            continue
        try:
            chunk = os.read(fd, 65536)
        except OSError:
            break
        if not chunk:
            break
        buf += chunk
        if all(needle in buf for needle in needles):
            break
    return buf


def main():
    if not hasattr(pty, "openpty") or not hasattr(select, "select"):
        print("SKIP: PTY primitives unavailable")
        return 0
    if not os.path.isfile(FLIT) or not os.access(FLIT, os.X_OK):
        print("FAIL: installed flit launcher not found at " + FLIT)
        return 1

    env = dict(os.environ)
    env["FLIT_TTY"] = "1"
    env["TERM"] = "xterm-256color"
    env.pop("NO_COLOR", None)
    env.pop("FLIT_HARNESS_HOME", None)
    # The launcher gates on JAVA_HOME. Read the repo pin so the smoke works
    # without a caller having sourced env.sh first.
    repo = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    env_sh = os.path.join(repo, "env.sh")
    if not env.get("JAVA_HOME") and os.path.isfile(env_sh):
        with open(env_sh, encoding="utf-8") as handle:
            for line in handle:
                if line.startswith("export JAVA_HOME="):
                    env["JAVA_HOME"] = os.path.expandvars(
                        line.split("=", 1)[1].strip().strip('"')
                    )
                    break
    if env.get("JAVA_HOME"):
        env["PATH"] = os.path.join(env["JAVA_HOME"], "bin") + os.pathsep + env.get("PATH", "")

    master, slave = pty.openpty()
    proc = subprocess.Popen(
        [FLIT], stdin=slave, stdout=slave, stderr=slave, env=env, close_fds=True,
    )
    os.close(slave)

    def stop():
        if proc.poll() is None:
            proc.kill()
        proc.wait()
        os.close(master)

    greeting = read_until(master, [b"help lists commands"])
    if b"\x1b[" not in greeting:
        print("FAIL: interactive greeting emitted no SGR color")
        stop()
        return 1
    print("PASS: interactive greeting carries SGR color")

    prompt = read_until(master, [b"flit> "])
    # A colour reset may follow the prompt text; a line break may not.
    prompt_text = re.sub(rb"\x1b\[[0-9;?]*[A-Za-z]", b"", prompt)
    if not prompt_text.endswith(b"flit> "):
        print("FAIL: prompt was followed by a line break")
        stop()
        return 1
    print("PASS: prompt stays on the current line")

    # Slash menu: open, move with the arrow keys, then submit with CR.
    os.write(master, b"/")
    menu = read_until(master, [b"flit menu:", b"\x1b[30;46m"])
    if b"flit menu:" not in menu:
        print("FAIL: '/' did not open the command menu")
        stop()
        return 1
    print("PASS: '/' opens the command menu")

    def selected(blob):
        hits = re.findall(rb"\x1b\[30;46m([^\x1b]{1,80})\x1b\[0m", blob)
        return hits[-1].strip() if hits else None

    first = selected(menu)
    os.write(master, b"\x1b[B")
    moved = selected(read_until(master, [b"flit menu:", b"\x1b[30;46m"]))
    if first is None or moved is None or moved == first:
        print("FAIL: Down did not move the menu selection")
        stop()
        return 1
    print("PASS: Down moves the menu selection")
    os.write(master, b"\x1b[A")
    back = selected(read_until(master, [b"flit menu:", b"\x1b[30;46m"]))
    if back != first:
        print("FAIL: Up did not restore the menu selection")
        stop()
        return 1
    print("PASS: Up restores the menu selection")
    os.write(master, b"\r")
    accepted = read_until(master, [b"flit> "])
    if b"flit menu:" in accepted:
        print("FAIL: the menu did not close on Enter")
        stop()
        return 1
    print("PASS: Enter submits the selection and closes the menu")

    os.write(master, b"\x15")  # clear the submitted line without another command
    os.write(master, b"help\n")
    index = read_until(master, [b"Commands", b"Operator"])
    if b"Operator" not in index:
        print("FAIL: grouped help did not reach the PTY")
        stop()
        return 1
    print("PASS: grouped help is reachable from a PTY")

    os.write(master, b"exit\n")
    try:
        code = proc.wait(timeout=TIMEOUT)
    except subprocess.TimeoutExpired:
        print("FAIL: exit did not terminate the shell")
        stop()
        return 1
    os.close(master)
    if code != 0:
        print("FAIL: exit status " + str(code))
        return 1
    print("PASS: exit terminates cleanly")

    print("PTY smoke: SIM-HARN only; no DEVICE row; number-key selection not exercised; slash menu is local input handling")
    return 0


if __name__ == "__main__":
    sys.exit(main())
