"""
Windows clipboard helpers for Secure Drop (zero external dependencies):
- Read copied Explorer files/folders (CF_HDROP), screenshots/images (CF_DIB -> PNG/BMP),
  file paths pasted as text, or plain text (CF_UNICODETEXT).
- Write received files/photos to the Windows clipboard as CF_HDROP (ready for Ctrl+V
  into Explorer, Telegram, Discord, browsers, etc.) or plain UTF-8 text as CF_UNICODETEXT.
"""

from __future__ import annotations

import os
import struct
import sys
import zlib
from dataclasses import dataclass

CF_UNICODETEXT = 13
CF_DIB = 8
CF_HDROP = 15

GMEM_MOVEABLE = 0x0002
GMEM_ZEROINIT = 0x0040


@dataclass
class ClipboardPayload:
    kind: str  # "files" | "image" | "text" | "empty"
    paths: list[str]
    image_bytes: bytes = b""
    image_ext: str = ".png"
    text: str = ""


def _png_chunk(tag: bytes, data: bytes) -> bytes:
    crc = zlib.crc32(tag)
    crc = zlib.crc32(data, crc) & 0xFFFFFFFF
    return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", crc)


def dib_to_png_or_bmp(dib: bytes) -> tuple[bytes, str]:
    """Converts a Windows CF_DIB buffer into a standard PNG (24/32-bit) or BMP fallback."""
    if len(dib) < 40:
        raise ValueError("Truncated DIB clipboard data")
    header_size = struct.unpack_from("<I", dib, 0)[0]
    if header_size < 40 or header_size > len(dib):
        raise ValueError("Unsupported DIB header")

    width, height_raw, planes, bpp, compression = struct.unpack_from("<iiHHI", dib, 4)
    clr_used = struct.unpack_from("<I", dib, 32)[0]
    top_down = height_raw < 0
    height = abs(height_raw)

    # Extra 12-byte bitfield masks exist when BITMAPINFOHEADER (40) uses BI_BITFIELDS (3)
    masks_size = 12 if (header_size == 40 and compression == 3) else 0
    palette_entries = clr_used if clr_used > 0 else ((1 << bpp) if bpp <= 8 else 0)
    palette_size = palette_entries * 4
    pixel_offset = header_size + masks_size + palette_size

    # Fast pure-Python PNG encoding for standard 24-bit / 32-bit uncompressed DIBs
    if planes == 1 and width > 0 and height > 0 and width <= 16384 and height <= 16384 and bpp in (24, 32) and compression in (0, 3):
        # Verify default BGRX/BGRA channel order when BI_BITFIELDS is used
        standard_bgr = True
        if compression == 3 and header_size >= 40 and len(dib) >= 52:
            rm, gm, bm = struct.unpack_from("<III", dib, 40)
            standard_bgr = (rm == 0x00FF0000 and gm == 0x0000FF00 and bm == 0x000000FF)

        if standard_bgr:
            stride = ((width * bpp + 31) // 32) * 4
            if pixel_offset + stride * height <= len(dib):
                raw_rows = bytearray()
                src = memoryview(dib)[pixel_offset:]
                has_alpha = False
                if bpp == 32:
                    # Check if alpha channel is actually populated (screenshots often have all-0 alpha)
                    step = max(1, (width * height) // 512)
                    for i in range(0, width * height, step):
                        ry = i // width
                        rx = i % width
                        if src[ry * stride + rx * 4 + 3] != 0:
                            has_alpha = True
                            break

                row_indices = range(height) if top_down else range(height - 1, -1, -1)
                if bpp == 24:
                    color_type = 2  # RGB
                    for y in row_indices:
                        raw_rows.append(0)  # filter type 0
                        row = src[y * stride : y * stride + width * 3]
                        rgb = bytearray(width * 3)
                        rgb[0::3] = row[2::3]
                        rgb[1::3] = row[1::3]
                        rgb[2::3] = row[0::3]
                        raw_rows.extend(rgb)
                elif has_alpha:
                    color_type = 6  # RGBA
                    for y in row_indices:
                        raw_rows.append(0)
                        row = src[y * stride : y * stride + width * 4]
                        rgba = bytearray(width * 4)
                        rgba[0::4] = row[2::4]
                        rgba[1::4] = row[1::4]
                        rgba[2::4] = row[0::4]
                        rgba[3::4] = row[3::4]
                        raw_rows.extend(rgba)
                else:
                    color_type = 2  # RGB (opaque 32-bit DIB with zeroed alpha)
                    for y in row_indices:
                        raw_rows.append(0)
                        row = src[y * stride : y * stride + width * 4]
                        rgb = bytearray(width * 3)
                        rgb[0::3] = row[2::4]
                        rgb[1::3] = row[1::4]
                        rgb[2::3] = row[0::4]
                        raw_rows.extend(rgb)

                ihdr = struct.pack(">IIBBBBB", width, height, 8, color_type, 0, 0, 0)
                idat = zlib.compress(bytes(raw_rows), level=6)
                png = (
                    b"\x89PNG\r\n\x1a\n"
                    + _png_chunk(b"IHDR", ihdr)
                    + _png_chunk(b"IDAT", idat)
                    + _png_chunk(b"IEND", b"")
                )
                return png, ".png"

    # Universal fallback: wrap original DIB into a valid BMP file
    bf_off_bits = 14 + pixel_offset
    bf_size = 14 + len(dib)
    bmp_header = struct.pack("<2sIHHI", b"BM", bf_size, 0, 0, bf_off_bits)
    return bmp_header + dib, ".bmp"


def parse_existing_paths_from_text(raw: str) -> list[str]:
    """
    Checks if clipboard text consists solely of 1+ existing local file/folder paths
    (for example from Explorer 'Copy as path' or copied file paths).
    """
    lines = [ln.strip() for ln in raw.replace("\r\n", "\n").split("\n") if ln.strip()]
    if not lines or len(lines) > 200:
        return []
    resolved: list[str] = []
    for ln in lines:
        p = ln
        if len(p) >= 2 and p[0] == p[-1] and p[0] in ('"', "'"):
            p = p[1:-1].strip()
        if p.lower().startswith("file:///"):
            p = p[8:].replace("/", os.sep)
        if not p or "\x00" in p:
            return []
        if os.path.exists(p):
            resolved.append(os.path.abspath(p))
        else:
            return []
    return resolved


def read_clipboard() -> ClipboardPayload:
    """Reads files (CF_HDROP), image (CF_DIB), file paths, or text from Windows clipboard."""
    if sys.platform != "win32":
        return ClipboardPayload("empty", [])

    import ctypes
    from ctypes import wintypes

    user32 = ctypes.windll.user32
    kernel32 = ctypes.windll.kernel32
    shell32 = ctypes.windll.shell32

    user32.OpenClipboard.argtypes = [wintypes.HWND]
    user32.OpenClipboard.restype = wintypes.BOOL
    user32.CloseClipboard.argtypes = []
    user32.CloseClipboard.restype = wintypes.BOOL
    user32.IsClipboardFormatAvailable.argtypes = [wintypes.UINT]
    user32.IsClipboardFormatAvailable.restype = wintypes.BOOL
    user32.GetClipboardData.argtypes = [wintypes.UINT]
    user32.GetClipboardData.restype = wintypes.HANDLE

    kernel32.GlobalLock.argtypes = [wintypes.HGLOBAL]
    kernel32.GlobalLock.restype = ctypes.c_void_p
    kernel32.GlobalUnlock.argtypes = [wintypes.HGLOBAL]
    kernel32.GlobalUnlock.restype = wintypes.BOOL
    kernel32.GlobalSize.argtypes = [wintypes.HGLOBAL]
    kernel32.GlobalSize.restype = ctypes.c_size_t

    shell32.DragQueryFileW.argtypes = [wintypes.HANDLE, wintypes.UINT, wintypes.LPWSTR, wintypes.UINT]
    shell32.DragQueryFileW.restype = wintypes.UINT

    if not user32.OpenClipboard(None):
        return ClipboardPayload("empty", [])
    try:
        # 1. Copied files/folders from Explorer (CF_HDROP)
        if user32.IsClipboardFormatAvailable(CF_HDROP):
            hdrop = user32.GetClipboardData(CF_HDROP)
            if hdrop:
                count = shell32.DragQueryFileW(hdrop, 0xFFFFFFFF, None, 0)
                paths: list[str] = []
                for idx in range(count):
                    length = shell32.DragQueryFileW(hdrop, idx, None, 0)
                    buf = ctypes.create_unicode_buffer(length + 1)
                    shell32.DragQueryFileW(hdrop, idx, buf, length + 1)
                    if buf.value and os.path.exists(buf.value):
                        paths.append(buf.value)
                if paths:
                    return ClipboardPayload("files", paths)

        # 2. Copied screenshot / image (CF_DIB)
        if user32.IsClipboardFormatAvailable(CF_DIB):
            hdib = user32.GetClipboardData(CF_DIB)
            if hdib:
                sz = kernel32.GlobalSize(hdib)
                ptr = kernel32.GlobalLock(hdib)
                if ptr and sz >= 40:
                    try:
                        dib = ctypes.string_at(ptr, sz)
                    finally:
                        kernel32.GlobalUnlock(hdib)
                    img_bytes, ext = dib_to_png_or_bmp(dib)
                    return ClipboardPayload("image", [], image_bytes=img_bytes, image_ext=ext)

        # 3. Text or copied file path(s) (CF_UNICODETEXT)
        if user32.IsClipboardFormatAvailable(CF_UNICODETEXT):
            htxt = user32.GetClipboardData(CF_UNICODETEXT)
            if htxt:
                ptr = kernel32.GlobalLock(htxt)
                if ptr:
                    try:
                        txt = ctypes.wstring_at(ptr)
                    finally:
                        kernel32.GlobalUnlock(htxt)
                    if txt and txt.strip():
                        paths = parse_existing_paths_from_text(txt)
                        if paths:
                            return ClipboardPayload("files", paths)
                        return ClipboardPayload("text", [], text=txt)
    finally:
        user32.CloseClipboard()
    return ClipboardPayload("empty", [])


def copy_files_to_clipboard(paths: list[str]) -> bool:
    """Places one or more existing file paths onto the Windows clipboard as CF_HDROP."""
    if sys.platform != "win32":
        return False
    clean = [os.path.abspath(p) for p in paths if p and os.path.exists(p)]
    if not clean:
        return False

    import ctypes
    from ctypes import wintypes

    user32 = ctypes.windll.user32
    kernel32 = ctypes.windll.kernel32

    user32.OpenClipboard.argtypes = [wintypes.HWND]
    user32.OpenClipboard.restype = wintypes.BOOL
    user32.EmptyClipboard.argtypes = []
    user32.EmptyClipboard.restype = wintypes.BOOL
    user32.SetClipboardData.argtypes = [wintypes.UINT, wintypes.HANDLE]
    user32.SetClipboardData.restype = wintypes.HANDLE
    user32.CloseClipboard.argtypes = []
    user32.CloseClipboard.restype = wintypes.BOOL

    kernel32.GlobalAlloc.argtypes = [wintypes.UINT, ctypes.c_size_t]
    kernel32.GlobalAlloc.restype = wintypes.HGLOBAL
    kernel32.GlobalLock.argtypes = [wintypes.HGLOBAL]
    kernel32.GlobalLock.restype = ctypes.c_void_p
    kernel32.GlobalUnlock.argtypes = [wintypes.HGLOBAL]
    kernel32.GlobalUnlock.restype = wintypes.BOOL
    kernel32.GlobalFree.argtypes = [wintypes.HGLOBAL]
    kernel32.GlobalFree.restype = wintypes.HGLOBAL

    # DROPFILES struct (20 bytes): pFiles=20, pt=(0,0), fNC=0, fWide=1
    drop_header = struct.pack("<IiiII", 20, 0, 0, 0, 1)
    files_utf16 = ("\0".join(clean) + "\0\0").encode("utf-16le")
    blob = drop_header + files_utf16

    hmem = kernel32.GlobalAlloc(GMEM_MOVEABLE | GMEM_ZEROINIT, len(blob))
    if not hmem:
        return False
    ptr = kernel32.GlobalLock(hmem)
    if not ptr:
        kernel32.GlobalFree(hmem)
        return False
    try:
        ctypes.memmove(ptr, blob, len(blob))
    finally:
        kernel32.GlobalUnlock(hmem)

    if not user32.OpenClipboard(None):
        kernel32.GlobalFree(hmem)
        return False
    try:
        user32.EmptyClipboard()
        if not user32.SetClipboardData(CF_HDROP, hmem):
            kernel32.GlobalFree(hmem)
            return False
        # Ownership of hmem transferred to Windows clipboard on success
        return True
    finally:
        user32.CloseClipboard()


def is_image_filename(name: str) -> bool:
    ext = os.path.splitext(name)[1].lower()
    return ext in {".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp", ".heic", ".heif"}


def strip_png_metadata(data: bytes) -> bytes:
    """Losslessly strips all PNG metadata chunks (tEXt, iTXt, zTXt, eXIf, tIME, c2pa, etc.)."""
    sig = b"\x89PNG\r\n\x1a\n"
    if len(data) < 8 or not data.startswith(sig):
        return data
    keep = {b"IHDR", b"PLTE", b"IDAT", b"IEND", b"tRNS"}
    out = bytearray(sig)
    pos = 8
    n = len(data)
    while pos + 12 <= n:
        length = struct.unpack_from(">I", data, pos)[0]
        ctype = data[pos + 4 : pos + 8]
        end = pos + 12 + length
        if end > n:
            return data
        if ctype in keep:
            out.extend(data[pos:end])
        pos = end
        if ctype == b"IEND":
            break
    return bytes(out) if len(out) > 8 else data


def strip_jpeg_metadata(data: bytes) -> bytes:
    """Losslessly strips all JPEG APP1..APP15 (EXIF, GPS, XMP, ICC, C2PA) and COM comment segments."""
    if len(data) < 4 or data[0] != 0xFF or data[1] != 0xD8:
        return data
    out = bytearray(b"\xff\xd8")
    pos = 2
    n = len(data)
    while pos < n:
        if data[pos] != 0xFF:
            return data
        while pos < n and data[pos] == 0xFF:
            pos += 1
        if pos >= n:
            break
        marker = data[pos]
        pos += 1
        if marker == 0xD9:  # EOI
            out.extend(b"\xff\xd9")
            break
        if marker == 0xDA:  # SOS -> copy marker + rest of scan data verbatim
            out.extend(b"\xff\xda")
            out.extend(data[pos:])
            break
        if marker == 0x01 or (0xD0 <= marker <= 0xD7):  # standalone markers
            out.extend(bytes([0xFF, marker]))
            continue
        if pos + 2 > n:
            return data
        seg_len = struct.unpack_from(">H", data, pos)[0]
        if seg_len < 2 or pos + seg_len > n:
            return data
        # Drop APP1..APP15 (0xE1..0xEF) and COM (0xFE); keep JFIF APP0 (0xE0) and coding tables
        if not ((0xE1 <= marker <= 0xEF) or marker == 0xFE):
            out.extend(bytes([0xFF, marker]))
            out.extend(data[pos : pos + seg_len])
        pos += seg_len
    return bytes(out)


def strip_webp_metadata(data: bytes) -> bytes:
    """Losslessly strips EXIF, XMP, and ICCP chunks from RIFF/WebP files."""
    if len(data) < 12 or data[:4] != b"RIFF" or data[8:12] != b"WEBP":
        return data
    drop = {b"EXIF", b"XMP ", b"ICCP"}
    chunks = bytearray()
    pos = 12
    n = len(data)
    while pos + 8 <= n:
        fourcc = data[pos : pos + 4]
        clen = struct.unpack_from("<I", data, pos + 4)[0]
        padded = clen + (clen & 1)
        end = pos + 8 + padded
        if end > n:
            return data
        if fourcc not in drop:
            if fourcc == b"VP8X" and clen >= 10:
                vp8x = bytearray(data[pos + 8 : pos + 8 + clen])
                # Clear ICCP (bit 5), EXIF (bit 3), XMP (bit 2) flags
                vp8x[0] &= ~((1 << 5) | (1 << 3) | (1 << 2))
                chunks.extend(fourcc)
                chunks.extend(struct.pack("<I", clen))
                chunks.extend(vp8x)
                if clen & 1:
                    chunks.append(0)
            else:
                chunks.extend(data[pos:end])
        pos = end
    return b"RIFF" + struct.pack("<I", 4 + len(chunks)) + b"WEBP" + bytes(chunks)


def strip_image_metadata_bytes(data: bytes, filename: str) -> bytes:
    """Strips metadata from PNG, JPEG, or WebP bytes; returns other formats untouched."""
    ext = os.path.splitext(filename)[1].lower()
    if ext == ".png" or data.startswith(b"\x89PNG\r\n\x1a\n"):
        return strip_png_metadata(data)
    if ext in {".jpg", ".jpeg"} or data[:2] == b"\xff\xd8":
        return strip_jpeg_metadata(data)
    if ext == ".webp" or (data[:4] == b"RIFF" and data[8:12] == b"WEBP"):
        return strip_webp_metadata(data)
    return data


def copy_clean_to_dest(src: str, dst: str) -> bool:
    """
    Copies a file without preserving source filesystem timestamps/ADS,
    and strips all EXIF/XMP/C2PA/comment metadata if it is a PNG/JPEG/WebP image.
    Returns True if image metadata stripping was applied.
    """
    import shutil
    ext = os.path.splitext(src)[1].lower()
    if ext in {".png", ".jpg", ".jpeg", ".webp"}:
        try:
            if os.path.getsize(src) <= 64 * 1024 * 1024:
                with open(src, "rb") as f:
                    raw = f.read()
                cleaned = strip_image_metadata_bytes(raw, src)
                with open(dst, "wb") as f:
                    f.write(cleaned)
                return True
        except OSError:
            pass
    shutil.copyfile(src, dst)
    return False
