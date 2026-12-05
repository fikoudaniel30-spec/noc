#!/usr/bin/env python3
"""Static file server plus a WebSocket-to-TCP bridge for noVNC.

websockify 0.13 resets every request on this platform (Python 3.14), while a
plain http.server serves the same files fine. This replaces websockify with the
smallest thing that works: SimpleHTTPRequestHandler for the static files, and an
RFC 6455 tunnel for the "Upgrade: websocket" request noVNC sends, so the browser
talks VNC to x11vnc over a socket it cannot open itself.

Usage: novnc-proxy.py <web-root> <listen-port> <target-host> <target-port>
"""
import base64
import hashlib
import http.server
import os
import socket
import sys
import threading

GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"


def recv_exact(sock, count):
    buf = b""
    while len(buf) < count:
        chunk = sock.recv(count - len(buf))
        if not chunk:
            raise ConnectionError("closed")
        buf += chunk
    return buf


def read_frame(sock):
    """Returns (opcode, payload) for one client frame, or None when done."""
    header = recv_exact(sock, 2)
    opcode = header[0] & 0x0F
    masked = header[1] & 0x80
    length = header[1] & 0x7F
    if length == 126:
        length = int.from_bytes(recv_exact(sock, 2), "big")
    elif length == 127:
        length = int.from_bytes(recv_exact(sock, 8), "big")
    mask = recv_exact(sock, 4) if masked else None
    payload = recv_exact(sock, length) if length else b""
    if mask:
        payload = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
    return opcode, payload


def send_frame(sock, opcode, payload):
    header = bytes([0x80 | opcode])
    size = len(payload)
    if size < 126:
        header += bytes([size])
    elif size < 65536:
        header += bytes([126]) + size.to_bytes(2, "big")
    else:
        header += bytes([127]) + size.to_bytes(8, "big")
    sock.sendall(header + payload)


class Handler(http.server.SimpleHTTPRequestHandler):
    target = ("127.0.0.1", 5900)

    def log_message(self, fmt, *args):  # keep the log readable
        sys.stderr.write("%s - %s\n" % (self.address_string(), fmt % args))

    def do_GET(self):
        if self.headers.get("Upgrade", "").lower() != "websocket":
            return super().do_GET()

        key = self.headers.get("Sec-WebSocket-Key", "")
        accept = base64.b64encode(hashlib.sha1((key + GUID).encode()).digest()).decode()
        self.send_response(101, "Switching Protocols")
        self.send_header("Upgrade", "websocket")
        self.send_header("Connection", "Upgrade")
        self.send_header("Sec-WebSocket-Accept", accept)
        self.end_headers()
        self.wfile.flush()

        try:
            upstream = socket.create_connection(self.target, timeout=10)
        except OSError as e:
            self.log_message("cannot reach VNC: %s", e)
            return
        client = self.connection
        client.settimeout(None)

        def pump_client():
            try:
                while True:
                    opcode, payload = read_frame(client)
                    if opcode == 0x8:  # close
                        break
                    if opcode == 0x9:  # ping
                        send_frame(client, 0xA, payload)
                        continue
                    if opcode in (0x1, 0x2, 0x0):
                        upstream.sendall(payload)
            except Exception:
                pass
            finally:
                try:
                    upstream.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass

        threading.Thread(target=pump_client, daemon=True).start()
        try:
            while True:
                data = upstream.recv(65536)
                if not data:
                    break
                send_frame(client, 0x2, data)
        except OSError:
            pass
        finally:
            try:
                upstream.close()
            except OSError:
                pass
            try:
                send_frame(client, 0x8, b"")
            except OSError:
                pass


def main():
    if len(sys.argv) != 5:
        print(__doc__)
        return 1
    web_root, port, target_host, target_port = sys.argv[1], int(sys.argv[2]), sys.argv[3], int(sys.argv[4])
    os.chdir(web_root)
    Handler.target = (target_host, target_port)
    http.server.ThreadingHTTPServer.allow_reuse_address = True
    server = http.server.ThreadingHTTPServer(("0.0.0.0", port), Handler)
    print(f"serving {web_root} on :{port}, VNC at {target_host}:{target_port}", flush=True)
    server.serve_forever()
    return 0


if __name__ == "__main__":
    sys.exit(main())
