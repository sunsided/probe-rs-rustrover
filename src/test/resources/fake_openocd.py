#!/usr/bin/env python3
"""A scripted stand-in for OpenOCD, for the launcher and RTT tests.

It takes OpenOCD's arguments as the plugin passes them and serves the TCL RPC port (commands and replies end with
0x1a) with what the plugin uses: the session token, read_memory/write_memory over a small word-addressed memory, and
RTT with two channels, "Terminal" (text, echoes its input) and "defmt" (three raw bytes).

Scenarios are chosen with -f: `broken.cfg` fails like a missing probe, `stale.cfg` answers with someone else's token.
The word at 0x10 reads 1 when the arguments asked for flashing, so a test can tell a launch from an attach.
"""
import socket
import sys
import threading

args = sys.argv[1:]
commands = [args[i + 1] for i, a in enumerate(args[:-1]) if a == "-c"]
files = [args[i + 1] for i, a in enumerate(args[:-1]) if a == "-f"]


def value(prefix):
    return next((c[len(prefix):] for c in commands if c.startswith(prefix)), None)


print("Open On-Chip Debugger 0.12.0 (fake)", file=sys.stderr, flush=True)
if "broken.cfg" in files:
    print("Error: unable to find a matching CMSIS-DAP device", file=sys.stderr, flush=True)
    sys.exit(1)

token = "someone-else" if "stale.cfg" in files else value("set proberover_session ")
flash = any(c.startswith("program ") for c in commands)
memory = {0x10: 1 if flash else 0, 0x20000000: 0xDEADBEEF}
rtt_starts = 0

CHANNELS = (
    "Channels: up=3, down=1\n"
    "Up-channels:\n"
    "0: Terminal 1024 0\n"
    "1: defmt 1024 0\n"
    "2:  0 0\n"
    "Down-channels:\n"
    "0: Terminal 16 0\n"
)


def serve_rtt(port, channel):
    listener = socket.socket()
    listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    listener.bind(("127.0.0.1", port))
    listener.listen(1)

    def run():
        conn, _ = listener.accept()
        conn.sendall(b"hello from the target\n" if channel == 0 else b"\x01\x02\x03")
        while True:
            data = conn.recv(4096)
            if not data:
                return
            if channel == 0:
                conn.sendall(b"echo: " + data)

    threading.Thread(target=run, daemon=True).start()


def handle(command):
    global rtt_starts
    words = command.replace("{", " ").replace("}", " ").split()
    if command == "set proberover_session":
        return token
    if words[0] == "read_memory":
        address = int(words[1], 16)
        return " ".join(hex(memory.get(address + 4 * i, 0)) for i in range(int(words[3])))
    if words[0] == "write_memory":
        address = int(words[1], 16)
        for i, word in enumerate(words[3:]):
            memory[address + 4 * i] = int(word, 16)
        return ""
    if command.startswith("rtt setup"):
        return ""
    if command == "rtt start":
        rtt_starts += 1
        return ""
    if command == 'capture "rtt channels"':
        # The firmware hasn't set up its control block on the first try.
        return CHANNELS if rtt_starts >= 2 else "rtt: Control block not available\n"
    if command.startswith("rtt server start"):
        serve_rtt(int(words[3]), int(words[4]))
        return ""
    return 'invalid command name "%s"' % words[0]


server = socket.socket()
server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
server.bind(("127.0.0.1", int(value("tcl_port "))))
server.listen(1)
print("Info : Listening on port %s for tcl connections" % value("tcl_port "), file=sys.stderr, flush=True)
while True:
    conn, _ = server.accept()
    pending = b""
    while True:
        data = conn.recv(4096)
        if not data:
            break
        pending += data
        while b"\x1a" in pending:
            command, pending = pending.split(b"\x1a", 1)
            conn.sendall(handle(command.decode()).encode() + b"\x1a")
