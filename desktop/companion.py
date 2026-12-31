"""PhoneCam Linux Companion worker for direct mTLS streaming and pairing.

Implements docs/companion-protocol.md v1 using the Python standard library
plus system CLI tools (openssl, ip, avahi-browse, ffmpeg, ffprobe,
ffplay, parec, pacat, pactl).
"""

import hashlib
import hmac
import json
import math
import os
from pathlib import Path
import queue
import re
import secrets
import select
import shutil
import signal
import socket
import ssl
import struct
import subprocess as sp
import sys
import tempfile
import threading
import time

DEFAULT_PORT = 42100
FRAME_HEADER = struct.Struct(">BIQ")
MAX_PAYLOAD = 8 * 1024 * 1024

MSG_CTRL = 1
MSG_VIDEO = 2
MSG_AUDIO = 3
MSG_HEARTBEAT = 4
VALID_MSG_TYPES = frozenset((MSG_CTRL, MSG_VIDEO, MSG_AUDIO, MSG_HEARTBEAT))

HEARTBEAT_INTERVAL = 2.0
STALL_TIMEOUT = 12.0
PAIR_WINDOW_SECONDS = 60

SHAPES = {"720": (1280, 720), "1080": (1920, 1080)}
VALID_MODES = ("preview", "record", "test")
VALID_LENSES = ("front", "back")
VALID_ROTATIONS = ("0", "90", "180", "270")
VALID_MICS = ("phone", "laptop")
VALID_BITRATES = ("4", "8", "12", "16", "24")
VALID_VIEWS = ("embedded", "separate")
VALID_MONITORS = ("off", "meter", "listen")

_HEX64_RE = re.compile(r"^[0-9a-f]{64}$")
_HEX32_RE = re.compile(r"^[0-9a-f]{32}$")
_CODE6_RE = re.compile(r"^[0-9]{6}$")
_DEVICE_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$")
_HOST_LABEL = r"[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
_HOST_RE = re.compile(rf"^{_HOST_LABEL}(?:\.{_HOST_LABEL})*$")
_ENDPOINT_RE = re.compile(rf"^({_HOST_LABEL}(?:\.{_HOST_LABEL})*):([0-9]{{1,5}})$")
_GATEWAY_RE = re.compile(r"^default\s+via\s+(\S+)", re.MULTILINE)
_AVAHI_ESC_RE = re.compile(r"\\([0-9]{3}|\\)")

_UNSET = object()

_SAFE_ERROR_MESSAGES = {
    "unpaired": "Laptop is not paired.",
    "bad_code": "Pairing rejected. Check the 6-digit code and try again.",
    "bad_token": "Pairing rejected. Check the 6-digit code and try again.",
    "bad_code": "Pairing rejected. Check the 6-digit code and try again.",
    "expired": "Pairing window expired.",
    "busy": "Phone camera is already in use.",
    "camera_unavailable": "Phone camera unavailable. Check camera permission.",
    "mic_unavailable": "Phone microphone unavailable. Check microphone permission.",
    "invalid_request": "Phone rejected the request.",
}


class CompanionError(Exception):
    """Expected operational or protocol error safe to show to the user."""


def _clean_text(value, fallback="", max_len=128):
    if not isinstance(value, str):
        return fallback
    cleaned = "".join(ch for ch in value if ch.isprintable()).strip()
    if not cleaned:
        return fallback
    return cleaned[:max_len]


def _default_report(message):
    try:
        print(message, flush=True)
    except BrokenPipeError:
        os.dup2(os.open(os.devnull, os.O_WRONLY), 1)


def _safe_peer_error(reply, secrets_to_scrub=()):
    code = reply.get("code")
    if isinstance(code, str) and code in _SAFE_ERROR_MESSAGES:
        return _SAFE_ERROR_MESSAGES[code]
    if secrets_to_scrub:
        return "Phone rejected the pairing request."
    msg = _clean_text(reply.get("message"), "Phone reported an error.", max_len=200)
    return msg


def _chmod_safe(path, mode):
    os.chmod(path, mode)


def _ensure_dir(path, mode=0o700):
    path = Path(path)
    path.mkdir(parents=True, exist_ok=True, mode=mode)
    _chmod_safe(path, mode)
    return path


def _write_private_file(path, data):
    path = Path(path)
    _ensure_dir(path.parent, 0o700)
    fd, tmp_name = tempfile.mkstemp(prefix=f".{path.name}.", dir=path.parent)
    tmp_path = Path(tmp_name)
    try:
        _chmod_safe(tmp_path, 0o600)
        with os.fdopen(fd, "wb") as handle:
            handle.write(data)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(tmp_path, path)
        _chmod_safe(path, 0o600)
    except BaseException:
        try:
            tmp_path.unlink(missing_ok=True)
        except OSError:
            pass
        raise


def _publish_atomic(session_dir, name, data):
    if not session_dir:
        return False
    base = Path(session_dir)
    target = base / name
    staging = base / f"{name}.tmp"
    try:
        with staging.open("wb") as handle:
            handle.write(data)
        os.replace(staging, target)
        return True
    except OSError:
        try:
            staging.unlink(missing_ok=True)
        except OSError:
            pass
        return False


def _level_db(peak):
    return max(-60, min(0, round(20 * math.log10(max(1, peak) / 32768))))


# ---------------------------------------------------------------------------
# Validation helpers
# ---------------------------------------------------------------------------

def valid_sha256(value):
    return isinstance(value, str) and bool(_HEX64_RE.fullmatch(value))


def valid_device_id(value):
    return isinstance(value, str) and bool(_DEVICE_ID_RE.fullmatch(value))


def valid_port(port):
    return isinstance(port, int) and not isinstance(port, bool) and 1 <= port <= 65535


def valid_ipv4(ip):
    if not isinstance(ip, str) or not ip or len(ip) > 15:
        return False
    parts = ip.split(".")
    if len(parts) != 4:
        return False
    for part in parts:
        if not part or not part.isdigit():
            return False
        if len(part) > 1 and part.startswith("0"):
            return False
        if int(part) > 255:
            return False
    return True


def valid_host(host):
    if not isinstance(host, str) or not host or len(host) > 253:
        return False
    if not _HOST_RE.fullmatch(host):
        return False
    if all(ch.isdigit() or ch == "." for ch in host):
        return valid_ipv4(host)
    return True


def valid_endpoint(endpoint):
    if not isinstance(endpoint, str) or not endpoint or len(endpoint) > 300:
        return False
    match = _ENDPOINT_RE.fullmatch(endpoint)
    if not match:
        return False
    host, port_text = match.groups()
    if len(port_text) > 1 and port_text.startswith("0"):
        return False
    return valid_host(host) and 1 <= int(port_text) <= 65535


def parse_endpoint(endpoint, default_port=DEFAULT_PORT):
    """Parse 'host:port' or bare 'host'/'ip' strictly into (host, port)."""
    if not isinstance(endpoint, str):
        raise CompanionError("Invalid phone address.")
    text = endpoint.strip()
    if not text:
        raise CompanionError("Invalid phone address.")
    if ":" in text:
        if not valid_endpoint(text):
            raise CompanionError("Invalid phone address.")
        host, port_text = text.rsplit(":", 1)
        return host, int(port_text)
    if not valid_host(text) or not valid_port(default_port):
        raise CompanionError("Invalid phone address.")
    return text, default_port


def cert_sha256_der(der_bytes):
    if not isinstance(der_bytes, (bytes, bytearray, memoryview)) or len(der_bytes) == 0:
        raise CompanionError("Invalid certificate data.")
    return hashlib.sha256(der_bytes).hexdigest()


def cert_sha256_pem(cert_pem):
    if not isinstance(cert_pem, str) or "BEGIN CERTIFICATE" not in cert_pem:
        raise CompanionError("Invalid PEM certificate.")
    try:
        der = ssl.PEM_cert_to_DER_cert(cert_pem)
    except (ValueError, TypeError) as exc:
        raise CompanionError("Invalid PEM certificate.") from exc
    return cert_sha256_der(der)


def default_laptop_name():
    return _clean_text(socket.gethostname(), "phonecam-laptop", max_len=64)


# ---------------------------------------------------------------------------
# State & TLS identity
# ---------------------------------------------------------------------------

def state_dir():
    xdg = os.environ.get("XDG_STATE_HOME", "")
    if xdg and os.path.isabs(xdg):
        base = Path(xdg)
    else:
        base = Path.home() / ".local" / "state"
    return base / "phonecam" / "tls"


def ensure_identity(tls_dir=None):
    """Ensure the laptop's ECDSA P-256 identity exists with strict modes.

    Returns (cert_path, key_path, sha256_hex).
    """
    target = _ensure_dir(tls_dir if tls_dir is not None else state_dir(), 0o700)
    cert_path = target / "laptop.crt"
    key_path = target / "laptop.key"

    if cert_path.is_file() and key_path.is_file():
        if cert_path.stat().st_size > 0 and key_path.stat().st_size > 0:
            _chmod_safe(cert_path, 0o600)
            _chmod_safe(key_path, 0o600)
            fp = cert_sha256_pem(cert_path.read_text(encoding="ascii"))
            return cert_path, key_path, fp

    if not shutil.which("openssl"):
        raise CompanionError("Install openssl before pairing.")

    with tempfile.TemporaryDirectory(prefix=".gen-", dir=target) as work:
        _chmod_safe(work, 0o700)
        tmp_key = Path(work) / "laptop.key"
        tmp_cert = Path(work) / "laptop.crt"
        cmd = [
            "openssl", "req", "-x509",
            "-newkey", "ec",
            "-pkeyopt", "ec_paramgen_curve:P-256",
            "-nodes",
            "-keyout", str(tmp_key),
            "-out", str(tmp_cert),
            "-days", "3650",
            "-subj", "/CN=phonecam-laptop",
        ]
        try:
            sp.run(cmd, check=True, stdin=sp.DEVNULL, capture_output=True,
                   text=True, timeout=20)
        except (OSError, sp.SubprocessError) as exc:
            raise CompanionError("Failed to generate TLS identity.") from exc
        _chmod_safe(tmp_key, 0o600)
        _chmod_safe(tmp_cert, 0o600)
        fp = cert_sha256_pem(tmp_cert.read_text(encoding="ascii"))
        os.replace(tmp_key, key_path)
        os.replace(tmp_cert, cert_path)
        _chmod_safe(key_path, 0o600)
        _chmod_safe(cert_path, 0o600)
    return cert_path, key_path, fp


class PairedStore:
    """Atomic 0o600 JSON store of pinned paired phone records."""

    def __init__(self, tls_dir=None):
        self.tls_dir = Path(tls_dir) if tls_dir is not None else state_dir()
        self.path = self.tls_dir / "paired.json"
        self._lock = threading.RLock()
        self._records = {}
        self.load()

    def _validate_record(self, key, rec):
        if not valid_device_id(key) or not isinstance(rec, dict):
            raise CompanionError("Invalid paired device store.")
        device_id = rec.get("device_id")
        sha256 = rec.get("sha256")
        cert_pem = rec.get("cert_pem")
        port = rec.get("port", DEFAULT_PORT)
        last_ips = rec.get("last_ips", [])
        if device_id != key or not valid_sha256(sha256):
            raise CompanionError("Invalid paired device store.")
        actual_fp = cert_sha256_pem(cert_pem)
        if not hmac.compare_digest(actual_fp, sha256):
            raise CompanionError("Paired certificate fingerprint mismatch.")
        if not valid_port(port):
            raise CompanionError("Invalid port in paired device store.")
        if not isinstance(last_ips, list) or not all(valid_host(ip) for ip in last_ips):
            raise CompanionError("Invalid address in paired device store.")
        return {
            "device_id": device_id,
            "name": _clean_text(rec.get("name"), device_id),
            "cert_pem": cert_pem,
            "sha256": sha256,
            "last_ips": list(dict.fromkeys(last_ips))[:10],
            "port": port,
            "paired_at": _clean_text(rec.get("paired_at"), "", max_len=40),
        }

    def load(self):
        with self._lock:
            if not self.path.exists():
                self._records = {}
                return {}
            try:
                raw = json.loads(self.path.read_text(encoding="utf-8"))
            except (OSError, ValueError) as exc:
                raise CompanionError("Could not read paired device store.") from exc
            if not isinstance(raw, dict):
                raise CompanionError("Invalid paired device store.")
            validated = {}
            for key, rec in raw.items():
                validated[key] = self._validate_record(key, rec)
            self._records = validated
            return self._copy_all()

    def save(self):
        with self._lock:
            payload = json.dumps(self._records, indent=2, sort_keys=True) + "\n"
            _write_private_file(self.path, payload.encode("utf-8"))

    def _copy_record(self, rec):
        out = dict(rec)
        out["last_ips"] = list(rec["last_ips"])
        return out

    def _copy_all(self):
        return {k: self._copy_record(v) for k, v in self._records.items()}

    def all(self):
        with self._lock:
            records = list(self._records.values())
            records.sort(key=lambda r: r.get("paired_at", ""), reverse=True)
            return [self._copy_record(r) for r in records]

    def get(self, device_id):
        if not valid_device_id(device_id):
            return None
        with self._lock:
            rec = self._records.get(device_id)
            return self._copy_record(rec) if rec else None

    def primary(self):
        records = self.all()
        return records[0] if records else None

    def upsert(self, device_id, name, cert_pem, sha256, ip=None, port=DEFAULT_PORT):
        if not valid_device_id(device_id):
            raise CompanionError("Invalid device ID.")
        if not valid_sha256(sha256):
            raise CompanionError("Invalid certificate fingerprint.")
        if not valid_port(port):
            raise CompanionError("Invalid port.")
        actual_fp = cert_sha256_pem(cert_pem)
        if not hmac.compare_digest(actual_fp, sha256):
            raise CompanionError("Certificate fingerprint does not match certificate.")
        ips = []
        if ip is not None and ip != "":
            if not valid_host(ip):
                raise CompanionError("Invalid phone address.")
            ips.append(ip)
        with self._lock:
            existing = self._records.get(device_id)
            if existing:
                for old_ip in existing.get("last_ips", []):
                    if old_ip not in ips:
                        ips.append(old_ip)
            rec = {
                "device_id": device_id,
                "name": _clean_text(name, device_id),
                "cert_pem": cert_pem,
                "sha256": sha256,
                "last_ips": ips[:10],
                "port": port,
                "paired_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            }
            self._records[device_id] = rec
            self.save()
            return self._copy_record(rec)

    def remove(self, device_id):
        if not valid_device_id(device_id):
            return False
        with self._lock:
            if device_id not in self._records:
                return False
            del self._records[device_id]
            self.save()
            return True

    def record_ip(self, device_id, ip, port=DEFAULT_PORT):
        if not valid_host(ip):
            raise CompanionError("Invalid phone address.")
        if not valid_port(port):
            raise CompanionError("Invalid port.")
        with self._lock:
            rec = self._records.get(device_id)
            if rec is None:
                raise CompanionError("Device is not paired.")
            ips = [ip] + [old for old in rec["last_ips"] if old != ip]
            rec["last_ips"] = ips[:10]
            rec["port"] = port
            self.save()
            return self._copy_record(rec)


# ---------------------------------------------------------------------------
# Discovery
# ---------------------------------------------------------------------------

def parse_default_gateway(output):
    if not isinstance(output, str):
        return None
    for match in _GATEWAY_RE.finditer(output):
        ip = match.group(1)
        if valid_ipv4(ip):
            return ip
    return None


def default_gateway(timeout=3.0):
    if not shutil.which("ip"):
        return None
    try:
        proc = sp.run(
            ["ip", "-4", "route", "show", "default"],
            check=False, stdin=sp.DEVNULL, capture_output=True, text=True, timeout=timeout,
        )
    except (OSError, sp.SubprocessError):
        return None
    if proc.returncode != 0:
        return None
    return parse_default_gateway(proc.stdout)


def _unescape_avahi(text):
    def repl(match):
        token = match.group(1)
        if token == "\\":
            return "\\"
        try:
            code = int(token)
        except ValueError:
            return match.group(0)
        return chr(code) if 0 <= code <= 255 else match.group(0)
    return _AVAHI_ESC_RE.sub(repl, text)


def parse_avahi_output(output):
    if not isinstance(output, str):
        return []
    found = []
    seen = set()
    for line in output.splitlines():
        if not line.startswith("=;"):
            continue
        parts = line.split(";")
        if len(parts) < 9:
            continue
        if parts[2] != "IPv4" or parts[4] != "_phonecam._tcp":
            continue
        name = _clean_text(_unescape_avahi(parts[3]), "PhoneCam")
        host = _clean_text(_unescape_avahi(parts[6]), "")
        ip = parts[7].strip()
        port_text = parts[8].strip()
        if not valid_ipv4(ip):
            continue
        if not port_text.isdigit() or (len(port_text) > 1 and port_text.startswith("0")):
            continue
        port = int(port_text)
        if not valid_port(port):
            continue
        key = (ip, port)
        if key in seen:
            continue
        seen.add(key)
        found.append({"name": name, "host": host, "ip": ip, "port": port})
    return found


def mdns_discover(timeout=2.5):
    if not shutil.which("avahi-browse"):
        return []
    try:
        proc = sp.run(
            ["avahi-browse", "-rpt", "_phonecam._tcp"],
            check=False, stdin=sp.DEVNULL, capture_output=True, text=True, timeout=timeout,
        )
        return parse_avahi_output(proc.stdout)
    except sp.TimeoutExpired as exc:
        out = exc.stdout if isinstance(exc.stdout, str) else ""
        return parse_avahi_output(out)
    except (OSError, sp.SubprocessError):
        return []


def candidate_endpoints(store, explicit="", default_port=DEFAULT_PORT,
                        gateway=_UNSET, mdns=_UNSET):
    """Return ordered, deduplicated list of (ip, port, source)."""
    candidates = []
    seen = set()

    def add(host, port, source):
        key = (host, port)
        if key not in seen:
            seen.add(key)
            candidates.append((host, port, source))

    if explicit:
        host, port = parse_endpoint(explicit, default_port=default_port)
        add(host, port, "explicit")
        # Short-circuit explicit connections when callers did not supply explicit discovery fixtures.
        if gateway is _UNSET and mdns is _UNSET:
            return candidates

    primary = store.primary() if store is not None else None
    gw_port = default_port
    if default_port == DEFAULT_PORT and primary is not None:
        gw_port = primary["port"]

    gw = default_gateway() if gateway is _UNSET else gateway
    if gw and valid_ipv4(gw):
        add(gw, gw_port, "gateway")

    # Prefer last verified cached addresses before slower mDNS discovery in auto mode.
    if store is not None and mdns is _UNSET:
        for rec in store.all():
            rec_port = rec["port"]
            for ip in rec.get("last_ips", []):
                if valid_host(ip):
                    add(ip, rec_port, "cached")

    discovered = mdns_discover() if mdns is _UNSET else (mdns or [])
    for item in discovered:
        ip = item.get("ip")
        port = item.get("port")
        if valid_ipv4(ip) and valid_port(port):
            add(ip, port, "mdns")

    if store is not None and mdns is not _UNSET:
        for rec in store.all():
            rec_port = rec["port"]
            for ip in rec.get("last_ips", []):
                if valid_host(ip):
                    add(ip, rec_port, "cached")

    return candidates


# ---------------------------------------------------------------------------
# Framing helpers
# ---------------------------------------------------------------------------

def _recv_exact(sock, length):
    if length == 0:
        return b""
    buf = bytearray(length)
    view = memoryview(buf)
    pos = 0
    while pos < length:
        nread = sock.recv_into(view[pos:], length - pos)
        if nread == 0:
            if pos == 0:
                raise EOFError("Connection closed.")
            raise EOFError("Truncated frame.")
        pos += nread
    return bytes(buf)


def send_frame(sock, msg_type, payload=b"", pts_us=0):
    if msg_type not in VALID_MSG_TYPES:
        raise CompanionError(f"Unknown frame type: {msg_type}")
    if isinstance(payload, (bytearray, memoryview)):
        data = bytes(payload)
    elif isinstance(payload, bytes):
        data = payload
    else:
        raise CompanionError("Frame payload must be bytes.")
    if msg_type == MSG_HEARTBEAT and data:
        raise CompanionError("Heartbeat frame must be empty.")
    if len(data) > MAX_PAYLOAD:
        raise CompanionError("Frame payload exceeds maximum size.")
    if not isinstance(pts_us, int) or isinstance(pts_us, bool) or not 0 <= pts_us <= 0xFFFFFFFFFFFFFFFF:
        raise CompanionError("Invalid frame timestamp.")
    header = FRAME_HEADER.pack(msg_type, len(data), pts_us)
    if len(data) <= 65536:
        sock.sendall(header + data)
    else:
        sock.sendall(header)
        sock.sendall(data)


def recv_frame(sock):
    header = _recv_exact(sock, FRAME_HEADER.size)
    msg_type, payload_len, pts_us = FRAME_HEADER.unpack(header)
    if msg_type not in VALID_MSG_TYPES:
        raise CompanionError(f"Unknown frame type: {msg_type}")
    if payload_len > MAX_PAYLOAD:
        raise CompanionError("Frame payload exceeds maximum size.")
    if msg_type == MSG_HEARTBEAT and payload_len != 0:
        raise CompanionError("Heartbeat frame must be empty.")
    payload = _recv_exact(sock, payload_len)
    return msg_type, pts_us, payload


def send_ctrl(sock, obj):
    if not isinstance(obj, dict):
        raise CompanionError("Control message must be a JSON object.")
    data = json.dumps(obj, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    send_frame(sock, MSG_CTRL, data, 0)


def parse_ctrl(payload):
    if not isinstance(payload, (bytes, bytearray, memoryview)):
        raise CompanionError("Invalid control message.")
    try:
        obj = json.loads(bytes(payload).decode("utf-8"))
    except (UnicodeDecodeError, ValueError) as exc:
        raise CompanionError("Invalid control message.") from None
    if not isinstance(obj, dict):
        raise CompanionError("Invalid control message.")
    return obj


# ---------------------------------------------------------------------------
# TLS socket helpers
# ---------------------------------------------------------------------------

def make_client_context(cert_path, key_path, peer_cert_pem=None):
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.check_hostname = False
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(certfile=str(cert_path), keyfile=str(key_path))
    if peer_cert_pem is not None:
        if not isinstance(peer_cert_pem, str) or "BEGIN CERTIFICATE" not in peer_cert_pem:
            raise CompanionError("Invalid pinned peer certificate.")
        ctx.verify_mode = ssl.CERT_REQUIRED
        ctx.load_verify_locations(cadata=peer_cert_pem)
    else:
        ctx.verify_mode = ssl.CERT_NONE
    return ctx


def _connect_tls(ctx, ip, port, timeout):
    if not valid_host(ip) or not valid_port(port):
        raise CompanionError("Invalid phone address.")
    raw_sock = None
    ssock = None
    try:
        raw_sock = socket.create_connection((ip, port), timeout=timeout)
        try:
            raw_sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except OSError:
            pass
        try:
            raw_sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 65536)
        except OSError:
            pass
        ssock = ctx.wrap_socket(raw_sock, server_hostname=None)
        ssock.settimeout(timeout)
        return ssock
    except ssl.SSLCertVerificationError:
        if ssock is not None:
            ssock.close()
        elif raw_sock is not None:
            raw_sock.close()
        raise CompanionError("Server certificate does not match paired phone.") from None
    except (ssl.SSLError, OSError) as exc:
        if ssock is not None:
            ssock.close()
        elif raw_sock is not None:
            raw_sock.close()
        raise CompanionError(f"Could not connect to {ip}:{port}.") from exc


def _recv_ctrl_until(sock, deadline, secrets_to_scrub=()):
    while True:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise CompanionError("Timed out waiting for phone response.")
        if sock.pending() == 0:
            readable, _, _ = select.select([sock], [], [], min(remaining, 0.25))
            if not readable:
                continue
        sock.settimeout(max(0.5, min(remaining, 5.0)))
        msg_type, _pts, payload = recv_frame(sock)
        if msg_type == MSG_HEARTBEAT:
            continue
        if msg_type != MSG_CTRL:
            raise CompanionError("Unexpected message from phone during handshake.")
        return parse_ctrl(payload)


def pair_with_phone(tls_dir, store, ip, port=DEFAULT_PORT, code=None,
                    laptop_name=None, timeout=10.0):
    """Pair with a phone over TLS using the 6-digit PIN code shown on the phone."""
    if not isinstance(code, str) or not _CODE6_RE.fullmatch(code):
        raise CompanionError("Pairing code must be 6 digits.")
    if not valid_host(ip) or not valid_port(port):
        raise CompanionError("Invalid phone address.")

    cert_path, key_path, laptop_fp = ensure_identity(tls_dir)
    device_id = laptop_fp[:16]
    name = _clean_text(laptop_name, default_laptop_name(), max_len=64)
    ctx = make_client_context(cert_path, key_path, peer_cert_pem=None)

    ssock = _connect_tls(ctx, ip, port, timeout)
    try:
        peer_der = ssock.getpeercert(binary_form=True)
        if not peer_der:
            raise CompanionError("Phone did not present a TLS certificate.")
        actual_fp = cert_sha256_der(peer_der)

        send_ctrl(ssock, {
            "type": "pair_code",
            "v": 1,
            "code": code,
            "device_id": device_id,
            "name": name,
        })

        reply = _recv_ctrl_until(
            ssock, time.monotonic() + timeout,
            secrets_to_scrub=(code,),
        )
        rtype = reply.get("type")
        if rtype == "error":
            raise CompanionError(_safe_peer_error(reply, secrets_to_scrub=(code,)))
        if rtype != "pair_ok":
            raise CompanionError("Pairing failed: unexpected response from phone.")

        phone_fp = reply.get("phone_fp")
        if not valid_sha256(phone_fp) or not hmac.compare_digest(phone_fp, actual_fp):
            raise CompanionError("Phone certificate fingerprint mismatch.")

        phone_id = reply.get("device_id") or actual_fp[:16]
        if not valid_device_id(phone_id):
            raise CompanionError("Phone returned an invalid device ID.")
        phone_name = _clean_text(reply.get("name"), phone_id)
        peer_pem = ssl.DER_cert_to_PEM_cert(peer_der)
        return store.upsert(phone_id, phone_name, peer_pem, actual_fp, ip=ip, port=port)
    except CompanionError:
        raise
    except (EOFError, ssl.SSLError, OSError):
        raise CompanionError("Pairing connection closed before completion.") from None
    finally:
        try:
            ssock.close()
        except OSError:
            pass


def connect_paired(tls_dir, store, ip, port=DEFAULT_PORT, device_id=None,
                   laptop_name=None, timeout=8.0, persist_ip=True):
    """Connect to a paired phone with strict mTLS certificate pinning."""
    if not valid_host(ip) or not valid_port(port):
        raise CompanionError("Invalid phone address.")
    record = store.get(device_id) if device_id is not None else store.primary()
    if record is None:
        raise CompanionError("No paired phone found. Pair your phone first.")

    cert_path, key_path, laptop_fp = ensure_identity(tls_dir)
    name = _clean_text(laptop_name, default_laptop_name(), max_len=64)
    ctx = make_client_context(cert_path, key_path, peer_cert_pem=record["cert_pem"])

    ssock = _connect_tls(ctx, ip, port, timeout)
    try:
        peer_der = ssock.getpeercert(binary_form=True)
        if not peer_der:
            raise CompanionError("Phone did not present a TLS certificate.")
        actual_fp = cert_sha256_der(peer_der)
        if not hmac.compare_digest(actual_fp, record["sha256"]):
            raise CompanionError("Server certificate does not match paired phone.")

        send_ctrl(ssock, {
            "type": "hello",
            "v": 1,
            "role": "laptop",
            "device_id": laptop_fp[:16],
            "name": name,
        })
        reply = _recv_ctrl_until(ssock, time.monotonic() + timeout)
        rtype = reply.get("type")
        if rtype == "error":
            raise CompanionError(_safe_peer_error(reply))
        if rtype != "hello_ok":
            raise CompanionError("Unexpected handshake response from phone.")
        reply_id = reply.get("device_id")
        if reply_id is not None and reply_id != record["device_id"]:
            raise CompanionError("Phone device ID does not match paired record.")
        updated = store.record_ip(record["device_id"], ip, port) if persist_ip else record
        return ssock, updated, reply
    except CompanionError:
        try:
            ssock.close()
        except OSError:
            pass
        raise
    except (EOFError, ssl.SSLError, OSError):
        try:
            ssock.close()
        except OSError:
            pass
        raise CompanionError("Phone closed connection during handshake.") from None
    except BaseException:
        try:
            ssock.close()
        except OSError:
            pass
        raise


def unpair(store, device_id=None):
    """Remove a paired phone pin from the store. Returns True if removed."""
    if device_id is not None:
        return store.remove(device_id)
    primary = store.primary()
    if primary is None:
        return False
    return store.remove(primary["device_id"])


def is_h264_keyframe(payload):
    """Return True if Annex-B H.264 payload contains an IDR slice (5) or SPS (7) NAL."""
    if not isinstance(payload, (bytes, bytearray, memoryview)):
        return False
    buf = bytes(payload) if not isinstance(payload, bytes) else payload
    n = len(buf)
    pos = 0
    while pos + 3 < n:
        idx = buf.find(b"\x00\x00\x01", pos)
        if idx == -1 or idx + 3 >= n:
            return False
        nal_type = buf[idx + 3] & 0x1F
        if nal_type in (5, 7):
            return True
        pos = idx + 4
    return False


def is_hevc_keyframe(payload):
    """Return True if Annex-B HEVC payload contains an IRAP slice (16..21) or VPS (32) NAL."""
    if not isinstance(payload, (bytes, bytearray, memoryview)):
        return False
    buf = bytes(payload) if not isinstance(payload, bytes) else payload
    n = len(buf)
    pos = 0
    while pos + 3 < n:
        idx = buf.find(b"\x00\x00\x01", pos)
        if idx == -1 or idx + 3 >= n:
            return False
        nal_type = (buf[idx + 3] >> 1) & 0x3F
        if 16 <= nal_type <= 21 or nal_type == 32:
            return True
        pos = idx + 4
    return False


def is_video_keyframe(payload, codec="h264"):
    return is_hevc_keyframe(payload) if codec == "hevc" else is_h264_keyframe(payload)


STUDIO_LOOK_PRESETS = (
    "natural",
    "clean",
    "soft_skin",
    "warm",
    "cinema",
    "bw",
    "balanced",
)

_CONTROL_CMDS = frozenset((
    "set_zoom",
    "set_torch",
    "set_exposure",
    "set_focus",
    "set_mirror",
    "set_rotation",
    "set_auto_rotate",
    "set_lock",
    "set_look",
    "request_keyframe",
))

_LOOK_LIMITS = {
    "intensity": (0.0, 1.0),
    "brightness": (-0.25, 0.25),
    "warmth": (-0.30, 0.30),
    "vignette": (0.0, 0.60),
}


def _finite_number(val):
    return (isinstance(val, (int, float)) and not isinstance(val, bool)
            and math.isfinite(val))


def send_control_cmd(sock, cmd_type, **fields):
    """Validate and send an optional live camera-control CTRL_JSON command."""
    if sock is None:
        raise CompanionError("Control socket is not connected.")
    if not isinstance(cmd_type, str) or cmd_type not in _CONTROL_CMDS:
        raise CompanionError("Unsupported control command.")

    if cmd_type == "set_zoom":
        if set(fields) != {"ratio"}:
            raise CompanionError("set_zoom requires ratio.")
        ratio = fields["ratio"]
        if not _finite_number(ratio) or not 0.5 <= ratio <= 20.0:
            raise CompanionError("Invalid zoom ratio.")
        payload = {"type": "set_zoom", "ratio": float(ratio)}
    elif cmd_type == "set_torch":
        if set(fields) != {"enabled"} or not isinstance(fields["enabled"], bool):
            raise CompanionError("set_torch requires boolean enabled.")
        payload = {"type": "set_torch", "enabled": fields["enabled"]}
    elif cmd_type == "set_exposure":
        if set(fields) != {"ev"}:
            raise CompanionError("set_exposure requires integer ev.")
        ev = fields["ev"]
        if not isinstance(ev, int) or isinstance(ev, bool) or not -24 <= ev <= 24:
            raise CompanionError("Invalid exposure value.")
        payload = {"type": "set_exposure", "ev": ev}
    elif cmd_type == "set_focus":
        if fields == {"reset": True}:
            payload = {"type": "set_focus", "reset": True}
        elif set(fields) == {"x", "y"}:
            fx, fy = fields["x"], fields["y"]
            if (not _finite_number(fx) or not _finite_number(fy)
                    or not 0.0 <= fx <= 1.0 or not 0.0 <= fy <= 1.0):
                raise CompanionError("Invalid focus point.")
            payload = {"type": "set_focus", "x": round(float(fx), 4), "y": round(float(fy), 4)}
        else:
            raise CompanionError("set_focus requires x and y in [0, 1] or reset=True.")
    elif cmd_type == "set_mirror":
        if set(fields) != {"enabled"} or not isinstance(fields["enabled"], bool):
            raise CompanionError("set_mirror requires boolean enabled.")
        payload = {"type": "set_mirror", "enabled": fields["enabled"]}
    elif cmd_type == "set_rotation":
        if set(fields) != {"rotation"}:
            raise CompanionError("set_rotation requires integer rotation.")
        rot = fields["rotation"]
        if type(rot) is not int or rot not in (0, 90, 180, 270):
            raise CompanionError("Invalid rotation angle.")
        payload = {"type": "set_rotation", "rotation": rot}
    elif cmd_type == "set_auto_rotate":
        if set(fields) != {"enabled"} or not isinstance(fields["enabled"], bool):
            raise CompanionError("set_auto_rotate requires boolean enabled.")
        payload = {"type": "set_auto_rotate", "enabled": fields["enabled"]}
    elif cmd_type == "set_lock":
        if set(fields) != {"locked"} or not isinstance(fields["locked"], bool):
            raise CompanionError("set_lock requires boolean locked.")
        payload = {"type": "set_lock", "locked": fields["locked"]}
    elif cmd_type == "set_look":
        allowed = {"preset", *_LOOK_LIMITS.keys()}
        if not fields or not set(fields) <= allowed:
            raise CompanionError("set_look requires valid Studio Look parameters.")
        payload = {"type": "set_look"}
        if "preset" in fields:
            preset = fields["preset"]
            if not isinstance(preset, str) or preset not in STUDIO_LOOK_PRESETS:
                raise CompanionError("Invalid Studio Look preset.")
            payload["preset"] = preset
        for key, (lo, hi) in _LOOK_LIMITS.items():
            if key in fields:
                val = fields[key]
                if not _finite_number(val) or not lo <= val <= hi:
                    raise CompanionError(f"Invalid Studio Look {key}.")
                payload[key] = round(float(val), 4)
    else:  # request_keyframe
        if fields:
            raise CompanionError("request_keyframe does not accept fields.")
        payload = {"type": "request_keyframe"}

    send_ctrl(sock, payload)


def _parse_camera_state(raw):
    """Validate and extract bounded camera capabilities and live control values."""
    if not isinstance(raw, dict):
        return {}
    out = {}
    src = raw.get("source")
    if isinstance(src, str) and src in ("caps", "phone", "ack"):
        out["source"] = src

    for key, lo, hi in (
        ("min_zoom", 0.25, 20.0),
        ("max_zoom", 0.25, 20.0),
        ("zoom", 0.25, 20.0),
    ):
        val = raw.get(key)
        if _finite_number(val) and lo <= val <= hi:
            out[key] = round(float(val), 3)
    if "min_zoom" in out and "max_zoom" in out and out["max_zoom"] < out["min_zoom"]:
        out["max_zoom"] = out["min_zoom"]
    if "zoom" in out and "min_zoom" in out and "max_zoom" in out:
        out["zoom"] = max(out["min_zoom"], min(out["max_zoom"], out["zoom"]))

    for key in ("exposure_min", "exposure_max"):
        val = raw.get(key)
        if type(val) is int and -24 <= val <= 24:
            out[key] = val
    if "exposure_min" in out and "exposure_max" in out and out["exposure_max"] < out["exposure_min"]:
        out["exposure_max"] = out["exposure_min"]
    ev = raw.get("exposure_ev")
    if type(ev) is int and -1000 <= ev <= 1000:
        if "exposure_min" in out and "exposure_max" in out:
            out["exposure_ev"] = max(out["exposure_min"], min(out["exposure_max"], ev))
        elif -24 <= ev <= 24:
            out["exposure_ev"] = ev

    step = raw.get("exposure_step")
    if _finite_number(step) and 0.01 <= step <= 2.0:
        out["exposure_step"] = round(float(step), 4)

    for key in ("torch_supported", "torch", "focus_supported", "ae_af_locked", "mirror_front", "auto_rotate"):
        val = raw.get(key)
        if isinstance(val, bool):
            out[key] = val
    for key in ("rotation", "requested_rotation"):
        val = raw.get(key)
        if type(val) is int and val in (0, 90, 180, 270):
            out[key] = val
    if out.get("torch_supported") is False and "torch" in out:
        out["torch"] = False

    look_raw = raw.get("look")
    if isinstance(look_raw, dict):
        look = {}
        preset = look_raw.get("preset")
        if isinstance(preset, str) and preset in STUDIO_LOOK_PRESETS:
            look["preset"] = preset
        for key, (lo, hi) in _LOOK_LIMITS.items():
            val = look_raw.get(key)
            if _finite_number(val) and lo <= val <= hi:
                look[key] = round(float(val), 3)
        if look:
            out["look"] = look
    return out


class _StdinCommandReader:
    """Incrementally reads newline-delimited JSON commands from stdin.

    EOF requests stop. Valid JSON control commands are returned as dicts.
    {"type":"stop"} or legacy non-JSON input also requests stop so existing
    callers that write arbitrary bytes or close stdin continue working.
    """

    def __init__(self, fd=0, max_buf=65536):
        self._fd = fd
        self._max_buf = max_buf
        self._buf = bytearray()

    def poll(self):
        """Read available bytes without blocking. Returns (stop_requested, commands)."""
        try:
            chunk = os.read(self._fd, 4096)
        except BlockingIOError:
            return False, []
        except OSError:
            return True, []
        if not chunk:
            # Flush any final buffered line on EOF before stopping.
            cmds = self._drain_lines(final=True)
            return True, cmds
        self._buf.extend(chunk)
        if len(self._buf) > self._max_buf:
            self._buf.clear()
            return True, []
        return self._process_lines(final=False)

    def _drain_lines(self, final=False):
        stop, cmds = self._process_lines(final=final)
        return [] if stop else cmds

    def _process_lines(self, final=False):
        commands = []
        stop = False
        while True:
            nl = self._buf.find(b"\n")
            if nl == -1:
                if final and self._buf:
                    raw_line = bytes(self._buf)
                    self._buf.clear()
                else:
                    break
            else:
                raw_line = bytes(self._buf[:nl])
                del self._buf[:nl + 1]
            text = raw_line.strip()
            if not text:
                continue
            if not text.startswith(b"{"):
                stop = True
                continue
            try:
                obj = json.loads(text.decode("utf-8"))
            except (UnicodeDecodeError, ValueError):
                stop = True
                continue
            if not isinstance(obj, dict):
                stop = True
                continue
            if obj.get("type") == "stop":
                stop = True
                continue
            commands.append(obj)
        return stop, commands


class _ControlDispatcher:
    """Coalesces and throttles live camera controls sent over the mTLS TCP socket."""

    _COALESCED = frozenset(("set_zoom", "set_exposure", "set_look"))

    def __init__(self, sock, enabled, emit, session_dir=None, min_interval=0.033):
        self._sock = sock
        self._enabled = bool(enabled)
        self._emit = emit
        self._session_dir = session_dir
        self._min_interval = min_interval
        self._pending = {}
        self._last_sent = {}
        self._recent_local = {}
        self._warned_unsupported = False

    def submit(self, msg):
        cmd_type = msg.get("type")
        if not isinstance(cmd_type, str) or cmd_type not in _CONTROL_CMDS:
            return
        if not self._enabled:
            if not self._warned_unsupported:
                self._warned_unsupported = True
                self._emit("warn camera Live camera controls require an updated PhoneCam Companion app.")
            return
        fields = {k: v for k, v in msg.items() if k != "type"}
        if cmd_type in self._COALESCED:
            if cmd_type == "set_look" and "set_look" in self._pending:
                merged = dict(self._pending["set_look"])
                merged.update(fields)
                self._pending["set_look"] = merged
            else:
                self._pending[cmd_type] = fields
            self.flush(force=False)
        else:
            self._send_one(cmd_type, fields)

    def _send_one(self, cmd_type, fields):
        now = time.monotonic()
        try:
            send_control_cmd(self._sock, cmd_type, **fields)
            self._last_sent[cmd_type] = now
            self._recent_local[cmd_type] = now
        except CompanionError as exc:
            self._emit(f"warn camera Ignored camera control: {exc}")

    def flush(self, force=False):
        if not self._pending:
            return
        now = time.monotonic()
        for cmd_type in list(self._pending.keys()):
            elapsed = now - self._last_sent.get(cmd_type, 0.0)
            if force or elapsed >= self._min_interval:
                fields = self._pending.pop(cmd_type)
                self._send_one(cmd_type, fields)

    def next_wait(self, default_wait):
        if not self._pending:
            return default_wait
        now = time.monotonic()
        soonest = default_wait
        for cmd_type in self._pending:
            rem = self._min_interval - (now - self._last_sent.get(cmd_type, 0.0))
            if rem < soonest:
                soonest = max(0.005, rem)
        return soonest

    def handle_peer_state(self, raw_state, is_ack=False, cmd=None):
        parsed = _parse_camera_state(raw_state)
        if not parsed:
            return
        # Always persist latest full state snapshot for inspection.
        if self._session_dir:
            _publish_atomic(
                self._session_dir,
                "camera_state",
                json.dumps(parsed, separators=(",", ":"), sort_keys=True).encode("utf-8"),
            )
        # Skip ack echoes for coalesced slider commands while actively dragging to avoid thumb bounce.
        if (is_ack or parsed.get("source") == "ack") and (cmd is None or cmd in self._COALESCED):
            now = time.monotonic()
            active_drag = (
                (cmd in self._pending)
                or (cmd is not None and (now - self._recent_local.get(cmd, 0.0)) < 0.25)
                or (cmd is None and (bool(self._pending) or any((now - ts) < 0.25 for ts in self._recent_local.values())))
            )
            if active_drag:
                return
        self._emit("cam_state " + json.dumps(parsed, separators=(",", ":"), sort_keys=True))


def _parse_stats_ctrl(ctrl):
    """Extract bounded numeric telemetry fields from an optional stats CTRL_JSON."""
    if not isinstance(ctrl, dict) or ctrl.get("type") != "stats":
        return {}
    out = {}
    fps = ctrl.get("fps")
    if (isinstance(fps, (int, float)) and not isinstance(fps, bool)
            and math.isfinite(fps) and 0 <= fps <= 240):
        out["fps"] = round(float(fps), 2)
    dropped = ctrl.get("dropped")
    if isinstance(dropped, int) and not isinstance(dropped, bool) and 0 <= dropped <= 1_000_000_000:
        out["dropped"] = dropped
    battery = ctrl.get("battery")
    if (isinstance(battery, (int, float)) and not isinstance(battery, bool)
            and math.isfinite(battery) and 0 <= battery <= 100):
        out["battery"] = round(float(battery), 1)
    temp_c = ctrl.get("temp_c")
    if (isinstance(temp_c, (int, float)) and not isinstance(temp_c, bool)
            and math.isfinite(temp_c) and -50 <= temp_c <= 150):
        out["temp_c"] = round(float(temp_c), 1)
    rtt = ctrl.get("rtt_ms")
    if type(rtt) is int and 0 <= rtt <= 60_000:
        out["rtt_ms"] = rtt
    return out


# ---------------------------------------------------------------------------
# Media pipeline helpers
# ---------------------------------------------------------------------------

def valid_v4l2_device(path):
    return isinstance(path, str) and bool(re.fullmatch(r"/dev/video[0-9]+", path))


def valid_vdev_dir(path):
    return isinstance(path, str) and bool(re.fullmatch(r"/dev/shm/phonecam-vdev-[A-Za-z0-9_-]+", path))


def load_vdev_meta(vdev_dir):
    """Return (width, height) from virtual_devices.py meta.json, falling back to 1920x1080."""
    try:
        meta = json.loads((Path(vdev_dir) / "meta.json").read_text(encoding="utf-8"))
        w = int(meta.get("width", 1920))
        h = int(meta.get("height", 1080))
        if 160 <= w <= 3840 and 120 <= h <= 2160 and w % 2 == 0 and h % 2 == 0:
            return w, h
    except (OSError, ValueError, TypeError):
        pass
    return 1920, 1080


def build_v4l2_ffmpeg_cmd(codec="h264", width=0, height=0, v4l2_device=""):
    """Build low-latency ffmpeg command writing decoded YUYV422 into v4l2loopback."""
    if not valid_v4l2_device(v4l2_device):
        raise CompanionError("Invalid virtual camera device.")
    fmt = "hevc" if codec == "hevc" else "h264"
    cmd = [
        "ffmpeg", "-nostdin", "-loglevel", "error",
        "-flags", "low_delay",
        "-probesize", "32768",
        "-analyzeduration", "0",
        "-avioflags", "direct",
        "-threads", "2",
        "-f", fmt, "-i", "pipe:0",
    ]
    if width > 0 and height > 0:
        cmd += ["-vf", f"scale={width}:{height}:flags=fast_bilinear"]
    cmd += ["-fps_mode", "passthrough", "-f", "v4l2", "-pix_fmt", "yuyv422", v4l2_device]
    return cmd


def build_vcam_sock_ffmpeg_cmd(codec="h264", dst_w=1920, dst_h=1080):
    """Build low-latency ffmpeg command writing padded YUYV422 frames to pipe:1."""
    fmt = "hevc" if codec == "hevc" else "h264"
    vf = (
        f"scale={dst_w}:{dst_h}:force_original_aspect_ratio=decrease:flags=fast_bilinear,"
        f"pad={dst_w}:{dst_h}:(ow-iw)/2:(oh-ih)/2:color=0x111110"
    )
    return [
        "ffmpeg", "-nostdin", "-loglevel", "error",
        "-flags", "low_delay",
        "-probesize", "32768",
        "-analyzeduration", "0",
        "-avioflags", "direct",
        "-threads", "2",
        "-f", fmt, "-i", "pipe:0",
        "-vf", vf,
        "-fps_mode", "passthrough",
        "-flush_packets", "1",
        "-f", "rawvideo", "-pix_fmt", "yuyv422", "pipe:1",
    ]


class _VdevSocketFeeder:
    """Best-effort async Unix-socket writer for PhoneCam's virtual devices hub."""

    def __init__(self, sock_path, maxsize=12):
        self._sock_path = str(sock_path)
        self._q = queue.Queue(maxsize=maxsize)
        self._closed = False
        self._sock = None
        self._thread = threading.Thread(target=self._run, daemon=True)
        self._thread.start()

    def put(self, data):
        if self._closed or not data:
            return
        try:
            self._q.put_nowait(data)
        except queue.Full:
            try:
                self._q.get_nowait()
            except queue.Empty:
                pass
            try:
                self._q.put_nowait(data)
            except queue.Full:
                pass

    def _connect(self):
        if self._sock is not None:
            return self._sock
        try:
            s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            s.settimeout(0.5)
            s.connect(self._sock_path)
            self._sock = s
            return s
        except OSError:
            return None

    def _drop_sock(self):
        if self._sock is not None:
            try:
                self._sock.close()
            except OSError:
                pass
            self._sock = None

    def _run(self):
        while not self._closed:
            try:
                item = self._q.get(timeout=0.1)
            except queue.Empty:
                continue
            if item is None:
                break
            sock = self._connect()
            if sock is None:
                continue
            try:
                sock.sendall(item)
            except OSError:
                self._drop_sock()
        self._drop_sock()

    def close(self, timeout=1.0):
        self._closed = True
        try:
            self._q.put_nowait(None)
        except queue.Full:
            pass
        self._thread.join(timeout=timeout)
        self._drop_sock()


def build_preview_ffmpeg_cmd(codec="h264", width=0, height=0):
    """Build low-latency ffmpeg command for embedded RGBA preview."""
    fmt = "hevc" if codec == "hevc" else "h264"
    cmd = [
        "ffmpeg", "-nostdin", "-loglevel", "error",
        "-flags", "low_delay",
        "-probesize", "32768",
        "-analyzeduration", "0",
        "-avioflags", "direct",
        "-threads", "2",
        "-f", fmt, "-i", "pipe:0",
    ]
    if width > 0 and height > 0:
        cmd += ["-vf", f"scale={width}:{height}:flags=fast_bilinear"]
    cmd += [
        "-fps_mode", "passthrough",
        "-flush_packets", "1",
        "-f", "rawvideo", "-pix_fmt", "rgba", "pipe:1",
    ]
    return cmd


def build_separate_ffplay_cmd(title="PhoneCam Preview", codec="h264"):
    """Build low-latency ffplay command for separate-window video preview."""
    fmt = "hevc" if codec == "hevc" else "h264"
    return [
        "ffplay", "-loglevel", "error",
        "-probesize", "131072",
        "-analyzeduration", "0",
        "-flags", "low_delay",
        "-framedrop",
        "-sync", "ext",
        "-window_title", title,
        "-f", fmt, "-i", "pipe:0",
    ]


def build_audio_decode_cmd():
    """Build low-latency ffmpeg command for AAC-ADTS to s16le PCM decoding."""
    return [
        "ffmpeg", "-nostdin", "-loglevel", "error",
        "-flags", "low_delay",
        "-probesize", "4096",
        "-analyzeduration", "0",
        "-f", "aac", "-i", "pipe:0",
        "-flush_packets", "1",
        "-f", "s16le", "-ac", "1", "-ar", "48000", "pipe:1",
    ]


def build_pacat_cmd():
    """Build low-latency pacat command for live phone mic listening."""
    return [
        "pacat", "--raw", "--rate=48000", "--channels=1", "--format=s16le",
        "--latency-msec=25", "--client-name=PhoneCam",
    ]


class _PipeFeeder:
    """Bounded async writer so slow preview/audio subprocesses do not block I/O."""

    def __init__(self, stream, maxsize=64, drop_on_full=False, keyframe_aligned=False,
                 on_drop=None, codec="h264"):
        self._stream = stream
        self._queue = queue.Queue(maxsize=maxsize)
        self._drop_on_full = drop_on_full
        self._keyframe_aligned = keyframe_aligned
        self._on_drop = on_drop
        self._codec = codec
        self._waiting_for_keyframe = False
        self._lock = threading.Lock()
        self.dropped_frames = 0
        self._closed = False
        self._failed = False
        self._thread = threading.Thread(target=self._run, daemon=True)
        self._thread.start()

    @property
    def waiting_for_keyframe(self):
        with self._lock:
            return self._waiting_for_keyframe

    def _run(self):
        try:
            while True:
                item = self._queue.get()
                if item is None:
                    break
                if self._failed:
                    continue
                try:
                    self._stream.write(item)
                    self._stream.flush()
                except (BrokenPipeError, OSError, ValueError):
                    self._failed = True
        finally:
            try:
                self._stream.close()
            except OSError:
                pass

    def put(self, data):
        if self._closed or self._failed:
            return False
        if self._keyframe_aligned:
            is_kf = is_video_keyframe(data, self._codec)
            notify_drop = False
            with self._lock:
                if self._waiting_for_keyframe and not is_kf:
                    self.dropped_frames += 1
                    return False
                try:
                    self._queue.put_nowait(data)
                    self._waiting_for_keyframe = False
                    return True
                except queue.Full:
                    self._waiting_for_keyframe = True
                    self.dropped_frames += 1
                    notify_drop = True
            if notify_drop and self._on_drop is not None:
                try:
                    self._on_drop()
                except Exception:
                    pass
            return False
        if self._drop_on_full:
            try:
                self._queue.put_nowait(data)
                return True
            except queue.Full:
                self.dropped_frames += 1
                return False
        try:
            self._queue.put(data, timeout=0.5)
            return True
        except queue.Full:
            self._failed = True
            return False

    def close(self, timeout=3.0):
        if self._closed:
            return
        self._closed = True
        try:
            self._queue.put(None, timeout=timeout)
        except queue.Full:
            while True:
                try:
                    self._queue.get_nowait()
                except queue.Empty:
                    break
            try:
                self._queue.put_nowait(None)
            except queue.Full:
                pass
        self._thread.join(timeout=timeout)


class _PreviewVideoFeeder(_PipeFeeder):
    """Keyframe-aligned bounded writer for live H.264/HEVC preview decoding."""

    def __init__(self, stream, maxsize=3, on_drop=None, codec="h264"):
        super().__init__(stream, maxsize=maxsize, drop_on_full=True,
                         keyframe_aligned=True, on_drop=on_drop, codec=codec)


def _stop_proc(proc, sig=signal.SIGINT, timeout=5.0):
    if proc is None:
        return
    if proc.poll() is None:
        try:
            proc.send_signal(sig)
        except OSError:
            pass
    try:
        proc.wait(timeout=timeout)
    except sp.TimeoutExpired:
        try:
            proc.kill()
        except OSError:
            pass
        try:
            proc.wait(timeout=2.0)
        except sp.TimeoutExpired:
            pass


def _read_exact_stream(stream, length):
    buf = bytearray(length)
    view = memoryview(buf)
    pos = 0
    while pos < length:
        chunk = stream.read(length - pos)
        if not chunk:
            return None
        n = len(chunk)
        view[pos:pos + n] = chunk
        pos += n
    return bytes(buf)


def _has_readable_data(stream):
    try:
        fd = stream.fileno()
    except (AttributeError, OSError, ValueError):
        return False
    if not isinstance(fd, int) or fd < 0:
        return False
    try:
        readable, _, _ = select.select([fd], [], [], 0)
        return bool(readable)
    except (OSError, ValueError):
        return False


class _TsMuxer:
    """Minimal single-program MPEG-TS muxer preserving exact 90 kHz video timestamps."""

    VIDEO_PID = 256
    PMT_PID = 4096
    STREAM_H264 = 0x1B
    STREAM_HEVC = 0x24

    def __init__(self, stream, codec="h264"):
        self._stream = stream
        self._codec = "hevc" if codec == "hevc" else "h264"
        self._stream_type = self.STREAM_HEVC if self._codec == "hevc" else self.STREAM_H264
        self._cc_pat = 0
        self._cc_pmt = 0
        self._cc_video = 0
        self._started = False
        self._origin_pts_us = 0
        self._pts_90k = 0
        self._frame_count = 0
        self._pending_config = b""
        self._pat_pkt = self._build_psi(0x0000, self._build_pat())
        self._pmt_pkt = self._build_psi(self.PMT_PID, self._build_pmt())

    def _contains_vcl(self, data):
        n = len(data)
        pos = 0
        while pos + 3 < n:
            idx = data.find(b"\x00\x00\x01", pos)
            if idx == -1 or idx + 3 >= n:
                return False
            hdr = data[idx + 3]
            if self._codec == "hevc":
                nal_type = (hdr >> 1) & 0x3F
                if 0 <= nal_type <= 21:
                    return True
            else:
                nal_type = hdr & 0x1F
                if 1 <= nal_type <= 5:
                    return True
            pos = idx + 4
        return False

    @staticmethod
    def _crc32_mpeg2(data):
        crc = 0xFFFFFFFF
        for byte in data:
            crc ^= byte << 24
            for _ in range(8):
                if crc & 0x80000000:
                    crc = ((crc << 1) ^ 0x04C11DB7) & 0xFFFFFFFF
                else:
                    crc = (crc << 1) & 0xFFFFFFFF
        return crc

    def _build_pat(self):
        # program_number=1 -> PMT_PID
        section = bytearray([
            0x00,             # table_id (PAT)
            0xB0, 0x0D,       # section_syntax_indicator + length (13)
            0x00, 0x01,       # transport_stream_id
            0xC1,             # version 0, current_next=1
            0x00, 0x00,       # section_number, last_section_number
            0x00, 0x01,       # program_number = 1
            0xE0 | ((self.PMT_PID >> 8) & 0x1F), self.PMT_PID & 0xFF,
        ])
        crc = self._crc32_mpeg2(section)
        section.extend(crc.to_bytes(4, "big"))
        return bytes(section)

    def _build_pmt(self):
        section = bytearray([
            0x02,             # table_id (PMT)
            0xB0, 0x12,       # section_syntax_indicator + length (18)
            0x00, 0x01,       # program_number = 1
            0xC1,             # version 0, current_next=1
            0x00, 0x00,       # section_number, last_section_number
            0xE0 | ((self.VIDEO_PID >> 8) & 0x1F), self.VIDEO_PID & 0xFF,  # PCR PID
            0xF0, 0x00,       # program_info_length = 0
            self._stream_type,
            0xE0 | ((self.VIDEO_PID >> 8) & 0x1F), self.VIDEO_PID & 0xFF,
            0xF0, 0x00,       # ES_info_length = 0
        ])
        crc = self._crc32_mpeg2(section)
        section.extend(crc.to_bytes(4, "big"))
        return bytes(section)

    def _build_psi(self, pid, section):
        pkt = bytearray(b"\xFF" * 188)
        pkt[0] = 0x47
        pkt[1] = 0x40 | ((pid >> 8) & 0x1F)
        pkt[2] = pid & 0xFF
        pkt[3] = 0x10
        pkt[4] = 0x00  # pointer_field
        pkt[5:5 + len(section)] = section
        return pkt

    @staticmethod
    def _encode_pts(pts_90k):
        pts = pts_90k & 0x1FFFFFFFF
        return bytes([
            0x21 | (((pts >> 30) & 0x07) << 1),
            (pts >> 22) & 0xFF,
            0x01 | (((pts >> 15) & 0x7F) << 1),
            (pts >> 7) & 0xFF,
            0x01 | ((pts & 0x7F) << 1),
        ])

    @staticmethod
    def _encode_pcr(pts_90k):
        base = pts_90k & 0x1FFFFFFFF
        return bytes([
            (base >> 25) & 0xFF,
            (base >> 17) & 0xFF,
            (base >> 9) & 0xFF,
            (base >> 1) & 0xFF,
            ((base & 0x01) << 7) | 0x7E,
            0x00,
        ])

    @property
    def pts_90k(self):
        return self._pts_90k

    @property
    def frame_count(self):
        return self._frame_count

    def write(self, data, pts_us, is_key=False):
        if not data:
            return
        # Hold standalone parameter-set/config NAL units (SPS/PPS/VPS/SEI/AUD) until the
        # next picture so every PES packet represents exactly one video frame.
        if not self._contains_vcl(data):
            self._pending_config += data
            return
        if self._pending_config:
            data = self._pending_config + data
            self._pending_config = b""
        if not self._started:
            self._started = True
            self._origin_pts_us = int(pts_us)
            self._pts_90k = 0
        else:
            # Origin-referenced conversion prevents cumulative rounding drift on long takes.
            target_90k = ((int(pts_us) - self._origin_pts_us) * 90 + 500) // 1000
            self._pts_90k = max(self._pts_90k + 1, target_90k)
        self._frame_count += 1

        # Emit PAT/PMT on first frame and every keyframe for clean random-access recovery.
        if self._frame_count == 1 or is_key:
            self._pat_pkt[3] = 0x10 | (self._cc_pat & 0x0F)
            self._cc_pat = (self._cc_pat + 1) & 0x0F
            self._pmt_pkt[3] = 0x10 | (self._cc_pmt & 0x0F)
            self._cc_pmt = (self._cc_pmt + 1) & 0x0F
            self._stream.write(self._pat_pkt)
            self._stream.write(self._pmt_pkt)

        # PES header with stream_id=0xE0, PTS only, unbounded length (0).
        pes_hdr = b"\x00\x00\x01\xE0\x00\x00\x80\x80\x05" + self._encode_pts(self._pts_90k)
        pes = pes_hdr + data
        total = len(pes)
        offset = 0
        first = True
        pcr_bytes = self._encode_pcr(self._pts_90k)
        out = bytearray()

        while offset < total:
            rem = total - offset
            if first:
                # Always carry PCR on first packet of each access unit.
                af_body = bytearray([0x50 if is_key else 0x10])
                af_body.extend(pcr_bytes)
                hdr_overhead = 4 + 1 + len(af_body)
                max_payload = 188 - hdr_overhead
                if rem < max_payload:
                    pad = max_payload - rem
                    af_body.extend(b"\xFF" * pad)
                payload_len = min(rem, max_payload)
                pkt = bytearray(188)
                pkt[0] = 0x47
                pkt[1] = 0x40 | ((self.VIDEO_PID >> 8) & 0x1F)
                pkt[2] = self.VIDEO_PID & 0xFF
                pkt[3] = 0x30 | (self._cc_video & 0x0F)
                pkt[4] = len(af_body)
                pkt[5:5 + len(af_body)] = af_body
                start = 5 + len(af_body)
                pkt[start:start + payload_len] = pes[offset:offset + payload_len]
                first = False
            elif rem < 184:
                stuff_total = 184 - rem  # includes adaptation_field_length byte
                pkt = bytearray(188)
                pkt[0] = 0x47
                pkt[1] = (self.VIDEO_PID >> 8) & 0x1F
                pkt[2] = self.VIDEO_PID & 0xFF
                pkt[3] = 0x30 | (self._cc_video & 0x0F)
                pkt[4] = stuff_total - 1
                if stuff_total >= 2:
                    pkt[5] = 0x00
                if stuff_total > 2:
                    pkt[6:4 + stuff_total] = b"\xFF" * (stuff_total - 2)
                pkt[4 + stuff_total:188] = pes[offset:total]
                payload_len = rem
            else:
                pkt = bytearray(188)
                pkt[0] = 0x47
                pkt[1] = (self.VIDEO_PID >> 8) & 0x1F
                pkt[2] = self.VIDEO_PID & 0xFF
                pkt[3] = 0x10 | (self._cc_video & 0x0F)
                pkt[4:188] = pes[offset:offset + 184]
                payload_len = 184
            self._cc_video = (self._cc_video + 1) & 0x0F
            offset += payload_len
            out.extend(pkt)

        self._stream.write(out)


# 1024-sample silent 48 kHz mono AAC-LC ADTS frame (11 bytes, verified via ffmpeg/ffprobe).
_AAC_SILENCE_48K_MONO_ADTS = bytes.fromhex("fff14c40017ffc00002007")
_AAC_FRAME_US = 1024 * 1_000_000 / 48_000.0  # 21333.333... us


class _AudioGapWriter:
    """Writes ADTS AAC frames while inserting silent frames across timestamp gaps.

    Prevents audio drops or encoder backpressure stalls from collapsing the audio
    timeline and causing permanent A/V desync against timestamped video.
    """

    MAX_FILL_FRAMES = 48_000 * 30 // 1024  # Cap single gap fill at 30 seconds.

    def __init__(self, stream, sample_rate=48_000, frame_samples=1024):
        self._stream = stream
        self._frame_us = frame_samples * 1_000_000.0 / float(sample_rate)
        self._started = False
        self._origin_pts_us = 0
        self.written_frames = 0
        self.inserted_silence_frames = 0

    def write(self, payload, pts_us):
        if not payload:
            return 0
        pts = int(pts_us)
        inserted = 0
        if not self._started:
            self._started = True
            self._origin_pts_us = pts
        else:
            expected_pts = self._origin_pts_us + self.written_frames * self._frame_us
            gap_us = pts - expected_pts
            # Insert silence whenever audio falls >= 1.5 AAC frames behind capture clock.
            if gap_us >= 1.5 * self._frame_us:
                missing = int(round(gap_us / self._frame_us))
                missing = min(missing, self.MAX_FILL_FRAMES)
                if missing > 0:
                    self._stream.write(_AAC_SILENCE_48K_MONO_ADTS * missing)
                    self.written_frames += missing
                    self.inserted_silence_frames += missing
                    inserted = missing
        self._stream.write(payload)
        self.written_frames += 1
        return inserted

    @property
    def inserted_silence_ms(self):
        return int(round(self.inserted_silence_frames * self._frame_us / 1000.0))


def _estimate_free_minutes(folder, bitrate_mbps):
    try:
        free_bytes = shutil.disk_usage(folder).free
    except OSError:
        return None, 0
    bytes_per_sec = max(1, (float(bitrate_mbps) * 1_000_000.0 / 8.0) * 1.15 + 24_000.0)
    return free_bytes / bytes_per_sec / 60.0, free_bytes


def _recording_reserve_bytes(bitrate_mbps):
    # Reserve at least 128 MiB or ~30 seconds of encoded video + mux overhead.
    return max(128 * 1024**2, int(float(bitrate_mbps) * 1_000_000.0 / 8.0 * 30.0))


def _write_recovery_metadata(tmp_dir, meta):
    try:
        _publish_atomic(tmp_dir, "session.json",
                        json.dumps(meta, indent=2, sort_keys=True).encode("utf-8"))
    except OSError:
        pass


def list_recovery_folders(output_dir=None):
    """List interrupted Recovery-* folders with parsed session metadata."""
    folder = Path(output_dir) if output_dir is not None else Path.home() / "Videos" / "PhoneCam"
    if not folder.is_dir():
        return []
    found = []
    for entry in sorted(folder.glob("Recovery-*")):
        if not entry.is_dir():
            continue
        meta_path = entry / "session.json"
        meta = {}
        if meta_path.is_file():
            try:
                loaded = json.loads(meta_path.read_text(encoding="utf-8"))
                if isinstance(loaded, dict):
                    meta = loaded
            except (OSError, ValueError):
                pass
        files = [p.name for p in sorted(entry.iterdir()) if p.is_file()]
        found.append({
            "path": str(entry),
            "name": entry.name,
            "files": files,
            "meta": meta,
        })
    return found


def _read_exact_into(stream, buf):
    view = memoryview(buf)
    total = len(buf)
    pos = 0
    while pos < total:
        n = stream.readinto(view[pos:])
        if not n:
            return False
        pos += n
    return True


def _preview_reader(stdout, frame_bytes, session_dir, stop_flag, max_fps=30.0):
    seq = 0
    last_publish = 0.0
    # Allow ~10% jitter at 30 fps so 30 fps streams never halve to 15 fps.
    min_interval = (0.9 / max_fps) if max_fps and max_fps > 0 else 0.0
    # Reuse a single buffer instead of allocating a fresh frame copy per read.
    buf = bytearray(frame_bytes)
    use_readinto = hasattr(stdout, "readinto")
    try:
        while not stop_flag.is_set():
            if use_readinto:
                if not _read_exact_into(stdout, buf):
                    break
                latest = buf
                eof = False
                for _ in range(8):
                    if stop_flag.is_set() or not _has_readable_data(stdout):
                        break
                    if not _read_exact_into(stdout, buf):
                        eof = True
                        break
            else:
                frame = _read_exact_stream(stdout, frame_bytes)
                if frame is None:
                    break
                latest = frame
                eof = False
                for _ in range(8):
                    if stop_flag.is_set() or not _has_readable_data(stdout):
                        break
                    newer = _read_exact_stream(stdout, frame_bytes)
                    if newer is None:
                        eof = True
                        break
                    latest = newer
            now = time.monotonic()
            if min_interval <= 0.0 or last_publish == 0.0 or (now - last_publish) >= min_interval:
                if _publish_atomic(session_dir, "frame", latest):
                    seq += 1
                    _publish_atomic(session_dir, "frame_seq", str(seq).encode("ascii"))
                    last_publish = now
            if eof:
                break
    finally:
        try:
            stdout.close()
        except OSError:
            pass


def _audio_reader(stdout, session_dir, peak_state, player_feeder, stop_flag, vmic_feeder=None):
    chunk_size = 6144  # 64 ms at 48 kHz mono s16le
    last_publish = 0.0
    pending_peak = 0
    try:
        while not stop_flag.is_set():
            data = stdout.read(chunk_size)
            if not data:
                break
            usable = len(data) - (len(data) % 2)
            if usable > 0:
                samples = memoryview(data[:usable]).cast("h")
                chunk_peak = max((abs(s) for s in samples), default=0)
                if chunk_peak > pending_peak:
                    pending_peak = chunk_peak
            now = time.monotonic()
            if now - last_publish >= 0.065:
                peak_state["value"] = pending_peak
                _publish_atomic(session_dir, "peak", str(pending_peak).encode("ascii"))
                pending_peak = 0
                last_publish = now
            if player_feeder is not None:
                player_feeder.put(data)
            if vmic_feeder is not None:
                vmic_feeder.put(data[:usable] if usable > 0 else b"")
    finally:
        try:
            stdout.close()
        except OSError:
            pass


def _yuyv_sock_reader(stdout, frame_bytes, sock_feeder, stop_flag):
    buf = bytearray(frame_bytes)
    view = memoryview(buf)
    try:
        while not stop_flag.is_set():
            got = 0
            while got < frame_bytes:
                chunk = stdout.read(frame_bytes - got)
                if not chunk:
                    return
                end = got + len(chunk)
                view[got:end] = chunk
                got = end
            sock_feeder.put(bytes(buf))
    finally:
        try:
            stdout.close()
        except OSError:
            pass


def _laptop_mic_level(wav_path):
    try:
        with wav_path.open("rb") as handle:
            size = handle.seek(0, os.SEEK_END)
            if size <= 0:
                return 0
            to_read = min(size, 7680)
            handle.seek(size - to_read)
            data = handle.read(to_read)
        usable = len(data) - (len(data) % 2)
        if usable <= 0:
            return 0
        return max((abs(s) for s in memoryview(data[:usable]).cast("h")), default=0)
    except OSError:
        return 0


def _validate_session_options(mode, lens, rotation, mic, quality, bitrate, view, monitor):
    if (mode not in VALID_MODES or lens not in VALID_LENSES
            or rotation not in VALID_ROTATIONS or mic not in VALID_MICS
            or quality not in SHAPES or bitrate not in VALID_BITRATES
            or view not in VALID_VIEWS or monitor not in VALID_MONITORS):
        raise CompanionError("Invalid session options.")


def _connect_candidate(tls_dir, store, explicit, device_id, timeout):
    candidates = candidate_endpoints(store, explicit=explicit)
    if not candidates:
        raise CompanionError("No phone address found. Pair over Hotspot or enter IP:port.")
    last_exc = None
    for ip, port, _source in candidates:
        try:
            return connect_paired(tls_dir, store, ip, port, device_id=device_id, timeout=timeout)
        except CompanionError as exc:
            last_exc = exc
            if explicit or "not paired" in str(exc).lower() or "no paired phone" in str(exc).lower():
                raise
    raise last_exc or CompanionError("Could not reach paired phone.")


def find_webrtc_bin():
    """Return path to native/phonecam-webrtc helper if built and executable."""
    candidate = Path(__file__).resolve().parent / "native" / "phonecam-webrtc"
    if candidate.is_file() and os.access(candidate, os.X_OK):
        return candidate
    return None


def _read_peak_file(session_dir):
    if not session_dir:
        return 0
    try:
        raw = (Path(session_dir) / "peak").read_text(encoding="ascii").strip()
        val = int(raw)
        return max(0, min(32768, val))
    except (OSError, ValueError):
        return 0


def _finalize_video_mp4(folder, video_path, audio_path, wav_path, fps, elapsed,
                        av_offset_ms=0, align_audio=False, video_frames=0,
                        video_duration=None, codec="hevc", expected=None,
                        mic_lead_ms=None):
    """Stream-copy timestamped WebRTC/TCP TS video or raw HEVC/H.264 to an atomic MP4."""
    import capture
    pending = Path(video_path).parent / "output.mp4"
    cmd = ["ffmpeg", "-nostdin", "-loglevel", "error", "-y"]
    if video_path.suffix == ".ts":
        # Preserve the 90 kHz timestamps, including variable frame rate and gaps.
        cmd += ["-f", "mpegts", "-i", str(video_path)]
    else:
        raw_fmt = "hevc" if codec == "hevc" else "h264"
        cmd += ["-fflags", "+genpts", "-r", str(fps), "-f", raw_fmt, "-i", str(video_path)]
    audio = wav_path or audio_path
    if audio is None:
        raise CompanionError("No audio source available. Source files retained.")
    cmd += ["-i", str(audio), "-map", "0:v:0", "-map", "1:a:0",
            "-c:v", "copy", "-c:a", "aac", "-b:a", "160k"]
    if video_path.suffix == ".ts":
        # MP4 uses successive DTS values for all but the last sample. Give that
        # final sample one nominal frame instead of FFmpeg's one-tick default.
        cmd += ["-bsf:v", f"setts=duration={round(90000 / fps)}"]
    if codec == "hevc":
        cmd += ["-tag:v", "hvc1"]
    if align_audio:
        target_dur = video_duration or video_frames / float(fps)
        if not 0 < target_dur <= elapsed + 2.5:
            raise CompanionError("Invalid video duration. Source files retained.")
        if wav_path:
            if mic_lead_ms is not None:
                # Use measured monotonic start offset between mic capture and first video frame.
                av_offset_ms = -max(0, int(mic_lead_ms))
            else:
                # Fallback for legacy recovery files without monotonic start metadata.
                _, mic_duration = capture.probe(wav_path)
                av_offset_ms = -max(0, round((mic_duration - target_dur) * 1000))
        offset_ms = max(-5000, min(5000, int(av_offset_ms)))
        parts = []
        if offset_ms > 0:
            parts.append(f"adelay={offset_ms}:all=1")
        elif offset_ms < 0:
            parts.append(f"atrim=start={(-offset_ms) / 1000.0:.3f},asetpts=PTS-STARTPTS")
        parts.extend(["apad", f"atrim=duration={target_dur:.6f}"])
        cmd += ["-af", ",".join(parts)]
    cmd += ["-movflags", "+faststart", str(pending)]
    try:
        sp.run(cmd, check=True, stdin=sp.DEVNULL, capture_output=True, text=True, timeout=600)
        tracks, length = capture.probe(pending)
    except (OSError, sp.SubprocessError, capture.CaptureError) as exc:
        stderr = getattr(exc, "stderr", "") or ""
        if stderr:
            print(stderr, file=sys.stderr)
        raise CompanionError("Failed to mux recording. Recovery files retained.") from exc
    if not {"audio", "video"} <= tracks.keys() or length < 0.2 or length > elapsed + 2.5:
        raise CompanionError("Incomplete MP4. Source files retained.")
    video = tracks["video"]
    if expected and (video.get("width"), video.get("height")) != expected:
        raise CompanionError("Unexpected video resolution. Source files retained.")
    if video_frames and int(video.get("nb_frames", 0)) != video_frames:
        raise CompanionError("Video frame count mismatch. Source files retained.")
    if any(abs(float(tracks[k]["start_time"])) > 0.55 for k in ("audio", "video")):
        raise CompanionError("Track start mismatch. Source files retained.")
    if abs(float(tracks["audio"]["duration"]) - float(tracks["video"]["duration"])) > 0.55:
        raise CompanionError("Audio timing mismatch. Source files retained.")
    final = Path(folder) / (Path(video_path).parent.name.replace("Recovery-", "PhoneCam-", 1) + ".mp4")
    os.link(pending, final)
    return final


def _mux_recording(h264_path, audio_path, raw_mkv, fps, av_offset_ms=0, align_audio=False,
                   video_frames=0):
    cmd = ["ffmpeg", "-nostdin", "-loglevel", "error", "-fflags", "+genpts"]
    fps_val = float(fps) if fps and float(fps) > 0 else 30.0
    fps_arg = f"{fps_val:.3f}" if isinstance(fps, float) else str(fps)
    offset_ms = max(-3000, min(3000, int(av_offset_ms)))
    if align_audio and audio_path is not None:
        # Compute exact video duration so audio is trimmed/padded deterministically without
        # triggering ffmpeg n9.1's libopus + apad + -shortest zero-duration bug.
        if video_frames and video_frames > 0:
            target_dur = video_frames / fps_val
        else:
            cnt = sp.run(
                ["ffprobe", "-v", "error", "-count_packets", "-select_streams", "v:0",
                 "-show_entries", "stream=nb_read_packets", "-of", "csv=p=0", str(h264_path)],
                check=False, stdin=sp.DEVNULL, capture_output=True, text=True, timeout=30,
            )
            try:
                pkts = int(cnt.stdout.strip().splitlines()[0])
                target_dur = pkts / fps_val if pkts > 0 else 0.0
            except (ValueError, IndexError):
                target_dur = 0.0
        parts = []
        if offset_ms > 0:
            parts.append(f"adelay={offset_ms}:all=1")
        elif offset_ms < 0:
            parts.append(f"atrim=start={(-offset_ms) / 1000.0:.3f},asetpts=PTS-STARTPTS")
        parts.append("apad")
        if target_dur > 0:
            parts.append(f"atrim=duration={target_dur:.3f}")
        af = ",".join(parts)
        # Use lossless FLAC inside intermediate MKV; capture.finish() encodes final AAC 160k.
        cmd += [
            "-r", fps_arg, "-i", str(h264_path),
            "-i", str(audio_path),
            "-map", "0:v:0", "-map", "1:a:0",
            "-c:v", "copy",
            "-c:a", "flac",
            "-af", af,
        ]
    else:
        cmd += ["-r", fps_arg, "-i", str(h264_path)]
        if audio_path is not None:
            cmd += ["-i", str(audio_path), "-c:v", "copy", "-c:a", "copy"]
        else:
            cmd += ["-c:v", "copy"]
    cmd.append(str(raw_mkv))
    try:
        sp.run(cmd, check=True, stdin=sp.DEVNULL, capture_output=True, text=True, timeout=600)
    except (OSError, sp.SubprocessError) as exc:
        stderr = getattr(exc, "stderr", "") or ""
        if stderr:
            print(stderr, file=sys.stderr)
        raise CompanionError("Failed to mux recording. Recovery files retained.") from exc


def _send_webrtc_stdin(proc, obj):
    if proc is None or proc.stdin is None:
        return False
    try:
        data = json.dumps(obj, separators=(",", ":")) + "\n"
        proc.stdin.write(data)
        proc.stdin.flush()
        return True
    except (BrokenPipeError, OSError, ValueError):
        return False


def _drain_stop_ack(ssock, timeout=2.0):
    """Drain phone replies after sending `stop` so fallback never consumes a stale ack."""
    deadline = time.monotonic() + timeout
    while True:
        rem = deadline - time.monotonic()
        if rem <= 0:
            return False
        try:
            if ssock.pending() == 0:
                readable, _, _ = select.select([ssock], [], [], min(0.1, rem))
                if not readable:
                    continue
            ssock.settimeout(max(0.2, min(rem, 1.0)))
            msg_type, _pts, payload = recv_frame(ssock)
        except (EOFError, TimeoutError, ssl.SSLError, OSError, CompanionError):
            return False
        if msg_type == MSG_CTRL:
            try:
                ctrl = parse_ctrl(payload)
            except CompanionError:
                return False
            if ctrl.get("type") in ("stopped", "error"):
                return True


def _report_webrtc_stats(emit, stats):
    kbps = stats.get("bitrate_kbps", 0)
    if kbps <= 0:
        return
    rtt = stats.get("rtt_ms")
    rtt_label = "RTT pending" if rtt is None else f"{rtt} ms RTT"
    emit(f"link {kbps / 1000:.1f} Mbps  ·  {stats.get('fps', 0):.0f} fps"
         f"  ·  {rtt_label}  ·  {stats.get('packets_lost', 0)} lost")
 
def _run_webrtc_session(
    ssock,
    webrtc_bin,
    mode,
    lens,
    rotation,
    mic,
    quality,
    bitrate,
    view,
    monitor,
    send_audio,
    fps,
    session_dir,
    emit,
    stop_event,
    watch_stdin,
    stall_timeout,
    heartbeat_interval,
    h264_path=None,
    opus_path=None,
    wav_path=None,
    v4l2_device="",
    vdev_dir="",
    phone_supports_controls=True,
    auto_rotate=False,
):
    """Attempt WebRTC media streaming signaled over pinned mTLS TCP.

    Returns (True, result_dict) once WebRTC connected and ran cleanly, or
    (False, None) if negotiation/ICE failed before media started so caller can
    fall back transparently to TCP streaming.
    """
    expected = SHAPES[quality]
    if rotation in ("90", "270"):
        expected = expected[::-1]
    width, height = expected

    cmd = [
        str(webrtc_bin),
        "--mode", mode,
        "--width", str(width),
        "--height", str(height),
        "--fps", str(fps),
        "--bitrate-kbps", str(int(bitrate) * 1000),
        "--view", view,
        "--monitor", monitor,
        "--hwaccel", "auto",
    ]
    if send_audio:
        cmd.append("--audio")
    if session_dir:
        cmd += ["--session-dir", str(session_dir)]
    if h264_path is not None:
        cmd += ["--h264-out", str(h264_path)]
    if opus_path is not None:
        cmd += ["--opus-out", str(opus_path)]
    if v4l2_device and not vdev_dir:
        if not valid_v4l2_device(v4l2_device):
            raise CompanionError("Invalid virtual camera device.")
        cmd += ["--v4l2-dev", v4l2_device]
    if vdev_dir:
        if not valid_vdev_dir(vdev_dir):
            raise CompanionError("Invalid virtual device directory.")
        cmd += ["--vdev-dir", vdev_dir]

    proc = None
    laptop_proc = None
    stdout_q = queue.Queue()
    reader_stop = threading.Event()
    latest_stats = {"transport": "webrtc"}
    done_msg = None
    codec_video = "h264"
    ice_failed = False
    connected = False
    recording_began = None
    recording_elapsed = 0.0
    stopped_cleanly = False
    stop_reason = None
    last_kf_req = 0.0
    mic_start_mono = None
    video_start_mono = None
    last_video_count = 0
    last_media_progress = None

    def _read_stdout():
        try:
            for line in proc.stdout:
                if reader_stop.is_set():
                    break
                text = line.strip()
                if not text:
                    continue
                try:
                    stdout_q.put(json.loads(text))
                except ValueError:
                    continue
        finally:
            stdout_q.put(None)

    try:
        proc = sp.Popen(
            cmd, stdin=sp.PIPE, stdout=sp.PIPE, stderr=sp.DEVNULL, text=True, bufsize=1,
        )
        reader = threading.Thread(target=_read_stdout, daemon=True)
        reader.start()

        # 1. Wait for SDP offer from native/phonecam-webrtc.
        offer_sdp = None
        deadline = time.monotonic() + 4.0
        while offer_sdp is None:
            rem = deadline - time.monotonic()
            if rem <= 0:
                return False, None
            try:
                msg = stdout_q.get(timeout=min(0.1, rem))
            except queue.Empty:
                continue
            if msg is None:
                return False, None
            if msg.get("type") == "offer" and isinstance(msg.get("sdp"), str):
                offer_sdp = msg["sdp"]
            elif msg.get("type") == "error":
                return False, None

        # 2. Send offer over pinned mTLS TCP socket.
        send_ctrl(ssock, {
            "type": "webrtc_offer",
            "v": 1,
            "sdp": offer_sdp,
            "mode": mode,
            "lens": lens,
            "rotation": int(rotation),
            "quality": quality,
            "bitrate_mbps": int(bitrate),
            "fps": fps,
            "audio": send_audio,
            "auto_rotate": bool(auto_rotate),
        })

        # 3. Wait for webrtc_answer (raise immediately on permission/busy/camera errors).
        ans_deadline = time.monotonic() + min(stall_timeout, 8.0)
        last_sent = time.monotonic()
        answer = None
        while answer is None:
            now = time.monotonic()
            if now >= ans_deadline:
                return False, None
            if now - last_sent >= heartbeat_interval:
                send_frame(ssock, MSG_HEARTBEAT)
                last_sent = now
            if ssock.pending() == 0:
                readable, _, _ = select.select([ssock], [], [], min(0.1, ans_deadline - now))
                if not readable:
                    continue
            ssock.settimeout(max(0.5, min(stall_timeout, 5.0)))
            msg_type, _pts, payload = recv_frame(ssock)
            if msg_type == MSG_HEARTBEAT:
                continue
            if msg_type != MSG_CTRL:
                return False, None
            ctrl = parse_ctrl(payload)
            ctype = ctrl.get("type")
            if ctype == "error":
                code = ctrl.get("code", "")
                if code in ("busy", "camera_unavailable", "mic_unavailable", "unpaired"):
                    raise CompanionError(_safe_peer_error(ctrl))
                return False, None
            if ctype == "stopped":
                return False, None
            if ctype == "webrtc_answer" and isinstance(ctrl.get("sdp"), str):
                answer = ctrl

        ans_w = answer.get("width")
        ans_h = answer.get("height")
        if (ans_w, ans_h) != (width, height):
            try:
                send_ctrl(ssock, {"type": "stop"})
                _drain_stop_ack(ssock)
            except OSError:
                pass
            raise CompanionError("Unexpected video format from phone.")
        if send_audio and not answer.get("audio", False):
            try:
                send_ctrl(ssock, {"type": "stop"})
                _drain_stop_ack(ssock)
            except OSError:
                pass
            raise CompanionError("Phone microphone unavailable.")

        # 4. Feed answer to helper and wait up to 5 s for ICE connection / ready.
        def _abort_unconnected():
            drained = False
            try:
                send_ctrl(ssock, {"type": "stop"})
                drained = _drain_stop_ack(ssock, timeout=2.0)
            except OSError:
                drained = False
            if not drained:
                return False, {"needs_reconnect": True}
            return False, None

        if not _send_webrtc_stdin(proc, {"type": "answer", "sdp": answer["sdp"]}):
            return _abort_unconnected()

        ice_deadline = time.monotonic() + 5.0
        while not connected:
            now = time.monotonic()
            if now >= ice_deadline:
                return _abort_unconnected()
            if now - last_sent >= heartbeat_interval:
                send_frame(ssock, MSG_HEARTBEAT)
                last_sent = now
            try:
                msg = stdout_q.get(timeout=min(0.1, ice_deadline - now))
            except queue.Empty:
                continue
            if msg is None:
                return _abort_unconnected()
            mtype = msg.get("type")
            if mtype == "ready":
                if msg.get("codec_video") in ("hevc", "h264"):
                    codec_video = msg["codec_video"]
                connected = True
            elif mtype == "ice_state":
                st = msg.get("state")
                if st in ("connected", "completed"):
                    connected = True
                elif st == "failed":
                    return _abort_unconnected()
            elif mtype == "error":
                return _abort_unconnected()

        # 5. WebRTC connected! Start laptop mic capture if requested.
        if wav_path is not None:
            import capture
            mic_start_mono = time.monotonic()
            laptop_proc = sp.Popen(capture.laptop_command(wav_path, False),
                                   stdin=sp.DEVNULL, stdout=sp.DEVNULL)

        metering = (mode == "record") or (monitor != "off")
        recording_began = time.monotonic()
        last_recv = recording_began
        last_media_progress = recording_began
        first_video_deadline = recording_began + stall_timeout
        last_sent = recording_began
        last_sec = -1
        last_level_report = 0.0
        stop_requested = False
        drain_deadline = None
        stdin_reader = _StdinCommandReader(0) if watch_stdin else None
        ctrl_dispatcher = _ControlDispatcher(ssock, phone_supports_controls, emit, session_dir=session_dir)

        while True:
            now = time.monotonic()
            ctrl_dispatcher.flush(force=False)
            elapsed_f = now - recording_began
            elapsed_i = int(elapsed_f)
            if elapsed_i != last_sec:
                emit(f"{mode} {elapsed_i}")
                last_sec = elapsed_i

            if metering and now - last_level_report >= 0.065:
                peak_val = (_laptop_mic_level(wav_path) if wav_path is not None
                            else _read_peak_file(session_dir))
                emit(f"level {60 + _level_db(peak_val)}")
                last_level_report = now

            if laptop_proc is not None and laptop_proc.poll() is not None:
                raise CompanionError("Laptop mic stopped. Check Sound settings.")

            # Drain helper events non-blockingly.
            while True:
                try:
                    hmsg = stdout_q.get_nowait()
                except queue.Empty:
                    break
                if hmsg is None:
                    if not stop_requested:
                        ice_failed = True
                    break
                htype = hmsg.get("type")
                if htype == "warn":
                    emit(f"warn {hmsg.get('component', 'stream')} {hmsg.get('message', '')}".strip())
                elif htype == "stats":
                    for key in ("fps", "bitrate_kbps", "dropped", "preview_dropped", "vcam_dropped",
                                "vcam_failed", "video_frames", "audio_frames",
                                "nacks", "plis", "packets_lost", "codec_video"):
                        if key in hmsg:
                            latest_stats[key] = hmsg[key]
                    if hmsg.get("codec_video") in ("hevc", "h264"):
                        codec_video = hmsg["codec_video"]
                    latest_stats["transport"] = "webrtc"
                    vf_now = hmsg.get("video_frames")
                    if isinstance(vf_now, int) and vf_now > last_video_count:
                        if video_start_mono is None:
                            video_start_mono = now
                        last_video_count = vf_now
                        last_media_progress = now
                    elif vf_now is None and (hmsg.get("fps", 0) or 0) > 0:
                        if video_start_mono is None:
                            video_start_mono = now
                        last_media_progress = now
                    if session_dir:
                        _publish_atomic(
                            session_dir, "stats",
                            json.dumps(latest_stats, separators=(",", ":"), sort_keys=True).encode("utf-8"),
                        )
                    _report_webrtc_stats(emit, latest_stats)
                    last_recv = time.monotonic()
                elif htype == "request_keyframe":
                    if not stop_requested and (now - last_kf_req) >= 0.4:
                        last_kf_req = now
                        try:
                            send_ctrl(ssock, {"type": "request_keyframe"})
                        except OSError:
                            pass
                elif htype == "ice_state":
                    if hmsg.get("state") == "failed":
                        ice_failed = True
                elif htype == "done":
                    done_msg = hmsg
                elif htype == "error":
                    if not stop_requested:
                        ice_failed = True

            if ice_failed and not stop_requested:
                raise CompanionError("WebRTC connection lost.")

            if not stop_requested:
                should_stop = False
                if stop_event is not None and stop_event.is_set():
                    should_stop = True
                elif stdin_reader is not None:
                    r_stdin, _, _ = select.select([0], [], [], 0)
                    if r_stdin:
                        should_stop, cmds = stdin_reader.poll()
                        for c in cmds:
                            ctrl_dispatcher.submit(c)
                if should_stop:
                    stop_requested = True
                    drain_deadline = now + 2.0
                    try:
                        send_ctrl(ssock, {"type": "stop"})
                    except (ssl.SSLError, OSError):
                        stop_reason = "disconnect_during_stop"
                        break

            if stop_requested and now >= drain_deadline:
                stop_reason = "drain_timeout"
                break

            if not stop_requested and last_video_count == 0 and now >= first_video_deadline:
                raise CompanionError("Connection timed out waiting for first video frame.")

            if not stop_requested and last_video_count > 0 and now - last_media_progress >= stall_timeout:
                raise CompanionError("Video stalled: no frames received.")

            if not stop_requested and now - last_recv >= stall_timeout:
                raise CompanionError("Connection timed out: no frames or heartbeat received.")

            if not stop_requested and now - last_sent >= heartbeat_interval:
                try:
                    send_frame(ssock, MSG_HEARTBEAT)
                    last_sent = now
                except (ssl.SSLError, OSError):
                    raise CompanionError("Connection lost while sending heartbeat.") from None

            if ssock.pending() == 0:
                wait_limit = ctrl_dispatcher.next_wait(0.065 if metering else 0.1)
                if stop_requested:
                    wait_limit = min(wait_limit, max(0.01, drain_deadline - now))
                fds = [ssock]
                if stdin_reader is not None and not stop_requested:
                    fds.append(0)
                readable, _, _ = select.select(fds, [], [], wait_limit)
                if not readable:
                    continue
                if 0 in readable and not stop_requested:
                    should_stop, cmds = stdin_reader.poll()
                    for c in cmds:
                        ctrl_dispatcher.submit(c)
                    if should_stop:
                        stop_requested = True
                        drain_deadline = time.monotonic() + 2.0
                        try:
                            send_ctrl(ssock, {"type": "stop"})
                        except (ssl.SSLError, OSError):
                            stop_reason = "disconnect_during_stop"
                            break
                    if ssock not in readable:
                        continue

            ssock.settimeout(max(0.5, min(stall_timeout, 5.0)))
            try:
                msg_type, _pts, payload = recv_frame(ssock)
            except EOFError:
                if stop_requested:
                    stop_reason = "eof_before_ack"
                    break
                raise CompanionError("Phone disconnected unexpectedly.") from None
            except (TimeoutError, ssl.SSLError, OSError):
                if stop_requested:
                    stop_reason = "drain_timeout"
                    break
                raise CompanionError("Connection timed out: no frames or heartbeat received.") from None

            last_recv = time.monotonic()
            if msg_type == MSG_CTRL:
                ctrl = parse_ctrl(payload)
                ctype = ctrl.get("type")
                if ctype == "stats":
                    parsed = _parse_stats_ctrl(ctrl)
                    if parsed:
                        # Keep receiver FPS and drops separate from the phone's capture rate.
                        for key in ("fps", "dropped"):
                            if key in parsed:
                                parsed["capture_" + key] = parsed.pop(key)
                        latest_stats.update(parsed)
                        latest_stats["transport"] = "webrtc"
                        if session_dir:
                            _publish_atomic(
                                session_dir, "stats",
                                json.dumps(latest_stats, separators=(",", ":"), sort_keys=True).encode("utf-8"),
                            )
                elif ctype == "camera_state":
                    ctrl_dispatcher.handle_peer_state(ctrl, is_ack=False)
                elif ctype == "control_ok":
                    if isinstance(ctrl.get("state"), dict):
                        ctrl_dispatcher.handle_peer_state(
                            ctrl["state"], is_ack=True, cmd=ctrl.get("cmd"),
                        )
                elif ctype == "stopped":
                    reason = ctrl.get("reason", "requested")
                    stop_reason = reason
                    if reason in ("requested", "user_stopped"):
                        stopped_cleanly = True
                    break
                elif ctype == "error":
                    stop_reason = ctrl.get("code", "error")
                    if stop_requested:
                        stopped_cleanly = False
                        emit(f"warn stream {_safe_peer_error(ctrl)}")
                        break
                    raise CompanionError(_safe_peer_error(ctrl))

        recording_elapsed = time.monotonic() - recording_began
        _send_webrtc_stdin(proc, {"type": "stop"})
        wait_end = time.monotonic() + 4.0
        while done_msg is None and time.monotonic() < wait_end:
            try:
                msg = stdout_q.get(timeout=min(0.1, max(0.01, wait_end - time.monotonic())))
            except queue.Empty:
                continue
            if msg is None:
                break
            if msg.get("type") == "done":
                done_msg = msg
                break

        mic_lead_ms = None
        if mic_start_mono is not None and video_start_mono is not None:
            mic_lead_ms = max(0, round((video_start_mono - mic_start_mono) * 1000))

        result = {
            "stopped": stopped_cleanly,
            "stop_reason": stop_reason,
            "elapsed": recording_elapsed,
            "video_frames": (done_msg or {}).get("video_frames", 0),
            "audio_frames": (done_msg or {}).get("audio_frames", 0),
            "av_offset_ms": (done_msg or {}).get("av_offset_ms", 0),
            "effective_fps": (done_msg or {}).get("effective_fps", fps),
            "video_duration": (done_msg or {}).get("video_duration"),
            "codec_video": (done_msg or {}).get("codec_video", codec_video),
            "mic_lead_ms": mic_lead_ms,
            "stats": dict(latest_stats),
            "transport": "webrtc",
        }
        return True, result
    finally:
        reader_stop.set()
        _stop_proc(laptop_proc, signal.SIGINT, timeout=6.0)
        if proc is not None:
            if proc.poll() is None:
                _send_webrtc_stdin(proc, {"type": "stop"})
                try:
                    proc.wait(timeout=3.0)
                except sp.TimeoutExpired:
                    _stop_proc(proc, signal.SIGTERM, timeout=2.0)
            if proc.stdin is not None:
                try:
                    proc.stdin.close()
                except OSError:
                    pass
            if proc.stdout is not None:
                try:
                    proc.stdout.close()
                except OSError:
                    pass
        if not connected:
            for p in (h264_path, opus_path):
                if p is not None:
                    try:
                        p.unlink(missing_ok=True)
                    except OSError:
                        pass


def _finalize_with_capture(folder, raw_mkv, wav_path, rotation, elapsed, quality):
    # Lazy import avoids circular imports when capture.py imports companion.
    import capture
    try:
        return capture.finish(folder, raw_mkv, wav_path, rotation, elapsed, quality)
    except capture.CaptureError as exc:
        raise CompanionError(str(exc)) from exc


def _run_mic_test_playback(aac_path, emit, stop_event, watch_stdin):
    stats = sp.run(
        ["ffmpeg", "-nostdin", "-i", str(aac_path), "-af", "volumedetect", "-f", "null", "-"],
        check=True, stdin=sp.DEVNULL, capture_output=True, text=True, timeout=10,
    )
    peak_match = re.search(r"max_volume:\s+([-\d.]+) dB", stats.stderr)
    if not peak_match or float(peak_match.group(1)) < -65:
        raise CompanionError("Almost silent. Check the mic and try again.")
    if not shutil.which("ffplay"):
        raise CompanionError("Install ffplay before testing microphone.")
    player = sp.Popen(
        ["ffplay", "-nodisp", "-autoexit", "-loglevel", "error", str(aac_path)],
        stdin=sp.DEVNULL, stdout=sp.DEVNULL,
    )
    began = time.monotonic()
    last_sec = -1
    stopped = False
    try:
        while player.poll() is None:
            elapsed = int(time.monotonic() - began)
            if elapsed >= 10:
                raise CompanionError("Microphone test playback timed out.")
            if elapsed != last_sec:
                emit(f"playing {elapsed}")
                last_sec = elapsed
            if stop_event is not None and stop_event.is_set():
                stopped = True
                break
            if watch_stdin:
                readable, _, _ = select.select([0], [], [], 0.1)
                if readable:
                    stopped = True
                    break
            else:
                time.sleep(0.1)
    finally:
        _stop_proc(player)
    if not stopped:
        if player.returncode:
            raise CompanionError("Playback failed. Check sound output.")
        emit(f"tested Peak: {peak_match.group(1)} dBFS")
    return peak_match.group(1)


def run_session(
    mode,
    lens="back",
    rotation="0",
    mic="phone",
    quality="1080",
    bitrate="8",
    view="embedded",
    monitor="off",
    endpoint="",
    session_dir=None,
    tls_dir=None,
    store=None,
    device_id=None,
    on_report=None,
    stop_event=None,
    watch_stdin=False,
    output_dir=None,
    stall_timeout=STALL_TIMEOUT,
    heartbeat_interval=HEARTBEAT_INTERVAL,
    connect_timeout=8.0,
    play_test_audio=True,
    transport_override=None,
    preconnected=None,
    persist_ip=True,
    v4l2_device="",
    vdev_dir="",
    auto_rotate=False,
):
    """Run a preview, record, or phone mic test session over mTLS."""
    _validate_session_options(mode, lens, rotation, mic, quality, bitrate, view, monitor)
    if endpoint:
        parse_endpoint(endpoint)
    if stall_timeout <= 0 or heartbeat_interval <= 0:
        raise CompanionError("Invalid timeout configuration.")
    if transport_override not in (None, "auto", "tcp", "webrtc"):
        raise CompanionError("Invalid transport override.")
    if v4l2_device and not valid_v4l2_device(v4l2_device):
        raise CompanionError("Invalid virtual camera device.")
    if vdev_dir and not valid_vdev_dir(vdev_dir):
        raise CompanionError("Invalid virtual device directory.")

    emit = on_report if on_report is not None else _default_report
    active_store = store if store is not None else PairedStore(tls_dir)
    send_audio = (mic == "phone") and (mode != "preview" or monitor != "off" or bool(vdev_dir))
    if mode == "test" and mic == "laptop":
        raise CompanionError("Use capture.py for laptop microphone testing.")

    if mode != "preview" or monitor != "off" or (bool(vdev_dir) and mic == "phone"):
        if not shutil.which("ffmpeg"):
            raise CompanionError("Install ffmpeg before streaming.")
    if mode == "preview" and view == "embedded" and not shutil.which("ffmpeg"):
        raise CompanionError("Install ffmpeg before preview.")
    if view == "separate" and mode != "test" and not shutil.which("ffplay"):
        raise CompanionError("Install ffplay before separate preview.")
    if mode == "preview" and monitor == "listen" and mic == "phone" and not shutil.which("pacat"):
        raise CompanionError("Install pacat before listening to phone mic.")
    if mode == "record" and not shutil.which("ffprobe"):
        raise CompanionError("Install ffprobe before recording.")

    if preconnected is not None:
        ssock, _record, hello = preconnected
    elif endpoint and not persist_ip:
        host, port = parse_endpoint(endpoint)
        ssock, _record, hello = connect_paired(
            tls_dir, active_store, host, port,
            device_id=device_id, timeout=connect_timeout, persist_ip=False,
        )
    else:
        ssock, _record, hello = _connect_candidate(
            tls_dir, active_store, endpoint, device_id, connect_timeout,
        )

    transport_pref = (
        transport_override if transport_override is not None
        else os.environ.get("PHONECAM_COMPANION_TRANSPORT", "tcp").strip().lower()
    )
    webrtc_bin = find_webrtc_bin() if transport_pref in ("auto", "webrtc") else None
    phone_supports_webrtc = bool(
        isinstance(hello, dict)
        and isinstance(hello.get("capabilities"), dict)
        and hello["capabilities"].get("webrtc") is True
    )
    phone_supports_controls = bool(
        isinstance(hello, dict)
        and isinstance(hello.get("capabilities"), dict)
        and hello["capabilities"].get("studio_controls") is True
    )
    phone_supports_hevc = bool(
        isinstance(hello, dict)
        and isinstance(hello.get("capabilities"), dict)
        and hello["capabilities"].get("hevc") is True
    )
    use_webrtc = (mode in ("preview", "record")) and phone_supports_webrtc and (webrtc_bin is not None)

    tmp_dir = None
    h264_path = None
    ts_path = None
    aac_path = None
    wav_path = None
    raw_mkv = None
    h264_file = None
    ts_file = None
    ts_muxer = None
    aac_file = None
    aac_gap_writer = None
    laptop_proc = None
    local_parec_proc = None
    local_pacat_proc = None
    local_monitor_thread = None
    local_peak_state = {"value": 0, "samples": 0}
    video_proc = None
    video_feeder = None
    video_reader = None
    vcam_proc = None
    vcam_feeder = None
    vcam_sock_feeder = None
    vcam_sock_reader = None
    audio_proc = None
    audio_feeder = None
    audio_reader = None
    player_proc = None
    player_feeder = None
    vmic_feeder = None
    bg_stop = threading.Event()
    peak_state = {"value": 0}
    video_frames = 0
    audio_frames = 0
    video_bytes_window = 0
    video_frames_window = 0
    first_video_pts = None
    last_video_pts = None
    first_audio_pts = None
    last_audio_pts = None
    stopped_cleanly = False
    stop_reason = None
    recording_began = None
    recording_elapsed = 0.0
    video_start_mono = None
    mic_start_mono = None
    active_codec = "h264"
    fps = 30
    folder = None
    started_label = "testing" if mode == "test" else mode
    completed_streaming = False
    latest_stats = {}
    reconnected_for_fallback = False

    try:
        if mode == "record":
            folder = Path(output_dir) if output_dir is not None else Path.home() / "Videos" / "PhoneCam"
            folder.mkdir(parents=True, exist_ok=True)
            reserve_bytes = _recording_reserve_bytes(bitrate)
            if shutil.disk_usage(folder).free < reserve_bytes:
                raise CompanionError("Low disk space. Free space before recording.")
            tmp_dir = Path(tempfile.mkdtemp(prefix=time.strftime("Recovery-%Y%m%d-%H%M%S-"), dir=folder))
            ts_path = tmp_dir / "video.ts"
            h264_path = tmp_dir / "video.h264"
            aac_path = tmp_dir / "audio.aac" if mic == "phone" else None
            wav_path = tmp_dir / "mic.wav" if mic == "laptop" else None
            raw_mkv = tmp_dir / "camera.mkv"
        elif mode == "test":
            tmp_dir = Path(tempfile.mkdtemp(prefix="phonecam-test-"))
            aac_path = tmp_dir / "sample.aac"

        if use_webrtc:
            opus_path = (tmp_dir / "audio.opus.ogg") if (mode == "record" and mic == "phone") else None
            rtc_ran, rtc_res = _run_webrtc_session(
                ssock=ssock,
                webrtc_bin=webrtc_bin,
                mode=mode,
                lens=lens,
                rotation=rotation,
                mic=mic,
                quality=quality,
                bitrate=bitrate,
                view=view,
                monitor=monitor,
                send_audio=send_audio,
                fps=fps,
                session_dir=session_dir,
                emit=emit,
                stop_event=stop_event,
                watch_stdin=watch_stdin,
                stall_timeout=stall_timeout,
                heartbeat_interval=heartbeat_interval,
                h264_path=ts_path if mode == "record" else None,
                opus_path=opus_path,
                wav_path=wav_path,
                v4l2_device="" if vdev_dir else v4l2_device,
                vdev_dir=vdev_dir,
                phone_supports_controls=phone_supports_controls,
                auto_rotate=auto_rotate,
            )
            if rtc_ran:
                stopped_cleanly = rtc_res["stopped"]
                stop_reason = rtc_res.get("stop_reason")
                video_frames = rtc_res["video_frames"]
                audio_frames = rtc_res["audio_frames"]
                recording_elapsed = rtc_res["elapsed"]
                latest_stats.update(rtc_res["stats"])
                completed_streaming = True
                if mode == "record":
                    emit("saving")
                    video_path = tmp_dir / "video.ts"
                    if not video_path.exists() or not video_path.stat().st_size or not video_frames:
                        raise CompanionError("No video received. Check connection and camera access.")
                    if mic == "phone" and (not opus_path.exists() or not opus_path.stat().st_size):
                        raise CompanionError("No phone audio received. Check microphone access.")
                    expected = SHAPES[quality]
                    if rotation in ("90", "270"):
                        expected = expected[::-1]
                    _write_recovery_metadata(tmp_dir, {
                        "codec": rtc_res["codec_video"],
                        "video_file": video_path.name,
                        "audio_file": opus_path.name if opus_path else (wav_path.name if wav_path else None),
                        "width": expected[0],
                        "height": expected[1],
                        "fps": fps,
                        "mic": mic,
                        "rotation": int(rotation),
                        "transport": "webrtc",
                        "video_frames": video_frames,
                        "audio_frames": audio_frames,
                        "partial": not stopped_cleanly,
                        "stop_reason": stop_reason,
                        "mic_lead_ms": rtc_res.get("mic_lead_ms"),
                        "created_at": time.strftime("%Y-%m-%dT%H:%M:%S"),
                    })
                    final = _finalize_video_mp4(
                        folder, video_path, opus_path, wav_path, fps, recording_elapsed,
                        av_offset_ms=rtc_res["av_offset_ms"], align_audio=True,
                        video_frames=video_frames, video_duration=rtc_res["video_duration"],
                        codec=rtc_res["codec_video"], expected=expected,
                        mic_lead_ms=rtc_res.get("mic_lead_ms"),
                    )
                    shutil.rmtree(tmp_dir, ignore_errors=True)
                    tmp_dir = None
                    emit(("saved " if stopped_cleanly else "partial ") + final.name)
                    return {
                        "final": final,
                        "partial": not stopped_cleanly,
                        "stop_reason": stop_reason,
                        "video_frames": video_frames,
                        "audio_frames": audio_frames,
                        "elapsed": recording_elapsed,
                        "stats": dict(latest_stats),
                        "transport": "webrtc",
                    }
                return {
                    "stopped": stopped_cleanly,
                    "stop_reason": stop_reason,
                    "video_frames": video_frames,
                    "audio_frames": audio_frames,
                    "elapsed": recording_elapsed,
                    "stats": dict(latest_stats),
                    "transport": "webrtc",
                }
            if transport_pref == "webrtc":
                raise CompanionError("WebRTC failed to connect.")
            # If the aborted WebRTC attempt couldn't drain its stopped ack, reconnect cleanly
            # with the same pinned phone before retrying over TCP.
            if isinstance(rtc_res, dict) and rtc_res.get("needs_reconnect") and preconnected is None:
                try:
                    ssock.close()
                except OSError:
                    pass
                ssock, _record, hello = _connect_candidate(
                    tls_dir, active_store, endpoint, device_id, connect_timeout,
                )
                reconnected_for_fallback = True

        send_ctrl(ssock, {
            "type": "start",
            "mode": mode,
            "lens": lens,
            "rotation": int(rotation),
            "quality": quality,
            "bitrate_mbps": int(bitrate),
            "fps": fps,
            "audio": send_audio,
            "codec": "hevc" if phone_supports_hevc else "h264",
            "auto_rotate": bool(auto_rotate),
        })

        # Wait for `started`
        start_deadline = time.monotonic() + stall_timeout
        last_sent = time.monotonic()
        started = None
        while started is None:
            now = time.monotonic()
            if stop_event is not None and stop_event.is_set():
                try:
                    send_ctrl(ssock, {"type": "stop"})
                except OSError:
                    pass
                return {"stopped": True, "video_frames": 0, "audio_frames": 0}
            if watch_stdin:
                r_stdin, _, _ = select.select([0], [], [], 0)
                if r_stdin:
                    try:
                        send_ctrl(ssock, {"type": "stop"})
                    except OSError:
                        pass
                    return {"stopped": True, "video_frames": 0, "audio_frames": 0}
            if now >= start_deadline:
                raise CompanionError("Timed out waiting for phone to start streaming.")
            if now - last_sent >= heartbeat_interval:
                send_frame(ssock, MSG_HEARTBEAT)
                last_sent = now
            if ssock.pending() == 0:
                readable, _, _ = select.select([ssock], [], [], min(0.1, start_deadline - now))
                if not readable:
                    continue
            ssock.settimeout(max(0.5, min(stall_timeout, 5.0)))
            msg_type, _pts, payload = recv_frame(ssock)
            if msg_type == MSG_HEARTBEAT:
                continue
            if msg_type != MSG_CTRL:
                raise CompanionError("Unexpected stream data before start acknowledgement.")
            ctrl = parse_ctrl(payload)
            ctype = ctrl.get("type")
            if ctype == "error":
                raise CompanionError(_safe_peer_error(ctrl))
            if ctype == "stopped":
                raise CompanionError("Phone stopped before streaming started.")
            if ctype == "started":
                started = ctrl

        width = started.get("width")
        height = started.get("height")
        active_codec = "hevc" if started.get("codec") == "hevc" else "h264"
        fps_val = started.get("fps", 30)
        if isinstance(fps_val, int) and not isinstance(fps_val, bool) and 1 <= fps_val <= 120:
            fps = fps_val
        if mode != "test":
            expected = SHAPES[quality]
            if rotation in ("90", "270"):
                expected = expected[::-1]
            if (width, height) != expected:
                try:
                    send_ctrl(ssock, {"type": "stop"})
                except OSError:
                    pass
                raise CompanionError("Unexpected video format from phone.")
        if send_audio and not started.get("audio", False):
            try:
                send_ctrl(ssock, {"type": "stop"})
            except OSError:
                pass
            raise CompanionError("Phone microphone unavailable.")

        # Open recording files and child pipelines
        if ts_path is not None:
            ts_file = ts_path.open("wb")
            ts_muxer = _TsMuxer(ts_file, codec=active_codec)
            _write_recovery_metadata(tmp_dir, {
                "codec": active_codec,
                "video_file": ts_path.name,
                "audio_file": aac_path.name if aac_path else (wav_path.name if wav_path else None),
                "width": width,
                "height": height,
                "fps": fps,
                "mic": mic,
                "rotation": int(rotation),
                "transport": "tcp",
                "session_id": started.get("session_id"),
                "status": "recording",
                "created_at": time.strftime("%Y-%m-%dT%H:%M:%S"),
            })
        if aac_path is not None:
            aac_file = aac_path.open("wb")
            aac_gap_writer = _AudioGapWriter(aac_file) if mode == "record" else None
        if wav_path is not None:
            import capture
            mic_start_mono = time.monotonic()
            laptop_proc = sp.Popen(capture.laptop_command(wav_path, False),
                                   stdin=sp.DEVNULL, stdout=sp.DEVNULL)
        elif mode == "preview" and mic == "laptop" and monitor != "off":
            # Reuse PulseAudio local mic monitor for Companion preview sessions.
            import capture
            fmt = ["--raw", "--rate=48000", "--channels=1", "--format=s16le",
                   "--latency-msec=40", "--client-name=PhoneCam"]
            try:
                local_parec_proc = sp.Popen(
                    ["parec", "-d", capture.laptop_source(), *fmt],
                    stdin=sp.DEVNULL, stdout=sp.PIPE,
                )
                if monitor == "listen":
                    local_pacat_proc = sp.Popen(["pacat", *fmt], stdin=sp.PIPE, bufsize=0)
            except (OSError, capture.CaptureError) as exc:
                emit(f"warn mic {exc}")
            else:
                def _local_mic_loop():
                    try:
                        while not bg_stop.is_set() and local_parec_proc.poll() is None:
                            chunk = local_parec_proc.stdout.read(3840)
                            if not chunk:
                                break
                            usable = len(chunk) - (len(chunk) % 2)
                            if usable > 0:
                                local_peak_state["samples"] += usable // 2
                                peak = max((abs(s) for s in memoryview(chunk[:usable]).cast("h")), default=0)
                                if peak > local_peak_state["value"]:
                                    local_peak_state["value"] = peak
                                if session_dir:
                                    _publish_atomic(session_dir, "peak", str(peak).encode("ascii"))
                            if local_pacat_proc is not None and local_pacat_proc.stdin is not None:
                                try:
                                    local_pacat_proc.stdin.write(chunk)
                                except (BrokenPipeError, OSError, ValueError):
                                    pass
                    finally:
                        try:
                            local_parec_proc.stdout.close()
                        except OSError:
                            pass

                local_monitor_thread = threading.Thread(target=_local_mic_loop, daemon=True)
                local_monitor_thread.start()

        _last_kf_req = [0.0]

        def _req_keyframe_throttled():
            if not phone_supports_controls:
                return
            now_kf = time.monotonic()
            if now_kf - _last_kf_req[0] < 0.4:
                return
            _last_kf_req[0] = now_kf
            try:
                send_ctrl(ssock, {"type": "request_keyframe"})
            except OSError:
                pass

        if mode != "test" and view == "embedded" and session_dir:
            preview_scale = 1.0
            raw_scale = os.environ.get("PHONECAM_PREVIEW_SCALE", "").strip()
            if raw_scale:
                try:
                    val = float(raw_scale)
                    if 0.25 <= val <= 1.0:
                        preview_scale = val
                except ValueError:
                    pass
            prev_w = max(2, (int(width * preview_scale) // 2) * 2)
            prev_h = max(2, (int(height * preview_scale) // 2) * 2)
            video_proc = sp.Popen(
                build_preview_ffmpeg_cmd(codec=active_codec, width=prev_w, height=prev_h),
                stdin=sp.PIPE, stdout=sp.PIPE, stderr=sp.DEVNULL, bufsize=0,
            )
            video_feeder = _PreviewVideoFeeder(video_proc.stdin, maxsize=3,
                                               on_drop=_req_keyframe_throttled,
                                               codec=active_codec)
            video_reader = threading.Thread(
                target=_preview_reader,
                args=(video_proc.stdout, prev_w * prev_h * 4, session_dir, bg_stop),
                daemon=True,
            )
            video_reader.start()
        elif mode != "test" and view == "separate":
            title = "PhoneCam Recording" if mode == "record" else "PhoneCam Preview"
            video_proc = sp.Popen(
                build_separate_ffplay_cmd(title=title, codec=active_codec),
                stdin=sp.PIPE, stdout=sp.DEVNULL, stderr=sp.DEVNULL,
            )
            video_feeder = _PreviewVideoFeeder(video_proc.stdin, maxsize=3,
                                               on_drop=_req_keyframe_throttled,
                                               codec=active_codec)
        if mode != "test" and vdev_dir and view == "separate":
            try:
                dst_w, dst_h = load_vdev_meta(vdev_dir)
                vcam_sock_feeder = _VdevSocketFeeder(Path(vdev_dir) / "video.sock", maxsize=2)
                vcam_proc = sp.Popen(
                    build_vcam_sock_ffmpeg_cmd(codec=active_codec, dst_w=dst_w, dst_h=dst_h),
                    stdin=sp.PIPE, stdout=sp.PIPE, stderr=sp.DEVNULL, bufsize=0,
                )
                vcam_feeder = _PreviewVideoFeeder(vcam_proc.stdin, maxsize=3,
                                                  on_drop=_req_keyframe_throttled,
                                                  codec=active_codec)
                vcam_sock_reader = threading.Thread(
                    target=_yuyv_sock_reader,
                    args=(vcam_proc.stdout, dst_w * dst_h * 2, vcam_sock_feeder, bg_stop),
                    daemon=True,
                )
                vcam_sock_reader.start()
            except OSError:
                vcam_proc = None
                vcam_feeder = None
                if vcam_sock_feeder is not None:
                    vcam_sock_feeder.close(timeout=0.5)
                    vcam_sock_feeder = None
        elif mode != "test" and v4l2_device and not vdev_dir:
            try:
                vcam_proc = sp.Popen(
                    build_v4l2_ffmpeg_cmd(
                        codec=active_codec, width=width, height=height, v4l2_device=v4l2_device,
                    ),
                    stdin=sp.PIPE, stdout=sp.DEVNULL, stderr=sp.DEVNULL,
                )
                vcam_feeder = _PreviewVideoFeeder(vcam_proc.stdin, maxsize=3,
                                                  on_drop=_req_keyframe_throttled,
                                                  codec=active_codec)
            except OSError:
                vcam_proc = None
                vcam_feeder = None

        metering = mode in ("test", "record") or monitor != "off"
        need_vmic = bool(vdev_dir) and send_audio and mode != "test"
        need_audio_decode = send_audio and (metering or need_vmic or (mode == "preview" and monitor == "listen"))
        if need_audio_decode:
            if mode == "preview" and monitor == "listen":
                player_proc = sp.Popen(
                    build_pacat_cmd(),
                    stdin=sp.PIPE, stdout=sp.DEVNULL, stderr=sp.DEVNULL,
                )
                player_feeder = _PipeFeeder(player_proc.stdin, maxsize=64, drop_on_full=True)
            if need_vmic:
                vmic_feeder = _VdevSocketFeeder(Path(vdev_dir) / "audio.sock", maxsize=12)
            audio_proc = sp.Popen(
                build_audio_decode_cmd(),
                stdin=sp.PIPE, stdout=sp.PIPE, stderr=sp.DEVNULL, bufsize=0,
            )
            audio_feeder = _PipeFeeder(audio_proc.stdin, maxsize=64, drop_on_full=(mode != "test"))
            audio_reader = threading.Thread(
                target=_audio_reader,
                args=(audio_proc.stdout, session_dir, peak_state, player_feeder, bg_stop, vmic_feeder),
                daemon=True,
            )
            audio_reader.start()

        # Main streaming loop
        recording_began = time.monotonic()
        last_recv = recording_began
        last_video_recv = recording_began
        last_audio_recv = recording_began
        first_video_deadline = recording_began + stall_timeout
        last_sent = recording_began
        last_stats_report = recording_began
        last_disk_check = recording_began
        last_sec = -1
        last_level_report = 0.0
        stop_requested = False
        drain_deadline = None
        stdin_reader = _StdinCommandReader(0) if watch_stdin else None
        ctrl_dispatcher = _ControlDispatcher(ssock, phone_supports_controls, emit, session_dir=session_dir)
        warned_preview_fail = False
        warned_vcam_fail = False
        warned_low_disk = False
        reserve_bytes = _recording_reserve_bytes(bitrate) if mode == "record" else 0
        latest_stats["transport"] = "tcp"
        latest_stats["codec_video"] = active_codec

        while True:
            now = time.monotonic()
            ctrl_dispatcher.flush(force=False)
            elapsed_f = now - recording_began
            elapsed_i = int(elapsed_f)
            if elapsed_i != last_sec:
                emit(f"{started_label} {elapsed_i}")
                last_sec = elapsed_i

            if metering and now - last_level_report >= 0.065:
                if wav_path is not None:
                    peak_val = _laptop_mic_level(wav_path)
                    emit(f"level {60 + _level_db(peak_val)}")
                elif mode == "preview" and mic == "laptop":
                    if local_peak_state["samples"] > 0:
                        peak_val = local_peak_state["value"]
                        local_peak_state["value"] = 0
                        emit(f"level {60 + _level_db(peak_val)}")
                else:
                    peak_val = peak_state["value"]
                    emit(f"level {60 + _level_db(peak_val)}")
                last_level_report = now

            if mode == "test" and not stop_requested and elapsed_f >= 12.0:
                raise CompanionError("Microphone test timed out.")

            if laptop_proc is not None and laptop_proc.poll() is not None:
                raise CompanionError("Laptop mic stopped. Check Sound settings.")

            # Report independent preview / virtual webcam failures without killing recording.
            if not warned_preview_fail and video_proc is not None and video_proc.poll() is not None:
                warned_preview_fail = True
                emit("warn preview Preview decoder stopped.")
            if not warned_vcam_fail and vcam_proc is not None and vcam_proc.poll() is not None:
                warned_vcam_fail = True
                latest_stats["vcam_failed"] = True
                emit("warn vcam Virtual camera output stopped.")

            # Continuous disk-space monitoring during recording.
            if mode == "record" and folder is not None and not stop_requested and (now - last_disk_check) >= 2.0:
                last_disk_check = now
                obs_mbps = (latest_stats.get("bitrate_kbps", 0) / 1000.0) or float(bitrate)
                free_min, free_bytes = _estimate_free_minutes(folder, obs_mbps)
                if free_bytes < reserve_bytes:
                    stop_requested = True
                    stop_reason = "disk_low"
                    drain_deadline = now + 2.0
                    emit("warn disk Low disk space; stopping recording safely.")
                    try:
                        send_ctrl(ssock, {"type": "stop"})
                    except (ssl.SSLError, OSError):
                        break
                elif free_min is not None and free_min < 2.0 and not warned_low_disk:
                    warned_low_disk = True
                    emit(f"warn disk Low disk space (~{free_min:.1f} min remaining).")

            # Publish 1 Hz TCP link statistics alongside phone telemetry.
            if mode != "test" and (now - last_stats_report) >= 1.0:
                dt = max(0.05, now - last_stats_report)
                recv_fps = round(video_frames_window / dt, 1)
                kbps = int(round(video_bytes_window * 8.0 / dt / 1000.0))
                video_frames_window = 0
                video_bytes_window = 0
                last_stats_report = now
                latest_stats["received_fps"] = recv_fps
                latest_stats["fps"] = recv_fps
                latest_stats["bitrate_kbps"] = kbps
                latest_stats["last_frame_age_ms"] = int((now - last_video_recv) * 1000) if video_frames > 0 else None
                if session_dir:
                    _publish_atomic(
                        session_dir, "stats",
                        json.dumps(latest_stats, separators=(",", ":"), sort_keys=True).encode("utf-8"),
                    )
                if kbps > 0:
                    rtt = latest_stats.get("rtt_ms")
                    rtt_label = "RTT pending" if rtt is None else f"{rtt} ms RTT"
                    drops = latest_stats.get("dropped", 0)
                    emit(f"link {kbps / 1000:.1f} Mbps  ·  {recv_fps:.0f} fps"
                         f"  ·  {rtt_label}  ·  {drops} drop")

            if not stop_requested:
                should_stop = False
                if stop_event is not None and stop_event.is_set():
                    should_stop = True
                elif stdin_reader is not None:
                    r_stdin, _, _ = select.select([0], [], [], 0)
                    if r_stdin:
                        should_stop, cmds = stdin_reader.poll()
                        for c in cmds:
                            ctrl_dispatcher.submit(c)
                if should_stop:
                    stop_requested = True
                    drain_deadline = now + (3.5 if mode == "record" else 2.0)
                    try:
                        send_ctrl(ssock, {"type": "stop"})
                    except (ssl.SSLError, OSError):
                        stop_reason = "disconnect_during_stop"
                        break

            if stop_requested and now >= drain_deadline:
                stop_reason = stop_reason or "drain_timeout"
                break

            # Separate media watchdog: heartbeats never mask a dead camera.
            if not stop_requested and mode != "test":
                if video_frames == 0 and now >= first_video_deadline:
                    raise CompanionError("Connection timed out waiting for first video frame.")
                if video_frames > 0 and now - last_video_recv >= stall_timeout:
                    raise CompanionError("Video stalled: no frames received.")

            if not stop_requested and now - last_recv >= stall_timeout:
                raise CompanionError(
                    "Connection timed out: no frames or heartbeat received."
                )

            if not stop_requested and now - last_sent >= heartbeat_interval:
                try:
                    send_frame(ssock, MSG_HEARTBEAT)
                    last_sent = now
                except (ssl.SSLError, OSError):
                    raise CompanionError("Connection lost while sending heartbeat.") from None

            if ssock.pending() == 0:
                wait_limit = ctrl_dispatcher.next_wait(0.065 if metering else 0.1)
                if stop_requested:
                    wait_limit = min(wait_limit, max(0.01, drain_deadline - now))
                fds = [ssock]
                if stdin_reader is not None and not stop_requested:
                    fds.append(0)
                readable, _, _ = select.select(fds, [], [], wait_limit)
                if not readable:
                    continue
                if 0 in readable and not stop_requested:
                    should_stop, cmds = stdin_reader.poll()
                    for c in cmds:
                        ctrl_dispatcher.submit(c)
                    if should_stop:
                        stop_requested = True
                        drain_deadline = time.monotonic() + (3.5 if mode == "record" else 2.0)
                        try:
                            send_ctrl(ssock, {"type": "stop"})
                        except (ssl.SSLError, OSError):
                            stop_reason = "disconnect_during_stop"
                            break
                    if ssock not in readable:
                        continue

            sock_timeout = max(0.5, min(stall_timeout, 5.0))
            ssock.settimeout(sock_timeout)
            try:
                msg_type, pts_us, payload = recv_frame(ssock)
            except EOFError:
                if stop_requested:
                    stop_reason = stop_reason or "eof_before_ack"
                    break
                if mode == "test" and audio_frames > 0:
                    stopped_cleanly = True
                    stop_reason = "requested"
                    break
                raise CompanionError("Phone disconnected unexpectedly.") from None
            except (TimeoutError, ssl.SSLError, OSError):
                if stop_requested:
                    stop_reason = stop_reason or "drain_timeout"
                    break
                raise CompanionError(
                    "Connection timed out: no frames or heartbeat received."
                ) from None

            last_recv = time.monotonic()
            if msg_type == MSG_HEARTBEAT:
                continue
            if msg_type == MSG_VIDEO:
                video_frames += 1
                video_frames_window += 1
                video_bytes_window += len(payload)
                last_video_recv = last_recv
                if video_start_mono is None:
                    video_start_mono = last_recv
                if first_video_pts is None:
                    first_video_pts = pts_us
                last_video_pts = pts_us
                if ts_muxer is not None:
                    ts_muxer.write(payload, pts_us, is_key=is_video_keyframe(payload, active_codec))
                if video_feeder is not None:
                    video_feeder.put(payload)
                if vcam_feeder is not None:
                    vcam_feeder.put(payload)
            elif msg_type == MSG_AUDIO:
                audio_frames += 1
                last_audio_recv = last_recv
                if first_audio_pts is None:
                    first_audio_pts = pts_us
                last_audio_pts = pts_us
                if aac_gap_writer is not None:
                    aac_gap_writer.write(payload, pts_us)
                elif aac_file is not None:
                    aac_file.write(payload)
                if audio_feeder is not None:
                    audio_feeder.put(payload)
            elif msg_type == MSG_CTRL:
                ctrl = parse_ctrl(payload)
                ctype = ctrl.get("type")
                if ctype == "stats":
                    parsed_stats = _parse_stats_ctrl(ctrl)
                    if parsed_stats:
                        if "fps" in parsed_stats:
                            parsed_stats["capture_fps"] = parsed_stats.pop("fps")
                        latest_stats.update(parsed_stats)
                        if session_dir:
                            _publish_atomic(
                                session_dir,
                                "stats",
                                json.dumps(latest_stats, separators=(",", ":"), sort_keys=True).encode("utf-8"),
                            )
                elif ctype == "camera_state":
                    ctrl_dispatcher.handle_peer_state(ctrl, is_ack=False)
                elif ctype == "control_ok":
                    if isinstance(ctrl.get("state"), dict):
                        ctrl_dispatcher.handle_peer_state(
                            ctrl["state"], is_ack=True, cmd=ctrl.get("cmd"),
                        )
                elif ctype == "stopped":
                    reason = ctrl.get("reason", "requested")
                    stop_reason = reason
                    drained_ok = ctrl.get("drained", True) is not False
                    if reason in ("requested", "user_stopped") and drained_ok:
                        stopped_cleanly = True
                    else:
                        stopped_cleanly = False
                        if reason not in ("requested", "user_stopped"):
                            emit(f"warn stream Phone stopped: {reason}")
                    break
                elif ctype == "error":
                    stop_reason = ctrl.get("code", "error")
                    if stop_requested:
                        stopped_cleanly = False
                        emit(f"warn stream {_safe_peer_error(ctrl)}")
                        break
                    raise CompanionError(_safe_peer_error(ctrl))

        recording_elapsed = time.monotonic() - recording_began
        completed_streaming = True
    finally:
        bg_stop.set()
        try:
            ssock.close()
        except OSError:
            pass
        if ts_file is not None:
            try:
                ts_file.flush()
                ts_file.close()
            except OSError:
                pass
        if h264_file is not None:
            try:
                h264_file.flush()
                h264_file.close()
            except OSError:
                pass
        if aac_file is not None:
            try:
                aac_file.flush()
                aac_file.close()
            except OSError:
                pass
        _stop_proc(laptop_proc, signal.SIGINT, timeout=6.0)
        _stop_proc(local_parec_proc, signal.SIGTERM, timeout=2.0)
        _stop_proc(local_pacat_proc, signal.SIGTERM, timeout=2.0)
        if local_monitor_thread is not None:
            local_monitor_thread.join(timeout=1.0)
        if video_feeder is not None:
            video_feeder.close(timeout=2.0)
        if video_proc is not None:
            _stop_proc(video_proc, signal.SIGTERM, timeout=2.0)
        if video_reader is not None:
            video_reader.join(timeout=2.0)
        if vcam_feeder is not None:
            vcam_feeder.close(timeout=2.0)
        if vcam_proc is not None:
            _stop_proc(vcam_proc, signal.SIGTERM, timeout=2.0)
        if vcam_sock_reader is not None:
            vcam_sock_reader.join(timeout=1.5)
        if vcam_sock_feeder is not None:
            vcam_sock_feeder.close(timeout=1.0)
        if audio_feeder is not None:
            audio_feeder.close(timeout=2.0)
        if audio_proc is not None:
            _stop_proc(audio_proc, signal.SIGTERM, timeout=2.0)
        if audio_reader is not None:
            audio_reader.join(timeout=2.0)
        if vmic_feeder is not None:
            vmic_feeder.close(timeout=1.0)
        if player_feeder is not None:
            player_feeder.close(timeout=2.0)
        if player_proc is not None:
            _stop_proc(player_proc, signal.SIGTERM, timeout=2.0)
        if tmp_dir is not None and not completed_streaming:
            has_video = any(path and path.exists() and path.stat().st_size > 0
                            for path in (h264_path, ts_path))
            if mode != "record" or not has_video:
                shutil.rmtree(tmp_dir, ignore_errors=True)

    if mode == "preview":
        return {
            "stopped": stopped_cleanly,
            "stop_reason": stop_reason,
            "video_frames": video_frames,
            "audio_frames": audio_frames,
            "elapsed": recording_elapsed,
            "stats": dict(latest_stats),
            "reconnected_for_fallback": reconnected_for_fallback,
        }

    if mode == "test":
        try:
            if not aac_path or not aac_path.exists() or aac_path.stat().st_size == 0:
                raise CompanionError("Mic test failed. Check microphone access.")
            peak_db = None
            if play_test_audio:
                peak_db = _run_mic_test_playback(aac_path, emit, stop_event, watch_stdin)
            else:
                stats = sp.run(
                    ["ffmpeg", "-nostdin", "-i", str(aac_path), "-af", "volumedetect",
                     "-f", "null", "-"],
                    check=True, stdin=sp.DEVNULL, capture_output=True, text=True, timeout=10,
                )
                peak_match = re.search(r"max_volume:\s+([-\d.]+) dB", stats.stderr)
                if not peak_match or float(peak_match.group(1)) < -65:
                    raise CompanionError("Almost silent. Check the mic and try again.")
                peak_db = peak_match.group(1)
                emit(f"tested Peak: {peak_db} dBFS")
            return {"stopped": stopped_cleanly, "audio_frames": audio_frames, "peak_db": peak_db}
        finally:
            if tmp_dir is not None:
                shutil.rmtree(tmp_dir, ignore_errors=True)

    # mode == "record"
    emit("saving")
    try:
        if ts_path is None or not ts_path.exists() or ts_path.stat().st_size == 0 or not video_frames:
            raise CompanionError("No video received. Check connection and camera access.")
        if mic == "phone" and (aac_path is None or not aac_path.exists() or aac_path.stat().st_size == 0):
            raise CompanionError("No phone audio received. Check microphone access.")
        expected = SHAPES[quality]
        if rotation in ("90", "270"):
            expected = expected[::-1]
        muxed_frames = ts_muxer.frame_count if ts_muxer is not None else video_frames
        video_duration = (ts_muxer.pts_90k / 90000.0 + 1.0 / float(fps)) if ts_muxer is not None else None
        offset_ms = (first_audio_pts - first_video_pts) // 1000 if (first_audio_pts is not None and first_video_pts is not None) else 0
        mic_lead_ms = None
        if mic_start_mono is not None and video_start_mono is not None:
            mic_lead_ms = max(0, round((video_start_mono - mic_start_mono) * 1000))
        _write_recovery_metadata(tmp_dir, {
            "codec": active_codec,
            "video_file": ts_path.name,
            "audio_file": aac_path.name if aac_path else (wav_path.name if wav_path else None),
            "width": expected[0],
            "height": expected[1],
            "fps": fps,
            "mic": mic,
            "rotation": int(rotation),
            "transport": "tcp",
            "video_frames": muxed_frames,
            "audio_frames": audio_frames,
            "audio_gap_frames": aac_gap_writer.inserted_silence_frames if aac_gap_writer is not None else 0,
            "audio_gap_ms": aac_gap_writer.inserted_silence_ms if aac_gap_writer is not None else 0,
            "partial": not stopped_cleanly,
            "stop_reason": stop_reason,
            "video_duration": video_duration,
            "av_offset_ms": offset_ms,
            "mic_lead_ms": mic_lead_ms,
            "created_at": time.strftime("%Y-%m-%dT%H:%M:%S"),
        })
        final = _finalize_video_mp4(
            folder, ts_path, aac_path, wav_path, fps, recording_elapsed,
            av_offset_ms=offset_ms, align_audio=True, video_frames=muxed_frames,
            video_duration=video_duration, codec=active_codec, expected=expected,
            mic_lead_ms=mic_lead_ms,
        )
    except Exception as exc:
        has_video = any(p is not None and p.exists() and p.stat().st_size > 0 for p in (ts_path, h264_path))
        if not has_video and tmp_dir is not None:
            shutil.rmtree(tmp_dir, ignore_errors=True)
        if isinstance(exc, CompanionError):
            raise
        if isinstance(exc, (OSError, ValueError, KeyError, sp.SubprocessError)):
            print(getattr(exc, "stderr", None) or exc, file=sys.stderr)
            raise CompanionError("Save failed. Check Recovery files in the folder.") from exc
        raise
    if tmp_dir is not None:
        shutil.rmtree(tmp_dir, ignore_errors=True)
    emit(("saved " if stopped_cleanly else "partial ") + final.name)
    return {
        "final": final,
        "partial": not stopped_cleanly,
        "stop_reason": stop_reason,
        "video_frames": video_frames,
        "audio_frames": audio_frames,
        "first_video_pts": first_video_pts,
        "last_video_pts": last_video_pts,
        "first_audio_pts": first_audio_pts,
        "last_audio_pts": last_audio_pts,
        "elapsed": recording_elapsed,
        "stats": dict(latest_stats),
    }


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------

def _pop_option(args, flag, takes_value=True):
    """Extract optional flag from argv list cleanly."""
    if flag not in args:
        return None if takes_value else False
    idx = args.index(flag)
    if takes_value:
        if idx + 1 >= len(args):
            raise CompanionError(f"Missing value for {flag}.")
        value = args[idx + 1]
        del args[idx:idx + 2]
        return value
    del args[idx]
    return True


def _parse_timeout(raw, default):
    if raw is None:
        return default
    try:
        value = float(raw)
    except ValueError:
        raise CompanionError("Invalid timeout value.") from None
    if not math.isfinite(value) or value <= 0 or value > 3600:
        raise CompanionError("Invalid timeout value.")
    return value


def _parse_port(raw, default=DEFAULT_PORT):
    if raw is None:
        return default
    if not raw.isdigit() or (len(raw) > 1 and raw.startswith("0")):
        raise CompanionError("Invalid port.")
    value = int(raw)
    if not valid_port(value):
        raise CompanionError("Invalid port.")
    return value


def _cli_identity(args):
    tls_dir = _pop_option(args, "--tls-dir")
    if args:
        raise CompanionError("Unexpected arguments for identity.")
    cert_path, key_path, fp = ensure_identity(tls_dir)
    _default_report(json.dumps({
        "cert_path": str(cert_path),
        "key_path": str(key_path),
        "sha256": fp,
        "device_id": fp[:16],
    }, separators=(",", ":")))


def _cli_status(args):
    tls_dir = _pop_option(args, "--tls-dir")
    if args:
        raise CompanionError("Unexpected arguments for status.")
    store = PairedStore(tls_dir)
    primary = store.primary()
    devices = []
    for rec in store.all():
        devices.append({
            "device_id": rec["device_id"],
            "name": rec["name"],
            "sha256": rec["sha256"],
            "last_ips": rec["last_ips"],
            "port": rec["port"],
            "paired_at": rec["paired_at"],
        })
    primary_out = None
    if primary is not None:
        primary_out = {
            "device_id": primary["device_id"],
            "name": primary["name"],
            "sha256": primary["sha256"],
            "last_ips": primary["last_ips"],
            "port": primary["port"],
            "paired_at": primary["paired_at"],
        }
    _default_report(json.dumps({
        "paired": primary_out is not None,
        "device": primary_out,
        "devices": devices,
    }, separators=(",", ":")))


def _cli_discover(args):
    tls_dir = _pop_option(args, "--tls-dir")
    explicit = _pop_option(args, "--explicit") or ""
    timeout = _parse_timeout(_pop_option(args, "--timeout"), 2.5)
    if args:
        raise CompanionError("Unexpected arguments for discover.")
    store = PairedStore(tls_dir)
    gw = default_gateway()
    mdns = mdns_discover(timeout=timeout)
    cands = candidate_endpoints(store, explicit=explicit, gateway=gw, mdns=mdns)
    _default_report(json.dumps({
        "gateway": gw,
        "mdns": mdns,
        "candidates": [{"ip": ip, "port": port, "source": src} for ip, port, src in cands],
    }, separators=(",", ":")))


def _resolve_cli_endpoint(ip_opt, port_opt, store):
    if ip_opt:
        if ":" in ip_opt:
            host, port = parse_endpoint(ip_opt)
            if port_opt is not None:
                port = _parse_port(port_opt)
            return [(host, port, "explicit")]
        port = _parse_port(port_opt)
        if not valid_host(ip_opt):
            raise CompanionError("Invalid phone address.")
        return [(ip_opt, port, "explicit")]
    default_p = _parse_port(port_opt)
    return candidate_endpoints(store, default_port=default_p)


def _cli_probe(args):
    tls_dir = _pop_option(args, "--tls-dir")
    explicit = _pop_option(args, "--explicit") or ""
    device_id = _pop_option(args, "--device-id")
    timeout = _parse_timeout(_pop_option(args, "--timeout"), 2.0)
    if args:
        raise CompanionError("Unexpected arguments for probe.")
    store = PairedStore(tls_dir)
    target = store.get(device_id) if device_id is not None else store.primary()
    if target is None:
        _default_report(json.dumps({"state": "unpaired"}, separators=(",", ":")))
        return
    try:
        candidates = candidate_endpoints(store, explicit=explicit)
    except CompanionError as exc:
        _default_report(json.dumps({
            "state": "error",
            "name": target["name"],
            "device_id": target["device_id"],
            "message": str(exc),
        }, separators=(",", ":")))
        return
    last_err = ""
    for ip, port, source in candidates:
        try:
            ssock, updated, _hello = connect_paired(
                tls_dir, store, ip, port, device_id=target["device_id"], timeout=timeout,
            )
            try:
                ssock.close()
            except OSError:
                pass
            _default_report(json.dumps({
                "state": "ready",
                "device_id": updated["device_id"],
                "name": updated["name"],
                "ip": ip,
                "port": port,
                "source": source,
            }, separators=(",", ":")))
            return
        except CompanionError as exc:
            last_err = str(exc)
            if explicit or "does not match paired" in last_err.lower():
                break
    _default_report(json.dumps({
        "state": "missing",
        "device_id": target["device_id"],
        "name": target["name"],
        "message": last_err,
    }, separators=(",", ":")))


def _cli_pair_code(args):
    tls_dir = _pop_option(args, "--tls-dir")
    ip_opt = _pop_option(args, "--ip")
    port_opt = _pop_option(args, "--port")
    code = _pop_option(args, "--code")
    timeout = _parse_timeout(_pop_option(args, "--timeout"), 10.0)
    if args:
        raise CompanionError("Unexpected arguments for pair-code.")
    if code is None:
        code = sys.stdin.readline().strip()
    if not _CODE6_RE.fullmatch(code):
        raise CompanionError("Pairing code must be 6 digits.")

    store = PairedStore(tls_dir)
    candidates = _resolve_cli_endpoint(ip_opt, port_opt, store)
    if not candidates:
        raise CompanionError("No phone address found. Enter the phone IP:port.")
    last_err = None
    for ip, port, _source in candidates:
        try:
            rec = pair_with_phone(tls_dir, store, ip, port, code=code, timeout=timeout)
            fp_short = rec.get("sha256", "")[:12]
            _default_report(f"paired to {rec['name']} ({ip}:{port}) [{fp_short}]")
            return
        except CompanionError as exc:
            last_err = exc
            msg = str(exc).lower()
            if ip_opt or "rejected" in msg or "fingerprint mismatch" in msg or "6 digits" in msg:
                raise
    raise last_err or CompanionError("Could not reach phone for pairing.")


def _cli_unpair(args):
    tls_dir = _pop_option(args, "--tls-dir")
    device_id = _pop_option(args, "--device-id")
    remove_all = _pop_option(args, "--all", takes_value=False)
    if args:
        raise CompanionError("Unexpected arguments for unpair.")
    store = PairedStore(tls_dir)
    if remove_all:
        records = store.all()
        for rec in records:
            store.remove(rec["device_id"])
        _default_report("unpaired all" if records else "not paired")
        return
    if device_id is not None:
        if not unpair(store, device_id):
            raise CompanionError("Paired device not found.")
        _default_report(f"unpaired {device_id}")
        return
    primary = store.primary()
    if primary is None:
        _default_report("not paired")
        return
    unpair(store, primary["device_id"])
    _default_report(f"unpaired {primary['device_id']}")


def _cli_session(args):
    tls_dir = _pop_option(args, "--tls-dir")
    device_id = _pop_option(args, "--device-id")
    output_dir = _pop_option(args, "--output-dir")
    v4l2_device = _pop_option(args, "--v4l2-dev") or ""
    vdev_dir = _pop_option(args, "--vdev-dir") or ""
    auto_rotate = _pop_option(args, "--auto-rotate", takes_value=False)
    if len(args) == 8:
        mode, lens, rotation, mic, quality, bitrate, view, monitor = args
        endpoint = ""
    elif len(args) == 9:
        mode, lens, rotation, mic, quality, bitrate, view, monitor, endpoint = args
    else:
        raise CompanionError("Invalid session options.")
    _validate_session_options(mode, lens, rotation, mic, quality, bitrate, view, monitor)
    if endpoint:
        parse_endpoint(endpoint)
    if v4l2_device and not valid_v4l2_device(v4l2_device):
        raise CompanionError("Invalid virtual camera device.")
    if vdev_dir and not valid_vdev_dir(vdev_dir):
        raise CompanionError("Invalid virtual device directory.")
    with tempfile.TemporaryDirectory(prefix="phonecam-", dir="/dev/shm") as session:
        _default_report(f"source {session}")
        run_session(
            mode, lens, rotation, mic, quality, bitrate, view, monitor,
            endpoint=endpoint,
            session_dir=session,
            tls_dir=tls_dir,
            device_id=device_id,
            watch_stdin=True,
            output_dir=output_dir,
            v4l2_device=v4l2_device,
            vdev_dir=vdev_dir,
            auto_rotate=auto_rotate,
        )


def _cli_recovery(args):
    output_dir = _pop_option(args, "--output-dir")
    if args:
        raise CompanionError("Unexpected arguments for recovery.")
    items = list_recovery_folders(output_dir)
    _default_report(json.dumps({"folders": items}, separators=(",", ":")))


def _cli_recover(args):
    discard = _pop_option(args, "--discard", takes_value=False)
    output_dir = _pop_option(args, "--output-dir")
    if len(args) != 1:
        raise CompanionError("Specify one recovery folder path.")
    target = Path(args[0]).resolve()
    if not target.is_dir() or not target.name.startswith("Recovery-"):
        raise CompanionError("Invalid recovery folder.")
    if discard:
        shutil.rmtree(target)
        _default_report(f"discarded {target.name}")
        return
    folder = Path(output_dir) if output_dir is not None else target.parent
    meta = {}
    meta_path = target / "session.json"
    if meta_path.is_file():
        meta = json.loads(meta_path.read_text(encoding="utf-8"))
    video_name = meta.get("video_file")
    video_path = (target / video_name) if video_name else None
    if video_path is None or not video_path.is_file():
        for cand in ("video.ts", "video.hevc", "video.h264"):
            if (target / cand).is_file():
                video_path = target / cand
                break
    if video_path is None or not video_path.is_file():
        raise CompanionError("No video data found in recovery folder.")
    audio_name = meta.get("audio_file")
    audio_path = (target / audio_name) if audio_name and (target / audio_name).is_file() else None
    wav_path = (target / "mic.wav") if (target / "mic.wav").is_file() else None
    if audio_path is None and wav_path is None:
        for cand in ("audio.opus.ogg", "audio.aac"):
            if (target / cand).is_file():
                audio_path = target / cand
                break
    fps = float(meta.get("fps") or 30)
    codec = meta.get("codec") or ("hevc" if video_path.suffix == ".hevc" else "h264")
    expected = None
    if meta.get("width") and meta.get("height"):
        expected = (int(meta["width"]), int(meta["height"]))
    elapsed = max(float(meta.get("video_duration") or 0), 60.0)
    final = _finalize_video_mp4(
        folder, video_path, audio_path, wav_path, fps, elapsed,
        av_offset_ms=int(meta.get("av_offset_ms") or 0),
        align_audio=bool(meta.get("video_duration")),
        video_frames=int(meta.get("video_frames") or 0),
        video_duration=meta.get("video_duration"),
        codec=codec, expected=expected,
        mic_lead_ms=meta.get("mic_lead_ms"),
    )
    shutil.rmtree(target)
    _default_report(f"partial {final.name}")


def main(argv=None):
    os.umask(0o077)
    args = list(sys.argv[1:] if argv is None else argv)
    try:
        if not args:
            raise CompanionError("Missing subcommand.")
        cmd, rest = args[0], args[1:]
        if cmd == "identity":
            _cli_identity(rest)
        elif cmd == "status":
            _cli_status(rest)
        elif cmd == "discover":
            _cli_discover(rest)
        elif cmd == "probe":
            _cli_probe(rest)
        elif cmd == "pair-code":
            _cli_pair_code(rest)
        elif cmd == "unpair":
            _cli_unpair(rest)
        elif cmd == "session":
            _cli_session(rest)
        elif cmd == "recovery":
            _cli_recovery(rest)
        elif cmd == "recover":
            _cli_recover(rest)
        else:
            raise CompanionError(f"Unknown subcommand: {cmd}")
    except CompanionError as exc:
        _default_report(f"error {exc}")
        return 1
    except FileNotFoundError as exc:
        name = Path(exc.filename).name if exc.filename else "file"
        _default_report(f"error Missing: {name}")
        return 1
    except (OSError, ValueError, sp.SubprocessError, KeyError) as exc:
        print(exc, file=sys.stderr)
        _default_report("error Companion command failed.")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
