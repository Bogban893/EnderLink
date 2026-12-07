#!/usr/bin/env python3
"""Prepare an isolated LAN Headscale/DERP stand in network-helper/build."""

import argparse
import ipaddress
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile


ROOT = Path(__file__).resolve().parents[1]
STAND = ROOT / "build" / "lan-stand"
SERVER = STAND / "server"
CLIENTS = STAND / "clients"
CLIENT_NAMES = ("windows", "linux", "linux2")


def run(*args, capture=False, quiet=False):
    return subprocess.run(args, check=True, text=True, capture_output=capture or quiet)


def compose(*args, capture=False):
    return run("docker", "compose", "-p", "enderlink-lan", "-f",
               str(SERVER / "compose.yaml"), *args, capture=capture)


def address(value):
    parsed = ipaddress.ip_address(value)
    if not isinstance(parsed, ipaddress.IPv4Address) or parsed.is_unspecified or parsed.is_loopback:
        raise ValueError("specify the LAN server's non-loopback IPv4 address")
    return str(parsed)


def certificate(ip, create_ca):
    certs = SERVER / "certs"
    certs.mkdir(parents=True, exist_ok=True)
    ca_dir = STAND / "ca"
    ca_dir.mkdir(parents=True, exist_ok=True)
    ca_key = ca_dir / "lan-ca.key"
    ca_cert = ca_dir / "lan-ca.pem"
    if create_ca:
        run("openssl", "req", "-x509", "-newkey", "rsa:3072", "-sha256",
            "-nodes", "-days", "365", "-subj", "/CN=EnderLink LAN test CA",
            "-keyout", str(ca_key), "-out", str(ca_cert), quiet=True)
    elif not ca_key.is_file() or not ca_cert.is_file():
        raise RuntimeError("LAN CA is missing; refusing to replace client trust")
    with tempfile.TemporaryDirectory(dir=certs) as temporary:
        temporary = Path(temporary)
        key = temporary / "privkey.pem"
        csr = temporary / "server.csr"
        ext = temporary / "server.ext"
        cert = temporary / "fullchain.pem"
        ext.write_text(f"subjectAltName=IP:{ip}\nextendedKeyUsage=serverAuth\n", encoding="ascii")
        run("openssl", "req", "-new", "-newkey", "rsa:3072", "-sha256",
            "-nodes", "-subj", "/CN=EnderLink LAN server", "-keyout", str(key),
            "-out", str(csr), quiet=True)
        run("openssl", "x509", "-req", "-sha256", "-days", "30",
            "-in", str(csr), "-CA", str(ca_cert), "-CAkey", str(ca_key),
            "-CAcreateserial", "-extfile", str(ext),
            "-out", str(cert), quiet=True)
        run("openssl", "verify", "-CAfile", str(ca_cert), "-verify_ip", ip,
            str(cert), quiet=True)
        os.replace(key, certs / "privkey.pem")
        os.replace(cert, certs / "fullchain.pem")
    for client in (CLIENTS / name for name in CLIENT_NAMES):
        client.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(ca_cert, client / "lan-ca.pem")


def write_address(ip, port):
    url = f"https://{ip}:{port}"
    template = (ROOT / "server" / "config.example.yaml").read_text(encoding="utf-8")
    (SERVER / "config.yaml").write_text(
        template.replace("https://network.example.com", url), encoding="utf-8")
    for name in CLIENT_NAMES:
        (CLIENTS / name).mkdir(parents=True, exist_ok=True)
        path = CLIENTS / name / "config.json"
        config = json.loads(path.read_text(encoding="utf-8")) if path.exists() else {
            "hostname": f"enderlink-lan-{name}",
            "adapter": "EnderLink",
            "ipv4_prefix": "100.120.0.0/24",
            "state_directory": "state",
            "auth_key_file": "enroll.key",
            "tls_ca_file": "lan-ca.pem",
            "connect_timeout_seconds": 60,
        }
        if path.exists() and config.get("control_url") != url:
            suffix = ip.replace(".", "-") + f"-{port}"
            config["state_directory"] = f"state-{suffix}"
            config["auth_key_file"] = f"enroll-{suffix}.key"
        config["control_url"] = url
        path.write_text(json.dumps(config, indent=2) + "\n", encoding="utf-8")


def prepare(ip, port):
    if STAND.exists():
        raise RuntimeError(f"{STAND} already exists; use renew after stopping the server")
    SERVER.mkdir(parents=True)
    for name in CLIENT_NAMES:
        (CLIENTS / name).mkdir(parents=True)
    shutil.copyfile(ROOT / "server" / "policy.hujson", SERVER / "policy.hujson")
    template = (ROOT / "server" / "compose.yaml").read_text(encoding="utf-8")
    if "'443:8443/tcp'" not in template:
        raise RuntimeError("unexpected Compose template")
    (SERVER / "compose.yaml").write_text(
        template.replace("'443:8443/tcp'", f"'{port}:8443/tcp'"), encoding="utf-8")
    write_address(ip, port)
    certificate(ip, create_ca=True)
    print(f"LAN stand prepared in {STAND}")


def renew(ip, port):
    if not (SERVER / "compose.yaml").is_file():
        raise RuntimeError("prepare the LAN stand first")
    compose("down")
    template = (SERVER / "compose.yaml").read_text(encoding="utf-8")
    import re
    updated, count = re.subn(r"'\d+:8443/tcp'", f"'{port}:8443/tcp'", template)
    if count != 1:
        raise RuntimeError("unexpected Compose port mapping")
    certificate(ip, create_ca=False)
    (SERVER / "compose.yaml").write_text(updated, encoding="utf-8")
    write_address(ip, port)
    print("Server certificate and client URLs updated; start the server again")


def enroll(user, client):
    config_path = CLIENTS / client / "config.json"
    if client == "linux2" and not config_path.is_file():
        # Older LAN stands have only windows/linux. Add the second Linux profile
        # without replacing the existing client state or server trust.
        existing = CLIENTS / "linux" / "config.json"
        ca_cert = STAND / "ca" / "lan-ca.pem"
        if not existing.is_file() or not ca_cert.is_file():
            raise RuntimeError("prepare the LAN stand first")
        config = json.loads(existing.read_text(encoding="utf-8"))
        config.update(hostname="enderlink-lan-linux2", state_directory="state",
                      auth_key_file="enroll.key")
        config_path.parent.mkdir(parents=True)
        config_path.write_text(json.dumps(config, indent=2) + "\n", encoding="utf-8")
        shutil.copyfile(ca_cert, config_path.parent / "lan-ca.pem")
    if not config_path.is_file():
        raise RuntimeError("prepare the LAN stand first")
    key_name = json.loads(config_path.read_text(encoding="utf-8")).get("auth_key_file", "")
    if not key_name or Path(key_name).name != key_name:
        raise RuntimeError("client config needs a relative auth_key_file name")
    target = CLIENTS / client / key_name
    if target.exists():
        raise RuntimeError(f"{target} already exists; refusing to replace a registration key")
    result = compose("exec", "-T", "headscale", "headscale", "preauthkeys", "create",
                     "--user", user, "--expiration", "1h", "--output", "json", capture=True)
    key = json.loads(result.stdout).get("key", "")
    if not isinstance(key, str) or not key:
        raise RuntimeError("Headscale did not return a registration key")
    with target.open("x", encoding="ascii") as output:
        output.write(key + "\n")
    target.chmod(0o600)
    print(f"One-time {client} key saved in {target}; do not add it to Git")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    for name in ("prepare", "renew"):
        command = commands.add_parser(name)
        command.add_argument("ip", type=address)
        command.add_argument("--port", type=int, default=8443)
    commands.add_parser("start")
    commands.add_parser("stop")
    command = commands.add_parser("enroll")
    command.add_argument("user_id")
    command.add_argument("client", choices=CLIENT_NAMES)
    args = parser.parse_args()
    if args.command in ("prepare", "renew") and not 1 <= args.port <= 65535:
        parser.error("port must be in 1..65535")
    old_umask = os.umask(0o077)
    try:
        if args.command == "prepare":
            prepare(args.ip, args.port)
        elif args.command == "renew":
            renew(args.ip, args.port)
        elif args.command == "start":
            compose("run", "--rm", "headscale", "configtest")
            compose("up", "-d")
        elif args.command == "stop":
            compose("down")  # Keep the named volume with registrations and server keys.
        else:
            enroll(args.user_id, args.client)
    except (OSError, RuntimeError, subprocess.CalledProcessError, ValueError,
            json.JSONDecodeError) as error:
        parser.exit(1, f"LAN stand: {error}\n")
    finally:
        os.umask(old_umask)


if __name__ == "__main__":
    main()
