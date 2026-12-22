"""Ephemeral P-256 credentials, scoped to one paired relay and request."""
import base64
import json
import secrets
import time

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF


class SyncRequest:
    def __init__(self, computer_name, want_rooms, want_cookie):
        self.key = ec.generate_private_key(ec.SECP256R1())
        self.id = secrets.token_hex(16)
        self.deadline = time.monotonic() + 90
        spki = self.key.public_key().public_bytes(serialization.Encoding.DER,
                                                serialization.PublicFormat.SubjectPublicKeyInfo)
        self.body = dict(request_id=self.id, client_pub_spki=base64.b64encode(spki).decode(),
                         computer_name=computer_name[:80], want_rooms=want_rooms, want_cookie=want_cookie)

    def decrypt(self, token, bundle):
        private, self.key = self.key, None
        if private is None or time.monotonic() >= self.deadline:
            raise ValueError("请求已过期")
        try:
            def field(name):
                return base64.b64decode(bundle[name], validate=True)
            peer = serialization.load_der_public_key(field("server_pub_spki"))
            nonce = field("nonce")
            if not isinstance(peer, ec.EllipticCurvePublicKey) or not isinstance(peer.curve, ec.SECP256R1) or len(nonce) != 12:
                raise ValueError()
            shared = private.exchange(ec.ECDH(), peer)
            key = HKDF(algorithm=hashes.SHA256(), length=32, salt=token.encode(),
                       info=b"pocket-sync-v3").derive(shared)
            payload = json.loads(AESGCM(key).decrypt(nonce, field("ciphertext"), self.id.encode()))
            if not isinstance(payload, dict):
                raise ValueError()
            return payload
        except Exception:
            raise ValueError("同步数据验证失败，请重新发起") from None
