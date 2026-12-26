#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 Pingolin LLC
# SPDX-License-Identifier: GPL-3.0-or-later
"""Makes voice-european.pkv, the voice model for 25 European languages.

It is Moondream's Parakeet Ultra in the format of whisper.cpp, with weights of
4 bits. whisper.cpp's own converter reads NVIDIA's files only. Needs numpy.

1. Get model.safetensors from https://huggingface.co/moondream/parakeet-ultra
   (we used commit 73175eb7aeb0) and ggml-parakeet-tdt-0.6b-v3-q4_0.bin from
   https://huggingface.co/ggml-org/parakeet-GGUF. The second is NVIDIA's model
   that Ultra comes from: its sound filters and word pieces are the same, and
   are copied from there.
2. voice/convert.py model.safetensors ggml-parakeet-tdt-0.6b-v3-q4_0.bin ultra-f16.bin
3. With whisper.cpp 1.9.5: parakeet-quantize ultra-f16.bin voice-european.pkv q4_0

The other voice models are FUTO's files under another name, linked from
https://github.com/futo-org/whisper-acft: tiny_en_acft_q8_0.bin is
voice-english-small.pkv, base_en_acft_q8_0.bin is voice-english.pkv and
small_acft_q8_0.bin is voice-all-languages.pkv.

The app's list of models (android/app/src/main/assets/voice/official.tsv) has
the SHA-256 of each file.
"""

import json
import struct
import sys

import numpy as np

HEADER = (
    "n_vocab n_audio_ctx n_audio_state n_audio_head n_audio_layer n_mels ftype n_fft subsampling_factor "
    "n_subsampling_channels n_conv_kernel n_pred_dim n_pred_layers n_tdt_durations n_max_tokens"
).split()
F32, F16 = 0, 1
MOSTLY_F16 = 1

# Bytes a block of weights takes, and the weights in it, by ggml's type number.
BLOCKS = {0: (4, 1), 1: (2, 1), 2: (18, 32), 8: (34, 32)}

# Names that differ between the two formats.
ATTENTION = {
    "linear_q": "q_proj", "linear_k": "k_proj", "linear_v": "v_proj", "linear_out": "o_proj", "linear_pos": "relative_k_proj",
    "pos_bias_u": "bias_u", "pos_bias_v": "bias_v",
}
OTHERS = {
    "decoder.prediction.embed.weight": "decoder.embedding.weight",
    "joint.pred.weight": "decoder.decoder_projector.weight",
    "joint.pred.bias": "decoder.decoder_projector.bias",
    "joint.enc.weight": "encoder_projector.weight",
    "joint.enc.bias": "encoder_projector.bias",
    "joint.joint_net.2.weight": "joint.head.weight",
    "joint.joint_net.2.bias": "joint.head.bias",
}


class Safetensors:
    TYPES = {"F32": np.float32, "F16": np.float16, "I64": np.int64}

    def __init__(self, path):
        self.file = open(path, "rb")
        size = struct.unpack("<Q", self.file.read(8))[0]
        self.index = json.loads(self.file.read(size))
        self.index.pop("__metadata__", None)
        self.base = 8 + size
        self.unread = set(self.index)

    def __getitem__(self, name):
        entry = self.index[name]
        start, end = entry["data_offsets"]
        self.file.seek(self.base + start)
        self.unread.discard(name)
        return np.frombuffer(self.file.read(end - start), self.TYPES[entry["dtype"]]).reshape(entry["shape"])


def read_template(path):
    """The bytes before the weights, and the name, shape, type and bytes of each weight."""
    data = open(path, "rb").read()
    at = 0

    def ints(count):
        nonlocal at
        values = struct.unpack_from(f"<{count}i", data, at)
        at += 4 * count
        return values

    assert ints(1)[0] == 0x67676D6C, "not a whisper.cpp model"
    header = dict(zip(HEADER, ints(len(HEADER))))
    mels, bins = ints(2)
    at += 4 * mels * bins
    (window,) = ints(1)
    at += 4 * (window + header["n_tdt_durations"])
    (pieces,) = ints(1)
    for _ in range(pieces):
        (length,) = ints(1)
        at += length
    head, weights = data[:at], []
    while at < len(data):
        dims, length, kind = ints(3)
        shape = ints(dims)
        name = data[at : at + length].decode()
        at += length
        size, count = BLOCKS[kind]
        start, at = at, at + int(np.prod(shape, dtype=np.int64)) // count * size
        weights.append((name, shape, kind, data[start:at]))
    return head, weights


def source_name(name):
    parts = name.split(".")
    if name.startswith("encoder.pre_encode.out."):
        return "encoder.subsampling.linear." + parts[-1]
    if name.startswith("encoder.pre_encode.conv."):
        return "encoder.subsampling.layers." + ".".join(parts[3:])
    if name.startswith("encoder.layers."):
        return ".".join("norm" if p == "batch_norm" else ATTENTION.get(p, p) for p in parts)
    return OTHERS[name]


def lstm(source, name):
    """PyTorch orders the gates input, forget, cell, output; whisper.cpp wants the output before the cell, and one bias."""
    name = name.replace("decoder.prediction.dec_rnn.", "decoder.")
    if "bias_h_l" in name:
        both = [source[name.replace("bias_h_l", f"bias_{part}_l")].astype(np.float32) for part in ("hh", "ih")]
        weights = both[0] + both[1]
    else:
        weights = source[name]
    i, f, g, o = np.split(weights, 4)
    return np.concatenate([i, f, o, g])


def main():
    source_path, template_path, out_path = sys.argv[1:]
    source = Safetensors(source_path)
    head, weights = read_template(template_path)
    ftype_at = 4 * (1 + HEADER.index("ftype"))
    with open(out_path, "wb") as out:
        out.write(head[:ftype_at] + struct.pack("<i", MOSTLY_F16) + head[ftype_at + 4 :])
        for name, shape, kind, raw in weights:
            if name.endswith("num_batches_tracked"):
                kind = F32  # counts training steps, read by nobody
            else:
                values = lstm(source, name) if ".lstm." in name else source[source_name(name)]
                values = values.reshape(shape[::-1])
                kind = F32 if kind == F32 else F16
                raw = values.astype("<f4" if kind == F32 else "<f2").tobytes()
            label = name.encode()
            out.write(struct.pack("<3i", len(shape), len(label), kind) + struct.pack(f"<{len(shape)}i", *shape) + label + raw)
    left = sorted(n for n in source.unread if "num_batches" not in n and not n.startswith("vad_head"))
    assert not left, f"weights that went nowhere: {left}"


if __name__ == "__main__":
    main()
