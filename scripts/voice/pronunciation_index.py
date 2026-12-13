"""Write the block-compressed reading index used by LamiPostalPronunciation."""

import gzip
import os
import struct
from itertools import islice
from pathlib import Path


BLOCK_SIZE = 16
KANA_ALPHABET = "".join(map(chr, range(ord("ぁ"), ord("ゖ") + 1))) + "ー・"
KANA_BYTES = {char: index for index, char in enumerate(KANA_ALPHABET)}


def write_index(path: Path, records: dict[str, str]):
    """Values are a category byte followed by kana, or just the byte if ambiguous."""
    block_offsets, row_offsets = [], []
    blocks, rows = bytearray(), bytearray()
    # The search compares UTF-16 units on Android, including for JIS plane 2.
    ordered = iter(sorted((key.encode("utf-16-be"), value) for key, value in records.items()))
    while block := list(islice(ordered, BLOCK_SIZE)):
        key_prefix = os.path.commonprefix([key for key, _ in block])
        key_prefix = key_prefix[:len(key_prefix) // 2 * 2]
        kana_prefix = os.path.commonprefix([value[1:] for _, value in block])
        block_offsets.append(len(blocks))
        blocks.extend((len(key_prefix) // 2, len(kana_prefix)))
        blocks.extend(key_prefix)
        blocks.extend(KANA_BYTES[char] for char in kana_prefix)
        for key, value in block:
            suffix = key[len(key_prefix):]
            row_offsets.append(len(rows))
            rows.extend((len(suffix) // 2, ord(value[0])))
            rows.extend(suffix)
            rows.extend(KANA_BYTES[char] for char in value[1 + len(kana_prefix):])
    row_offsets.append(len(rows))

    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(".tmp")
    index_bytes = (len(block_offsets) + len(row_offsets)) * 4
    block_base = index_bytes
    row_base = block_base + len(blocks)
    payload_bytes = row_base + len(rows)
    with temporary.open("wb") as raw, gzip.GzipFile(filename="", fileobj=raw, mode="wb", mtime=0) as compressed:
        compressed.write(struct.pack(">4sII", b"LPR1", payload_bytes, len(records)))
        compressed.write(struct.pack(f">{len(block_offsets)}I", *(block_base + offset for offset in block_offsets)))
        compressed.write(struct.pack(f">{len(row_offsets)}I", *(row_base + offset for offset in row_offsets)))
        compressed.write(blocks)
        compressed.write(rows)
    temporary.replace(path)
    return payload_bytes
