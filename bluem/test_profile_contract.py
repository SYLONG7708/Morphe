"""Independent signing gate tests with small P, metadata and S fixtures."""
import io
import struct
import unittest
import zipfile
import zlib
from profile_contract import PROFILE_ASSETS, verify_profiles


def pack(fmt, *args):
    return struct.pack('<' + fmt, *args)


def compressed(header, body):
    data = zlib.compress(body)
    return header + pack('II', len(body), len(data)) + data


def sample(*, damage='', omit=None, deflate=False):
    dex = bytearray(144)
    dex[:8] = b'dex\n039\x00'
    struct.pack_into('<I', dex, 64, 3)
    struct.pack_into('<IIII', dex, 88, 2, 0, 1, 112)
    struct.pack_into('<I', dex, 112, 2)
    crc = zlib.crc32(dex)
    key = b'classes.dex'
    hot = pack('HH', 2 if damage == 'method' else 1, 0)
    mask = b'\x01' if damage == 'no-post' else b'\x09'
    body = pack('HHIII', len(key), 1, 4, crc, 2) + key + hot + pack('H', 2) + mask
    prof = compressed(b'pro\x00010\x00\x01', body)
    m = pack('HH', 0, len(key)) + key + pack('IHH', 4 if damage == 'metadata' else 3, 1, 0)
    meta = compressed(b'prm\x00002\x00\x01\x00', m)
    table = pack('HIIIH', 1, crc, 3, 2, 8) + b'base.apk'
    classes = pack('HHH', 0, 1, 2)
    methods = pack('HIH', 0, 7, 3 if damage == 'no-post' else 7) + mask + hot
    sections = [(0, table), (2, classes), (3, methods)]
    header, data = b'pro\x00015\x00' + pack('I', 3), b''
    for kind, part in sections:
        header += pack('IIII', kind, 60 + len(data), len(part), 0)
        data += part
    art = header + data
    if damage == 'art':
        art = art[:-1] + b'\xff'
    if damage == 'dex':
        dex[-1] = 1
    if damage == 'truncated':
        meta = meta[:-1]
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, 'w') as z:
        z.writestr(key.decode(), dex)
        for asset, raw in zip(PROFILE_ASSETS, (prof, meta, art)):
            if asset != omit:
                z.writestr(asset, raw, zipfile.ZIP_DEFLATED if deflate else zipfile.ZIP_STORED)
    return buf


class ProfileContractTest(unittest.TestCase):
    def test_valid(self):
        self.assertEqual(verify_profiles(sample())['hot_methods'], 1)

    def test_stale_and_malformed(self):
        for error in ('dex', 'metadata', 'method', 'truncated', 'art', 'no-post'):
            with self.subTest(error=error), self.assertRaises(ValueError):
                verify_profiles(sample(damage=error))

    def test_required_assets(self):
        for name in PROFILE_ASSETS:
            with self.subTest(asset=name), self.assertRaises(ValueError):
                verify_profiles(sample(omit=name))
        with self.assertRaises(ValueError):
            verify_profiles(sample(deflate=True))
