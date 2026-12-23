#!/usr/bin/env python3
"""Pure-standard-library AES-128-CBC, matching the plugin's ``--encrypt`` mode.

``springboot --proxy-http --encrypt`` uses ``AES/CBC/PKCS5Padding`` and Base64
for the wire format, with the key and IV produced by ``Arrays.copyOf(value
.getBytes(UTF_8), 16)`` -- i.e. UTF-8 encoded, zero padded, truncated to 16
bytes. Defaults are key ``arthas`` and IV ``0123456789abcdef``.

``cryptography`` / ``pycryptodome`` are nice when you have them; a test
environment usually does not, so this module carries its own AES. It is small
and slow on purpose: correctness over throughput, a few hundred KB/s is plenty
for asserting a proxy response.

Self-check (FIPS-197 and NIST SP 800-38A vectors):

    python3 tools/python-mock/aes.py
"""

import base64
import binascii

BLOCK = 16


def _xtime(value):
    value <<= 1
    if value & 0x100:
        value ^= 0x11B
    return value & 0xFF


def _mul(left, right):
    result = 0
    for _ in range(8):
        if right & 1:
            result ^= left
        right >>= 1
        left = _xtime(left)
    return result


def _inverse(value):
    if value == 0:
        return 0
    for candidate in range(1, 256):
        if _mul(value, candidate) == 1:
            return candidate
    raise AssertionError("no multiplicative inverse for %d" % value)


def _rotl8(value, shift):
    return ((value << shift) | (value >> (8 - shift))) & 0xFF


def _build_sbox():
    sbox = [0] * 256
    for value in range(256):
        inv = _inverse(value)
        sbox[value] = (inv ^ _rotl8(inv, 1) ^ _rotl8(inv, 2) ^ _rotl8(inv, 3) ^ _rotl8(inv, 4) ^ 0x63)
    return sbox


SBOX = _build_sbox()
INV_SBOX = [0] * 256
for _index, _value in enumerate(SBOX):
    INV_SBOX[_value] = _index

RCON = [0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1B, 0x36]


def _expand_key(key):
    if len(key) != 16:
        raise ValueError("this module only implements AES-128 (16-byte keys), got %d bytes" % len(key))
    words = [list(key[index:index + 4]) for index in range(0, 16, 4)]
    for round_index in range(4, 44):
        previous = list(words[round_index - 1])
        if round_index % 4 == 0:
            previous = previous[1:] + previous[:1]
            previous = [SBOX[byte] for byte in previous]
            previous[0] ^= RCON[round_index // 4 - 1]
        words.append([words[round_index - 4][index] ^ previous[index] for index in range(4)])
    return [sum(words[index:index + 4], []) for index in range(0, 44, 4)]


def _add_round_key(state, round_key):
    return [state[index] ^ round_key[index] for index in range(16)]


def _sub_bytes(state):
    return [SBOX[byte] for byte in state]


def _inv_sub_bytes(state):
    return [INV_SBOX[byte] for byte in state]


def _shift_rows(state):
    out = [0] * 16
    for column in range(4):
        for row in range(4):
            out[column * 4 + row] = state[((column + row) % 4) * 4 + row]
    return out


def _inv_shift_rows(state):
    out = [0] * 16
    for column in range(4):
        for row in range(4):
            out[column * 4 + row] = state[((column - row) % 4) * 4 + row]
    return out


def _mix_columns(state):
    out = [0] * 16
    for column in range(4):
        a = state[column * 4:column * 4 + 4]
        out[column * 4 + 0] = _mul(a[0], 2) ^ _mul(a[1], 3) ^ a[2] ^ a[3]
        out[column * 4 + 1] = a[0] ^ _mul(a[1], 2) ^ _mul(a[2], 3) ^ a[3]
        out[column * 4 + 2] = a[0] ^ a[1] ^ _mul(a[2], 2) ^ _mul(a[3], 3)
        out[column * 4 + 3] = _mul(a[0], 3) ^ a[1] ^ a[2] ^ _mul(a[3], 2)
    return out


def _inv_mix_columns(state):
    out = [0] * 16
    for column in range(4):
        a = state[column * 4:column * 4 + 4]
        out[column * 4 + 0] = _mul(a[0], 14) ^ _mul(a[1], 11) ^ _mul(a[2], 13) ^ _mul(a[3], 9)
        out[column * 4 + 1] = _mul(a[0], 9) ^ _mul(a[1], 14) ^ _mul(a[2], 11) ^ _mul(a[3], 13)
        out[column * 4 + 2] = _mul(a[0], 13) ^ _mul(a[1], 9) ^ _mul(a[2], 14) ^ _mul(a[3], 11)
        out[column * 4 + 3] = _mul(a[0], 11) ^ _mul(a[1], 13) ^ _mul(a[2], 9) ^ _mul(a[3], 14)
    return out


def encrypt_block(block, round_keys):
    state = _add_round_key(list(block), round_keys[0])
    for round_index in range(1, 10):
        state = _add_round_key(_mix_columns(_shift_rows(_sub_bytes(state))), round_keys[round_index])
    return bytes(_add_round_key(_shift_rows(_sub_bytes(state)), round_keys[10]))


def decrypt_block(block, round_keys):
    state = _add_round_key(list(block), round_keys[10])
    for round_index in range(9, 0, -1):
        # inverse order of the forward round: InvShiftRows -> InvSubBytes -> AddRoundKey -> InvMixColumns
        state = _inv_sub_bytes(_inv_shift_rows(state))
        state = _inv_mix_columns(_add_round_key(state, round_keys[round_index]))
    state = _inv_sub_bytes(_inv_shift_rows(state))
    return bytes(_add_round_key(state, round_keys[0]))


def pkcs7_pad(data):
    padding = BLOCK - len(data) % BLOCK
    return data + bytes([padding]) * padding


def pkcs7_unpad(data):
    if not data or len(data) % BLOCK:
        raise ValueError("ciphertext is not a multiple of the AES block size")
    padding = data[-1]
    if padding < 1 or padding > BLOCK or data[-padding:] != bytes([padding]) * padding:
        raise ValueError("bad PKCS#5 padding -- wrong key or IV?")
    return data[:-padding]


def normalize(value, size=BLOCK):
    """Same normalisation the plugin uses: UTF-8, zero padded, truncated to `size`."""
    if isinstance(value, str):
        value = value.encode("utf-8")
    return (value + b"\0" * size)[:size]


def encrypt(plaintext, key, iv, pad=True):
    if isinstance(plaintext, str):
        plaintext = plaintext.encode("utf-8")
    round_keys = _expand_key(normalize(key))
    iv = normalize(iv)
    data = pkcs7_pad(plaintext) if pad else plaintext
    if len(data) % BLOCK:
        raise ValueError("plaintext must be a multiple of 16 bytes when pad=False")
    out = bytearray()
    previous = iv
    for offset in range(0, len(data), BLOCK):
        block = bytes(left ^ right for left, right in zip(data[offset:offset + BLOCK], previous))
        previous = encrypt_block(block, round_keys)
        out.extend(previous)
    return bytes(out)


def decrypt(ciphertext, key, iv, unpad=True):
    if isinstance(ciphertext, str):
        ciphertext = ciphertext.encode("utf-8")
    round_keys = _expand_key(normalize(key))
    iv = normalize(iv)
    if len(ciphertext) % BLOCK:
        raise ValueError("ciphertext length %d is not a multiple of 16" % len(ciphertext))
    out = bytearray()
    previous = iv
    for offset in range(0, len(ciphertext), BLOCK):
        block = ciphertext[offset:offset + BLOCK]
        plain = decrypt_block(block, round_keys)
        out.extend(left ^ right for left, right in zip(plain, previous))
        previous = block
    return pkcs7_unpad(bytes(out)) if unpad else bytes(out)


def encrypt_b64(plaintext, key, iv):
    return base64.b64encode(encrypt(plaintext, key, iv)).decode("ascii")


def decrypt_b64(body, key, iv):
    """Decrypt a proxy response: Base64 text (bytes or str) -> plaintext bytes."""
    if isinstance(body, bytes):
        body = body.decode("utf-8", "replace").strip()
    try:
        raw = base64.b64decode(body.strip(), validate=False)
    except (binascii.Error, ValueError) as error:
        raise ValueError("response is not valid Base64: %s" % error)
    return decrypt(raw, key, iv)


def _self_check():
    # FIPS-197 C.1 (AES-128, single block, no padding)
    key = bytes(range(16))
    plain = bytes.fromhex("00112233445566778899aabbccddeeff")
    expected = "69c4e0d86a7b0430d8cdb78070b4c55a"
    round_keys = _expand_key(key)
    got = encrypt_block(plain, round_keys).hex()
    assert got == expected, "FIPS-197 vector failed: %s != %s" % (got, expected)
    assert decrypt_block(bytes.fromhex(expected), round_keys) == plain

    # NIST SP 800-38A F.2.1 (CBC-AES128, first block, pad=False)
    key = bytes.fromhex("2b7e151628aed2a6abf7158809cf4f3c")
    iv = bytes.fromhex("000102030405060708090a0b0c0d0e0f")
    plain = bytes.fromhex("6bc1bee22e409f96e93d7e117393172a")
    expected = "7649abac8119b246cee98e9b12e9197d"
    got = encrypt(plain, key, iv, pad=False).hex()
    assert got == expected, "SP 800-38A vector failed: %s != %s" % (got, expected)
    assert decrypt(bytes.fromhex(expected), key, iv, unpad=False) == plain

    # padding round trip through the Base64 helpers the demo uses
    text = '{"no": "MOCK-demo-1", "amount": 0.01}'
    encoded = encrypt_b64(text, "arthas", "0123456789abcdef")
    assert decrypt_b64(encoded, "arthas", "0123456789abcdef").decode("utf-8") == text
    print("aes self-check ok (FIPS-197 + NIST SP 800-38A + base64 round trip)")


if __name__ == "__main__":
    _self_check()
