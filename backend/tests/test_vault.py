import base64
from dataclasses import replace

import pytest

from orchestrator_api.vault import (
    EncryptedSecret,
    SecretContext,
    Vault,
    VaultConfigError,
    VaultError,
    generate_master_key,
    parse_master_keys,
)

SECRET = "sk-ant-marker-1234567890"
KEY_1 = bytes(range(32))
KEY_2 = bytes(range(32, 64))
ALICE = SecretContext(user_id="user-a", provider="anthropic")


@pytest.fixture
def vault() -> Vault:
    return Vault({1: KEY_1}, active_version=1)


def flip_last_byte(value: bytes) -> bytes:
    return value[:-1] + bytes([value[-1] ^ 1])


def test_round_trip(vault: Vault) -> None:
    assert vault.decrypt(vault.encrypt(SECRET, ALICE), ALICE) == SECRET


def test_round_trip_non_ascii(vault: Vault) -> None:
    assert vault.decrypt(vault.encrypt("clé-秘密", ALICE), ALICE) == "clé-秘密"


def test_stored_values_do_not_contain_the_secret(vault: Vault) -> None:
    stored = vault.encrypt(SECRET, ALICE)
    assert SECRET.encode() not in stored.ciphertext
    assert SECRET.encode() not in stored.wrapped_data_key


def test_each_encryption_is_different(vault: Vault) -> None:
    first = vault.encrypt(SECRET, ALICE)
    second = vault.encrypt(SECRET, ALICE)
    assert first.ciphertext != second.ciphertext
    assert first.wrapped_data_key != second.wrapped_data_key


@pytest.mark.parametrize(
    "other",
    [
        SecretContext(user_id="user-b", provider="anthropic"),
        SecretContext(user_id="user-a", provider="openai"),
    ],
)
def test_secret_cannot_be_used_by_another_owner_or_provider(
    vault: Vault, other: SecretContext
) -> None:
    with pytest.raises(VaultError):
        vault.decrypt(vault.encrypt(SECRET, ALICE), other)


def test_context_fields_cannot_be_shifted(vault: Vault) -> None:
    stored = vault.encrypt(SECRET, SecretContext(user_id="ab", provider="c"))
    with pytest.raises(VaultError):
        vault.decrypt(stored, SecretContext(user_id="a", provider="bc"))


def test_ciphertext_moved_between_rows_fails(vault: Vault) -> None:
    first = vault.encrypt(SECRET, ALICE)
    second = vault.encrypt("other", ALICE)
    with pytest.raises(VaultError):
        vault.decrypt(replace(first, wrapped_data_key=second.wrapped_data_key), ALICE)


@pytest.mark.parametrize("field", ["ciphertext", "wrapped_data_key"])
def test_tampering_is_detected(vault: Vault, field: str) -> None:
    stored = vault.encrypt(SECRET, ALICE)
    tampered = replace(stored, **{field: flip_last_byte(getattr(stored, field))})
    with pytest.raises(VaultError):
        vault.decrypt(tampered, ALICE)


@pytest.mark.parametrize("blob", [b"", b"\x01short", b"\x02" + bytes(40)])
def test_bad_format_is_rejected(vault: Vault, blob: bytes) -> None:
    stored = vault.encrypt(SECRET, ALICE)
    with pytest.raises(VaultError, match="unsupported format"):
        vault.decrypt(replace(stored, ciphertext=blob), ALICE)


def test_wrong_master_key_fails(vault: Vault) -> None:
    stored = vault.encrypt(SECRET, ALICE)
    with pytest.raises(VaultError):
        Vault({1: KEY_2}, active_version=1).decrypt(stored, ALICE)


def test_changing_the_key_version_fails() -> None:
    both = Vault({1: KEY_1, 2: KEY_1}, active_version=1)
    stored = both.encrypt(SECRET, ALICE)
    with pytest.raises(VaultError):
        both.decrypt(replace(stored, master_key_version=2), ALICE)


def test_unknown_key_version_fails(vault: Vault) -> None:
    stored = vault.encrypt(SECRET, ALICE)
    with pytest.raises(VaultError, match="not available"):
        vault.decrypt(replace(stored, master_key_version=9), ALICE)


def test_rotation_keeps_old_secrets_readable_and_rewraps_them() -> None:
    old = Vault({1: KEY_1}, active_version=1).encrypt(SECRET, ALICE)
    rotated_vault = Vault({1: KEY_1, 2: KEY_2}, active_version=2)
    assert rotated_vault.decrypt(old, ALICE) == SECRET

    rewrapped = rotated_vault.rewrap(old, ALICE)
    assert rewrapped.master_key_version == 2
    assert rewrapped.ciphertext == old.ciphertext
    assert Vault({2: KEY_2}, active_version=2).decrypt(rewrapped, ALICE) == SECRET


def test_new_secrets_use_the_active_key() -> None:
    stored = Vault({1: KEY_1, 2: KEY_2}, active_version=2).encrypt(SECRET, ALICE)
    assert stored.master_key_version == 2


def test_errors_and_reprs_reveal_nothing(vault: Vault) -> None:
    stored = vault.encrypt(SECRET, ALICE)
    assert isinstance(stored, EncryptedSecret)
    for text in (repr(stored), repr(vault)):
        assert SECRET not in text
        assert stored.ciphertext.hex() not in text
        assert KEY_1.hex() not in text

    with pytest.raises(VaultError) as caught:
        vault.decrypt(stored, SecretContext(user_id="user-b", provider="anthropic"))
    assert SECRET not in str(caught.value)
    assert caught.value.__cause__ is None
    assert caught.value.__suppress_context__


@pytest.mark.parametrize("size", [0, 16, 31, 33])
def test_master_key_must_be_32_bytes(size: int) -> None:
    with pytest.raises(VaultConfigError):
        Vault({1: bytes(size)}, active_version=1)


def test_active_version_must_exist() -> None:
    with pytest.raises(VaultConfigError):
        Vault({1: KEY_1}, active_version=2)


def test_parse_master_keys() -> None:
    encoded_1 = base64.b64encode(KEY_1).decode()
    encoded_2 = base64.b64encode(KEY_2).decode()
    assert parse_master_keys(f"1:{encoded_1}, 2:{encoded_2}") == {1: KEY_1, 2: KEY_2}


@pytest.mark.parametrize("value", ["", "abc", "x:AAAA", "1:not base64!", "1:AAAA,1:AAAA"])
def test_parse_master_keys_rejects_bad_input(value: str) -> None:
    with pytest.raises(VaultConfigError) as caught:
        parse_master_keys(value)
    assert "not base64" not in str(caught.value)


def test_generated_master_key_is_usable() -> None:
    key = base64.b64decode(generate_master_key())
    assert Vault({1: key}, active_version=1).decrypt(
        Vault({1: key}, active_version=1).encrypt(SECRET, ALICE), ALICE
    ) == SECRET
