"""Ephemeral, authenticated HTTPS Git server for PrivateGitTest. Loopback only."""
import base64
import datetime as dt
import http.server
import ipaddress
import os
from pathlib import Path
import ssl
import subprocess
import sys
import threading
from urllib.parse import urlsplit

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import NameOID

root = Path(sys.argv[1]).resolve()
repo = root / 'team/demo.git'
repo.mkdir(parents=True)
password = sys.stdin.readline().strip()
auth = 'Basic ' + base64.b64encode(('pilot:' + password).encode()).decode()
key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, '127.0.0.1')])
now = dt.datetime.now(dt.timezone.utc)
cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
        .public_key(key.public_key()).serial_number(x509.random_serial_number())
        .not_valid_before(now-dt.timedelta(minutes=5)).not_valid_after(now+dt.timedelta(hours=1))
        .add_extension(x509.BasicConstraints(ca=True, path_length=None), critical=True)
        .add_extension(x509.SubjectAlternativeName([x509.IPAddress(ipaddress.ip_address('127.0.0.1'))]), False)
        .sign(key, hashes.SHA256()))
ca = root/'test-ca.pem'
ca.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
pem = root/'local.pem'
pem.write_bytes(key.private_bytes(serialization.Encoding.PEM,serialization.PrivateFormat.PKCS8,serialization.NoEncryption()))
tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
tls.load_cert_chain(ca, pem)

def git(*args):
    subprocess.run(['git','-c','user.email=test@example.invalid','-c','user.name=fixture',
                    '-c','core.hooksPath=disabled-hooks','-c','commit.gpgsign=false',*args],
                   cwd=repo,check=True,stdout=subprocess.DEVNULL)

def commit(n):
    (repo/'demo/SKILL.md').write_text('---\nname: sample\ndescription: Design test\ndependencies: [python]\n'
        'required_files: [references/help.md]\n---\n# Demo '+n+'\n[help](references/help.md)\n',encoding='utf8')
    (repo/'demo/references/help.md').write_text('version '+n+' '+'资料🧩'*300,encoding='utf8')
    git('add','.')
    git('commit','-m','sample-'+n)
    return subprocess.check_output(['git','rev-parse','HEAD'],cwd=repo).decode().strip()

git('init','-b','main')
git('config','uploadpack.allowFilter','true')
(repo/'demo/references').mkdir(parents=True)
(repo/'demo/nested').mkdir()
(repo/'demo/nested/SKILL.md').write_text('---\nname: inner\ndescription: Nested\n---\ninner\n',encoding='utf8')
(repo/'demo/nested/private.txt').write_text('nested-only',encoding='utf8')
(repo/'demo/.env').write_text('IGNORED=1',encoding='utf8')
sha=commit('1')

class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass
    def do_GET(self):
        url=urlsplit(self.path)
        if url.path not in ('/team/demo.git/info/refs','/team/demo.git/git-upload-pack'):
            if self.headers.get('Authorization'):
                (root/'leaked').touch()
            self.send_error(404)
            return
        if self.headers.get('Authorization')!=auth:
            self.send_response(401)
            self.send_header('Content-Length','0')
            self.send_header('WWW-Authenticate','Basic realm="fixture"')
            self.end_headers()
            return
        body=self.rfile.read(int(self.headers.get('Content-Length','0')))
        env=dict(os.environ, GIT_PROJECT_ROOT=str(root),GIT_HTTP_EXPORT_ALL='1',PATH_INFO=url.path,
                 QUERY_STRING=url.query,REQUEST_METHOD=self.command,REMOTE_USER='pilot',
                 CONTENT_TYPE=self.headers.get('Content-Type',''),CONTENT_LENGTH=str(len(body)))
        data=subprocess.check_output(['git','http-backend'],env=env,input=body)
        headers,_,payload=data.partition(b'\r\n\r\n')
        self.send_response(200)
        for line in headers.decode().splitlines():
            k,v=line.split(':',1)
            self.send_header(k,v.strip())
        self.send_header('Content-Length',str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)
    do_POST=do_GET

server=http.server.ThreadingHTTPServer(('127.0.0.1',0),Handler)
server.socket=tls.wrap_socket(server.socket,server_side=True)
threading.Thread(target=server.serve_forever,daemon=True).start()
print(server.server_port,sha,flush=True)
for cmd in sys.stdin:
    if cmd.strip()=='next':
        print(commit('2'),flush=True)
    else:
        break
server.shutdown()
server.server_close()
