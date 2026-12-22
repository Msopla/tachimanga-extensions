"""Crea el manifiesto binario y el resources.arsc de una extensión nueva a partir
de los de otra, cambiando textos (paquete, clase, nombre visible).

Uso:
  python3 new_base.py <base_origen> <base_destino> VIEJO=NUEVO [VIEJO=NUEVO ...]

Reconstruye las tablas de textos (string pools) con las nuevas longitudes y
ajusta los tamaños de los bloques. El nombre del paquete dentro de
resources.arsc (campo de ancho fijo) se cambia en su sitio.
"""
import os
import struct
import sys


def read_pool(d, off):
    ctype, hsz, csz = struct.unpack_from('<HHI', d, off)
    assert ctype == 0x0001, 'no es un string pool'
    n, styles, flags, so, sto = struct.unpack_from('<IIIII', d, off + 8)
    assert styles == 0, 'string pool con estilos: no soportado'
    utf8 = bool(flags & 0x100)
    offs = struct.unpack_from('<%dI' % n, d, off + hsz)
    out = []
    for o in offs:
        p = off + so + o
        if utf8:
            p += 2 if d[p] & 0x80 else 1
            bl = d[p]
            if bl & 0x80:
                bl = ((bl & 0x7f) << 8) | d[p + 1]
                p += 2
            else:
                p += 1
            out.append(d[p:p + bl].decode('utf-8'))
        else:
            ln = struct.unpack_from('<H', d, p)[0]
            assert ln < 0x8000
            out.append(d[p + 2:p + 2 + 2 * ln].decode('utf-16le'))
    return out, flags, csz


def build_pool(strings, flags):
    utf8 = bool(flags & 0x100)
    data = bytearray()
    offsets = []
    for s in strings:
        offsets.append(len(data))
        if utf8:
            b = s.encode('utf-8')
            for ln in (len(s), len(b)):
                assert ln < 0x8000
                data += bytes([0x80 | (ln >> 8), ln & 0xff]) if ln > 0x7f else bytes([ln])
            data += b + b'\x00'
        else:
            assert len(s) < 0x8000
            data += struct.pack('<H', len(s)) + s.encode('utf-16le') + b'\x00\x00'
    while len(data) % 4:
        data += b'\x00'
    header = 28
    strings_start = header + 4 * len(strings)
    size = strings_start + len(data)
    chunk = struct.pack('<HHI', 0x0001, header, size)
    chunk += struct.pack('<IIIII', len(strings), 0, flags, strings_start, 0)
    chunk += struct.pack('<%dI' % len(strings), *offsets) + data
    return chunk


def replace(strings, pairs):
    return [pairs.get(s, s) for s in strings]


def manifest(src, dst, pairs):
    d = open(src, 'rb').read()
    strings, flags, csz = read_pool(d, 8)
    pool = build_pool(replace(strings, pairs), flags)
    out = bytearray(d[:8]) + pool + d[8 + csz:]
    struct.pack_into('<I', out, 4, len(out))
    open(dst, 'wb').write(out)


def arsc(src, dst, pairs):
    d = open(src, 'rb').read()
    ttype, thsz, tsize, npkg = struct.unpack_from('<HHII', d, 0)
    assert ttype == 0x0002
    strings, flags, csz = read_pool(d, thsz)
    pool = build_pool(replace(strings, pairs), flags)
    rest = bytearray(d[thsz + csz:])
    # Nombre del paquete: campo fijo de 128 caracteres UTF-16 en el bloque de paquete.
    ptype = struct.unpack_from('<H', rest, 0)[0]
    assert ptype == 0x0200
    name = rest[12:12 + 256].decode('utf-16le').rstrip('\x00')
    new = pairs.get(name, name)
    assert len(new) < 128
    rest[12:12 + 256] = new.encode('utf-16le').ljust(256, b'\x00')
    out = bytearray(d[:thsz]) + pool + rest
    struct.pack_into('<I', out, 4, len(out))
    open(dst, 'wb').write(out)


def main(src_dir, dst_dir, *pairs):
    mapping = dict(p.split('=', 1) for p in pairs)
    os.makedirs(dst_dir, exist_ok=True)
    manifest(os.path.join(src_dir, 'AndroidManifest.xml'), os.path.join(dst_dir, 'AndroidManifest.xml'), mapping)
    arsc(os.path.join(src_dir, 'resources.arsc'), os.path.join(dst_dir, 'resources.arsc'), mapping)


if __name__ == '__main__':
    main(*sys.argv[1:])
