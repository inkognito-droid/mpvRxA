#!/usr/bin/env python3
import gzip
import hashlib
import urllib.request
from pathlib import Path

# Pinned to the same upstream commit as TinyAsrModelCatalog.REF in the app.
URL = (
    "https://raw.githubusercontent.com/dkaraush/tinyasr/"
    "27a9038d667b49350b529dfcadb45c210f98be75/"
    "models/silero_vad.onnx.gz"
)

EXPECTED_GZ_SIZE = 1936861
EXPECTED_GZ_SHA256 = "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13"
EXPECTED_ONNX_SIZE = 2204103
EXPECTED_ONNX_SHA256 = "f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31"


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def read_varint(data, pos):
    value = 0
    shift = 0
    while pos < len(data):
        byte = data[pos]
        pos += 1
        value |= (byte & 0x7f) << shift
        if not byte & 0x80:
            return value, pos
        shift += 7
        if shift >= 70:
            raise ValueError("Invalid protobuf varint")
    raise ValueError("Truncated protobuf varint")


def protobuf_fields(data):
    fields = {}
    pos = 0

    while pos < len(data):
        tag, pos = read_varint(data, pos)
        number, wire = tag >> 3, tag & 7

        if number == 0:
            raise ValueError("Invalid protobuf field number")

        if wire == 0:
            value, pos = read_varint(data, pos)
        elif wire == 1:
            if pos + 8 > len(data):
                raise ValueError("Truncated fixed64")
            value = data[pos:pos + 8]
            pos += 8
        elif wire == 2:
            size, pos = read_varint(data, pos)
            if pos + size > len(data):
                raise ValueError("Truncated length-delimited field")
            value = data[pos:pos + size]
            pos += size
        elif wire == 5:
            if pos + 4 > len(data):
                raise ValueError("Truncated fixed32")
            value = data[pos:pos + 4]
            pos += 4
        else:
            raise ValueError(f"Unsupported protobuf wire type: {wire}")

        fields.setdefault(number, []).append((wire, value))

    return fields


def main():
    compressed = Path("silero_vad.onnx.gz").read_bytes()

    assert len(compressed) == EXPECTED_GZ_SIZE, "GZIP size mismatch"
    assert sha256(compressed) == EXPECTED_GZ_SHA256, "GZIP SHA-256 mismatch"

    model = gzip.decompress(compressed)

    assert len(model) == EXPECTED_ONNX_SIZE, "ONNX size mismatch"
    assert sha256(model) == EXPECTED_ONNX_SHA256, "ONNX SHA-256 mismatch"

    fields = protobuf_fields(model)

    for number in (1, 7, 8):
        assert number in fields, f"Missing required ModelProto field {number}"

    assert fields[1][0][0] == 0, "ir_version has wrong wire type"
    assert fields[7][0][0] == 2, "graph has wrong wire type"
    assert fields[8][0][0] == 2, "opset_import has wrong wire type"

    print("GZIP size:", len(compressed))
    print("GZIP SHA-256:", sha256(compressed))
    print("ONNX size:", len(model))
    print("ONNX SHA-256:", sha256(model))
    print("ModelProto fields:", sorted(fields))
    print("RESULT: ALL CHECKS PASSED")


if __name__ == "__main__":
    main()
