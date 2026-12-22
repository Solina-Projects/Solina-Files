"""Loopback-only test servers. Install pyftpdlib paramiko impacket wsgidav cheroot.
Prints JVM flags for RemoteProtocolFixtureTest; stop with Ctrl-C.
All data and credentials are disposable. Do not expose these servers.
"""
import base64
import hashlib
import os
import socket
import tempfile
import threading
import time
from pathlib import Path

import paramiko
from cryptography.hazmat.primitives import serialization
from impacket import ntlm, smb3structs
from impacket.nt_errors import STATUS_END_OF_FILE
from impacket.smbserver import SimpleSMBServer, SMB2Commands
from pyftpdlib.authorizers import DummyAuthorizer
from pyftpdlib.handlers import FTPHandler
from pyftpdlib.servers import FTPServer
from cheroot import wsgi
from wsgidav.wsgidav_app import WsgiDAVApp

USER, PASSWORD = "fixture", "fixture-pass"
HOST = "127.0.0.1"


def run(fn):
    threading.Thread(target=fn, daemon=True).start()


def listener():
    sock = socket.socket()
    sock.bind((HOST, 0))
    sock.listen()
    return sock


class SSHAuth(paramiko.ServerInterface):
    def check_auth_password(self, username, password):
        return paramiko.AUTH_SUCCESSFUL if (username, password) == (USER, PASSWORD) else paramiko.AUTH_FAILED

    def get_allowed_auths(self, username):
        return "password"

    def check_channel_request(self, kind, chanid):
        return paramiko.OPEN_SUCCEEDED if kind == "session" else paramiko.OPEN_FAILED_ADMINISTRATIVELY_PROHIBITED


class SFTPFiles(paramiko.SFTPServerInterface):
    def __init__(self, server, root):
        super().__init__(server)
        self.root = Path(root).resolve()

    def path(self, path):
        resolved = (self.root / path.lstrip("/")).resolve()
        resolved.relative_to(self.root)
        return resolved

    @staticmethod
    def error(exc):
        return paramiko.SFTPServer.convert_errno(exc.errno)

    def list_folder(self, path):
        try:
            return [paramiko.SFTPAttributes.from_stat(p.lstat(), p.name) for p in self.path(path).iterdir()]
        except OSError as exc:
            return self.error(exc)

    def stat(self, path):
        try:
            return paramiko.SFTPAttributes.from_stat(self.path(path).stat())
        except OSError as exc:
            return self.error(exc)

    lstat = stat

    def open(self, path, flags, attr):
        try:
            fd = os.open(self.path(path), flags, 0o600)
            mode = "r+b" if flags & os.O_RDWR else "wb" if flags & os.O_WRONLY else "rb"
            stream = os.fdopen(fd, mode)
            handle = paramiko.SFTPHandle(flags)
            handle.readfile = handle.writefile = stream
            return handle
        except OSError as exc:
            return self.error(exc)

    def mkdir(self, path, attr):
        try:
            self.path(path).mkdir()
            return paramiko.SFTP_OK
        except OSError as exc:
            return self.error(exc)

    def remove(self, path):
        try:
            self.path(path).unlink()
            return paramiko.SFTP_OK
        except OSError as exc:
            return self.error(exc)

    def rmdir(self, path):
        try:
            self.path(path).rmdir()
            return paramiko.SFTP_OK
        except OSError as exc:
            return self.error(exc)

    def rename(self, oldpath, newpath):
        try:
            target = self.path(newpath)
            if target.exists():
                return paramiko.SFTP_FAILURE
            self.path(oldpath).rename(target)
            return paramiko.SFTP_OK
        except OSError as exc:
            return self.error(exc)


def main():
    with tempfile.TemporaryDirectory(prefix="solina-loopback-") as tmp:
        roots = {k: str(Path(tmp, k)) for k in ("ftp", "sftp", "smb", "webdav")}
        for path in roots.values():
            Path(path).mkdir()
        auth = DummyAuthorizer()
        auth.add_user(USER, PASSWORD, roots["ftp"], perm="elradfmwMT")
        FTPHandler.authorizer = auth
        ftp = FTPServer((HOST, 0), FTPHandler)
        ftp_port = ftp.socket.getsockname()[1]
        run(lambda: ftp.serve_forever(handle_exit=False))

        ssh_sock = listener()
        sftp_port = ssh_sock.getsockname()[1]
        key = paramiko.RSAKey.generate(2048)
        der = key.key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
        fingerprint = base64.b64encode(hashlib.sha256(der).digest()).decode()

        def ssh_connection(sock):
            transport = paramiko.Transport(sock)
            transport.add_server_key(key)
            transport.set_subsystem_handler("sftp", paramiko.SFTPServer, SFTPFiles, root=roots["sftp"])
            try:
                transport.start_server(server=SSHAuth())
                while transport.is_active():
                    time.sleep(.1)
            finally:
                transport.close()

        def ssh_server():
            while True:
                conn, _ = ssh_sock.accept()
                run(lambda conn=conn: ssh_connection(conn))

        run(ssh_server)
        with listener() as temp_sock:
            smb_port = temp_sock.getsockname()[1]
        smb = SimpleSMBServer(listenAddress=HOST, listenPort=smb_port)
        smb.addShare("share", roots["smb"], "fixture")
        smb.setSMB2Support(True)
        smb.addCredential(USER, 0, ntlm.compute_lmhash(PASSWORD), ntlm.compute_nthash(PASSWORD))
        # Impacket's READ handler returns a READ body even with STATUS_END_OF_FILE.
        # SMBJ correctly expects an SMB2 ERROR body for that status.
        def read_with_eof(conn_id, server, packet):
            commands, packets, status = SMB2Commands.smb2Read(conn_id, server, packet)
            if status == STATUS_END_OF_FILE:
                commands = [smb3structs.SMB2Error()]
            return commands, packets, status

        smb.getServer().hookSmb2Command(smb3structs.SMB2_READ, read_with_eof)
        run(smb.start)
        with listener() as temp_sock:
            dav_port = temp_sock.getsockname()[1]
        dav = WsgiDAVApp({
            "provider_mapping": {"/": roots["webdav"]},
            "http_authenticator": {"domain_controller": None, "accept_basic": True, "accept_digest": False, "default_to_digest": False},
            "simple_dc": {"user_mapping": {"*": {USER: {"password": PASSWORD}}}},
            "verbose": 1,
        })
        web = wsgi.Server((HOST, dav_port), dav)
        web.prepare()
        run(web.serve)
        flags = f"-Dsolina.fixture.ftp.port={ftp_port} -Dsolina.fixture.sftp.port={sftp_port} -Dsolina.fixture.sftp.key={fingerprint} -Dsolina.fixture.smb.port={smb_port} -Dsolina.fixture.webdav.port={dav_port}"
        print(flags, flush=True)
        try:
            while True:
                time.sleep(1)
        except KeyboardInterrupt:
            web.stop()
            ftp.close_all()
            ssh_sock.close()


if __name__ == "__main__":
    main()
