"""A fine-tuned LFM2 (LoRA fused by MLX-LM) in the ONNX export of its base for Transformers.js, without an ONNX
toolchain: the tensors changed by the fine-tuning quantized again as the export (MatMulNBits, 4 bits, blocks of 32,
asymmetric, round to nearest), the others the bytes of the export.

    python onnx_patch.py BASE FUSED ONNX OUT [GRAPH]

BASE: the Hugging Face model (directory with model.safetensors), FUSED: the same fine-tuned (mlx_lm.fuse), ONNX: the
export of BASE (e.g. onnx-community/LFM2.5-350M-ONNX), OUT: the export of FUSED, GRAPH: its graph (default
model_q4f16). Each tensor changed is checked first: BASE quantized here gives the bytes of the export, else no output.
The chat template of BASE replaces the one of the export (older for LFM2.5: it fails on a tool call without text).
"""

import json
import re
import shutil
import struct
import sys
from pathlib import Path

import numpy as np
import onnx

# LFM2 of Hugging Face (and of MLX-LM) -> the names of the export of onnx-community (model builder of onnxruntime-genai)
LINEAR = {
    "conv.in_proj": "conv_in_proj",
    "conv.out_proj": "conv_out_proj",
    "self_attn.q_proj": "attn_q_proj",
    "self_attn.k_proj": "attn_k_proj",
    "self_attn.v_proj": "attn_v_proj",
    "self_attn.out_proj": "attn_o_proj",
    "feed_forward.w1": "mlp_gate_proj",
    "feed_forward.w3": "mlp_up_proj",
    "feed_forward.w2": "mlp_down_proj",
}
NAME = re.compile(r"model\.layers\.(\d+)\.(.+)\.weight")
BLOCK = 32


def safetensors(directory):
    """The tensors of the safetensors files of a directory, as float32 (bf16, f16 or f32)."""
    tensors = {}
    for file in sorted(Path(directory).glob("*.safetensors")):
        data = file.read_bytes()
        n = struct.unpack("<Q", data[:8])[0]
        header = json.loads(data[8 : 8 + n])
        for name, e in header.items():
            if name == "__metadata__":
                continue
            start, end = e["data_offsets"]
            raw = data[8 + n + start : 8 + n + end]
            if e["dtype"] == "BF16":
                a = (np.frombuffer(raw, np.uint16).astype(np.uint32) << 16).view(np.float32)
            elif e["dtype"] == "F16":
                a = np.frombuffer(raw, np.float16).astype(np.float32)
            elif e["dtype"] == "F32":
                a = np.frombuffer(raw, np.float32)
            else:
                raise ValueError(f"{name}: {e['dtype']}")
            tensors[name] = a.reshape(e["shape"])
    return tensors


def quantize(w):
    """MatMulNBits of a weight [N, K] (out, in): quant [N, K/32, 16] (low nibble first), scales [N, K/32] float16,
    zero points [N, ceil(K/32 / 2)] (two per byte), as the quantizer of onnxruntime (asymmetric, the range with 0)."""
    n, k = w.shape
    blocks = w.reshape(n, k // BLOCK, BLOCK)
    lo = np.minimum(blocks.min(-1), 0)
    hi = np.maximum(blocks.max(-1), 0)
    scale = (hi - lo) / 15
    safe = np.where(scale == 0, 1, scale)
    zp = np.clip(np.round(-lo / safe), 0, 15)
    q = np.clip(np.round(blocks / safe[..., None] + zp[..., None]), 0, 15).astype(np.uint8)
    zp = zp.astype(np.uint8)
    if zp.shape[1] % 2:
        zp = np.concatenate([zp, np.zeros((n, 1), np.uint8)], 1)
    return {
        "quant": q[..., 0::2] | (q[..., 1::2] << 4),
        "scales": scale.astype(np.float16),
        "zp": zp[:, 0::2] | (zp[:, 1::2] << 4),
    }


def same(a, b):
    """The same tensor, in any layout of MLX (its conv1d weights: the last two axes swapped)."""
    return a.shape == b.shape and np.array_equal(a, b) or a.ndim > 1 and a.shape == b.swapaxes(-1, -2).shape and np.array_equal(a, b.swapaxes(-1, -2))


def changed_tensors(base, fused):
    """The tensors changed by the fine-tuning: prefix of their names in the export -> (name, weight)."""
    changed = {}
    for name, w in fused.items():
        b = base.get(name)
        if b is not None and same(b, w):
            continue
        m = NAME.fullmatch(name)
        if b is None or not m or m.group(2) not in LINEAR:
            raise SystemExit(f"{name}: changed by the fine-tuning, not in the export as such")
        changed[f"model_layers_{m.group(1)}_{LINEAR[m.group(2)]}_MatMul_weight"] = (name, w)
    if not changed:
        raise SystemExit("no tensor changed: not a fine-tuning of the base")
    return changed


def external(tensor):
    """Where the data of a tensor of the graph is: location, offset, length."""
    return {e.key: e.value for e in tensor.external_data}


def patched_data(changed, base, inits, directory):
    """The data files of the export with the tensors changed, each one checked first on the base: file -> bytes."""
    data = {}
    for prefix, (name, w) in changed.items():
        expected = quantize(base[name])
        for part, array in quantize(w).items():
            location = external(inits[f"{prefix}_{part}"])
            file, offset, length = location["location"], int(location.get("offset", 0)), int(location["length"])
            if file not in data:
                data[file] = bytearray((directory / file).read_bytes())
            original = bytes(data[file][offset : offset + length])
            if expected[part].tobytes() != original or array.nbytes != length:
                raise SystemExit(f"{prefix}_{part}: the quantization of the base is not the one of the export")
            data[file][offset : offset + length] = array.tobytes()
    return data


def main(base_dir, fused_dir, onnx_dir, out_dir, graph="model_q4f16"):
    base, fused = safetensors(base_dir), safetensors(fused_dir)
    onnx_dir, out = Path(onnx_dir), Path(out_dir)
    model = onnx.load(onnx_dir / "onnx" / f"{graph}.onnx", load_external_data=False)
    inits = {t.name: t for t in model.graph.initializer}

    changed = changed_tensors(base, fused)
    print(f"{len(changed)} tensors changed")
    data = patched_data(changed, base, inits, onnx_dir / "onnx")

    # all checked: only now the previous export replaced
    shutil.rmtree(out, ignore_errors=True)
    shutil.copytree(onnx_dir, out, ignore=shutil.ignore_patterns("onnx", "README.md", ".cache"))
    shutil.copy(Path(base_dir) / "chat_template.jinja", out / "chat_template.jinja")
    (out / "onnx").mkdir()
    shutil.copy(onnx_dir / "onnx" / f"{graph}.onnx", out / "onnx")
    for file, content in data.items():
        (out / "onnx" / file).write_bytes(content)
    # the external data of the graph not changed
    for location in {external(t).get("location") for t in inits.values()} - {None, *data}:
        shutil.copy(onnx_dir / "onnx" / location, out / "onnx")
    print(f"{out}: {graph} with {len(changed)} tensors of {fused_dir}")


if __name__ == "__main__":
    main(*sys.argv[1:])
