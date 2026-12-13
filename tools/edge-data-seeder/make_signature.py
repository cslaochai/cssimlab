import base64, zlib, struct, math

def png_signature(width=320, height=110):
    rows = []
    for y in range(height):
        row = bytearray([0])  # filter 0
        for x in range(width):
            v = 255
            # 一条波浪形签名笔迹
            t = x / width
            yy = height*0.62 - math.sin(t*math.pi*2.4)*height*0.18 - t*height*0.08
            if abs(y - yy) < 1.6:
                v = 20
            rows.append if False else None
            row += bytes([v, v, v])
        rows.append(bytes(row))
    raw = b"".join(rows)
    def chunk(tag, data):
        c = struct.pack(">I", len(data)) + tag + data
        return c + struct.pack(">I", zlib.crc32(tag + data) & 0xffffffff)
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    png = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(raw, 9)) + chunk(b"IEND", b"")
    return "data:image/png;base64," + base64.b64encode(png).decode()

if __name__ == "__main__":
    s = png_signature()
    print(len(s))
    open("signature.txt","w").write(s)