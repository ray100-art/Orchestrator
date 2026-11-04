"""Encryption for secrets stored in the database, such as provider API keys.

Each secret gets its own random data key. A master key, held outside the database, wraps that
data key. Both layers use AES-256-GCM and are bound to the secret's owner and purpose, so a value
copied to another row fails to decrypt.

This is the only module that may decrypt stored secrets.
"""

import base64
import os
import secrets
from collections.abc import Mapping
from dataclasses import dataclass

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

_FORMAT_VERSION = 1
_KEY_BYTES = 32
_NONCE_BYTES = 12
_MIN_BLOB_BYTES = 1 + _NONCE_BYTES + 16


class VaultError(Exception):
    """A secret could not be encrypted or decrypted. Never carries secret material."""


class VaultConfigError(VaultError):
    """The master keys are missing or invalid."""


@dataclass(frozen=True)
class SecretContext:
    """What a secret belongs to. Must match exactly when decrypting."""

    user_id: str
    provider: str


@dataclass(frozen=True, repr=False)
class EncryptedSecret:
    """The values to store. None of them reveal the secret without the master key."""

    ciphertext: bytes
    wrapped_data_key: bytes
    master_key_version: int

    def __repr__(self) -> str:
        return f"EncryptedSecret(master_key_version={self.master_key_version})"


def parse_master_keys(value: str) -> dict[int, bytes]:
    """Parse comma-separated ``version:base64`` pairs."""
    keys: dict[int, bytes] = {}
    for entry in value.split(","):
        version_text, separator, encoded = entry.strip().partition(":")
        if not separator:
            raise VaultConfigError("Each master key must be written as version:base64")
        try:
            version = int(version_text)
            key = base64.b64decode(encoded, validate=True)
        except ValueError:
            raise VaultConfigError("A master key entry is not valid") from None
        if version in keys:
            raise VaultConfigError(f"Master key version {version} appears more than once")
        keys[version] = key
    return keys


def generate_master_key() -> str:
    """Return a new random master key, base64 encoded."""
    return base64.b64encode(secrets.token_bytes(_KEY_BYTES)).decode("ascii")


class Vault:
    def __init__(self, master_keys: Mapping[int, bytes], active_version: int) -> None:
        for version, key in master_keys.items():
            if len(key) != _KEY_BYTES:
                raise VaultConfigError(f"Master key version {version} must be {_KEY_BYTES} bytes")
        if active_version not in master_keys:
            raise VaultConfigError(f"Active master key version {active_version} is not configured")
        self._master_keys = dict(master_keys)
        self._active_version = active_version

    def __repr__(self) -> str:
        return f"Vault(active_version={self._active_version})"

    def encrypt(self, plaintext: str, context: SecretContext) -> EncryptedSecret:
        data_key = AESGCM.generate_key(bit_length=_KEY_BYTES * 8)
        return EncryptedSecret(
            ciphertext=_seal(data_key, plaintext.encode("utf-8"), _data_aad(context)),
            wrapped_data_key=self._wrap(data_key, context, self._active_version),
            master_key_version=self._active_version,
        )

    def decrypt(self, secret: EncryptedSecret, context: SecretContext) -> str:
        data_key = self._unwrap(secret, context)
        return _open(data_key, secret.ciphertext, _data_aad(context)).decode("utf-8")

    def rewrap(self, secret: EncryptedSecret, context: SecretContext) -> EncryptedSecret:
        """Move a secret to the active master key without changing its ciphertext."""
        data_key = self._unwrap(secret, context)
        return EncryptedSecret(
            ciphertext=secret.ciphertext,
            wrapped_data_key=self._wrap(data_key, context, self._active_version),
            master_key_version=self._active_version,
        )

    def _wrap(self, data_key: bytes, context: SecretContext, version: int) -> bytes:
        return _seal(self._master_keys[version], data_key, _wrap_aad(context, version))

    def _unwrap(self, secret: EncryptedSecret, context: SecretContext) -> bytes:
        version = secret.master_key_version
        master_key = self._master_keys.get(version)
        if master_key is None:
            raise VaultError(f"Master key version {version} is not available")
        return _open(master_key, secret.wrapped_data_key, _wrap_aad(context, version))


def _seal(key: bytes, plaintext: bytes, aad: bytes) -> bytes:
    nonce = os.urandom(_NONCE_BYTES)
    return bytes([_FORMAT_VERSION]) + nonce + AESGCM(key).encrypt(nonce, plaintext, aad)


def _open(key: bytes, blob: bytes, aad: bytes) -> bytes:
    if len(blob) < _MIN_BLOB_BYTES or blob[0] != _FORMAT_VERSION:
        raise VaultError("Stored secret has an unsupported format")
    nonce = blob[1 : 1 + _NONCE_BYTES]
    try:
        return AESGCM(key).decrypt(nonce, blob[1 + _NONCE_BYTES :], aad)
    except InvalidTag:
        raise VaultError("Stored secret could not be decrypted") from None


def _data_aad(context: SecretContext) -> bytes:
    return _encode_aad("data", context.user_id, context.provider)


def _wrap_aad(context: SecretContext, version: int) -> bytes:
    return _encode_aad("data-key", context.user_id, context.provider, str(version))


def _encode_aad(*fields: str) -> bytes:
    """Length-prefix each field so different field values can't produce the same bytes."""
    parts = [b"orchestrator-vault-v1"]
    for field in fields:
        encoded = field.encode("utf-8")
        parts.append(len(encoded).to_bytes(4, "big") + encoded)
    return b"".join(parts)


if __name__ == "__main__":
    print(generate_master_key())
