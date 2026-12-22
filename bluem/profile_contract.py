"""Independent verification before and after signing. Uses no Android build dependencies."""
import hashlib
import re
import struct
import zipfile
import zlib

PROFILE_ASSETS = ('assets/dexopt/baseline.prof', 'assets/dexopt/baseline.profm',
                  'assets/art-profile/baseline.prof')


def require(ok, message):
    if not ok:
        raise ValueError('Baseline profile: ' + message)


def inflate(data, length):
    require(0 < length <= 16_000_000, 'invalid inflation size')
    decoder = zlib.decompressobj()
    result = decoder.decompress(data, length + 1)
    require(len(result) == length and decoder.eof and not decoder.unused_data, 'invalid compressed data')
    return result


class Reader:
    def __init__(self, data):
        self.data = data
        self.pos = 0

    def take(self, n):
        require(0 <= n <= len(self.data) - self.pos, 'truncated record')
        self.pos += n
        return self.data[self.pos - n:self.pos]

    def read(self, fmt):
        return struct.unpack('<' + fmt, self.take(struct.calcsize('<' + fmt)))

    def done(self):
        require(self.pos == len(self.data), 'trailing bytes')

    def ids(self, count, limit):
        value = 0
        result = []
        for delta in self.read(str(count) + 'H'):
            value += delta
            require(value < limit and (delta or not result), 'unordered or invalid class index')
            result.append(value)
        return result


def compressed(data, magic, fmt):
    r = Reader(data)
    require(r.take(8) == magic, 'incorrect file version')
    count, length, size = r.read(fmt + 'II')
    body = Reader(inflate(r.take(size), length))
    r.done()
    return count, body


def sections(data):
    r = Reader(data)
    require(r.take(8) == b'pro\x00015\x00' and r.read('I') == (3,), 'bad ART header')
    descriptors = [r.read('IIII') for _ in range(3)]
    result = []
    for expected, (kind, start, size, raw) in zip((0, 2, 3), descriptors):
        require(kind == expected and start == r.pos, 'invalid section offset')
        part = r.take(size)
        result.append(Reader(inflate(part, raw) if raw else part))
    r.done()
    return result


def dex_names(z):
    names = [n for n in z.namelist() if re.fullmatch(r'classes[0-9]*\.dex', n)]
    require(len(names) == len(set(names)) and names, 'missing or duplicate DEX')
    return sorted(names, key=lambda s: (len(s), s))


def verify_profiles(apk):
    with zipfile.ZipFile(apk) as z:
        names = dex_names(z)
        for name in PROFILE_ASSETS:
            require(z.namelist().count(name) == 1, 'missing or duplicate ' + name)
            entry = z.getinfo(name)
            require(entry.compress_type == zipfile.ZIP_STORED and 0 < entry.file_size <= 1_500_000,
                    'compressed or oversized ' + name)
        profile, meta, art = (z.read(n) for n in PROFILE_ASSETS)
        n, p = compressed(profile, b'pro\x00010\x00', 'B')
        nm, m = compressed(meta, b'prm\x00002\x00', 'H')
        d, c, a = sections(art)
        require(n == nm and d.read('H') == (n,) and 0 < n <= len(names), 'inconsistent DEX counts')
        records = {}
        for _ in range(n):
            size, classes, hot, crc, methods = p.read('HHIII')
            key = p.take(size).decode('ascii')
            require(key in names and key not in records, 'invalid DEX key')
            require(crc == z.getinfo(key).CRC, 'stale DEX checksum ' + key)
            records[key] = (classes, hot, crc, methods)
        require(names[-1] in records, 'missing Blue M client DEX')
        class_total = hot_total = 0
        for i, (key, (classes, hot, crc, methods)) in enumerate(records.items()):
            dex = z.read(key)
            require(dex[:4] == b'dex\n', 'invalid DEX magic')
            types, = struct.unpack_from('<I', dex, 64)
            method_count, _, def_count, offset = struct.unpack_from('<IIII', dex, 88)
            require(method_count == methods and methods <= 65536 and types <= 65536, 'DEX ID count mismatch')
            idx, size = m.read('HH')
            require(idx == i and m.take(size).decode('ascii') == key, 'metadata key mismatch')
            type_count, defs = m.read('IH')
            require(type_count == types and defs == classes, 'metadata count mismatch')
            declared = m.ids(defs, def_count)
            art_crc, art_types, art_methods, size = d.read('IIIH')
            alias = 'base.apk' if key == 'classes.dex' else 'base.apk!' + key
            require((art_crc, art_types, art_methods) == (crc, types, methods)
                    and d.take(size).decode('ascii') == alias, 'ART key or ID count mismatch')
            region = p.take(hot)
            require(hot % 4 == 0, 'invalid hot method region')
            value = 0
            for j, (delta, caches) in enumerate(struct.iter_unpack('<HH', region)):
                value += delta
                require(not caches and value < methods and (delta or j == 0), 'invalid hot method')
            selected = p.ids(classes, types)
            require(sorted(struct.unpack_from('<I', dex, offset + 32*x)[0] for x in declared) == selected,
                    'metadata does not reference the profiled class definitions')
            require(c.read('HH') == (i, classes) and c.ids(classes, types) == selected, 'ART class mismatch')
            bitmap = p.take((2 * methods + 7) // 8)
            start = int.from_bytes(bitmap, 'little') & ((1 << methods)-1)
            post = int.from_bytes(bitmap, 'little') >> methods
            require(post.bit_length() <= methods, 'extra method bits')
            if not (hot or start or post):
                require(key != names[-1] and classes, 'empty client or DEX record')
                class_total += classes
                continue  # Morphe omits the ART methods record for a class-only DEX.
            idx, size, flags = a.read('HIH')
            require(idx == i and flags == (bool(hot) | (bool(start) << 1) | (bool(post) << 2)),
                    'mismatched method flags or index')
            bits = (bool(start) + bool(post)) * methods
            packed = (start | (post << (methods if start else 0))).to_bytes((bits+7)//8, 'little')
            require(size == 2 + len(packed) + hot and a.take(size-2) == packed + region,
                    'ART method mismatch')
            if key == names[-1]:
                require(start and post and classes, 'missing client startup or interaction paths')
            class_total += classes
            hot_total += hot//4
        for stream in (p, m, d, c, a):
            stream.done()
        require(class_total and hot_total, 'empty baseline')
        return {'dex': n, 'classes': class_total, 'hot_methods': hot_total,
                'sha256': hashlib.sha256(profile + meta + art).hexdigest()}
