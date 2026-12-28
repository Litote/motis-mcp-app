"""A model in the MLC package of WebLLM (q4f16_1) of its base model, without the MLC toolchain.

The package of mlc-ai (REF, copied to OUT) is the base model (BASE, Hugging Face) converted. Each of its tensors comes
from one or more tensors of BASE (rules of the model type below: names, concatenations); those that differ in MODEL
(the fine-tuned weights: LoRA fused by MLX-LM, or a whole fine-tuned model) are quantized again and written over their
bytes in the copy. The model library of WebLLM (wasm) is then the one of the package: its parameters are the same.

Each tensor written is first checked: BASE quantized here must give the bytes of REF (same scales, 4-bit values equal
but for some rounding at the limit; the other tensors equal), else a name, a concatenation or the layout is wrong:
nothing written.

    python mlc_patch.py BASE_DIR MODEL_DIR REF_DIR OUT_DIR
"""
import hashlib
import json
import re
import shutil
import struct
import sys
from pathlib import Path

import numpy as np

GROUP = 32  # q4f16_1: groups of 32 values, a float16 scale each, 8 values of 4 bits in an uint32
MAX_INT = 7
WEIGHT = ".weight"

# Hugging Face tensors of a tensor of MLC (its name without .q_weight, .q_scale or .weight), per model type
RULES = {
    # Gemma 4 (google/gemma-4-E2B-it): language_model.X, gate and up concatenated
    "gemma4": [
        (r"^language_model\.(.*)\.mlp\.gate_up_proj$", ["model.language_model.{0}.mlp.gate_proj", "model.language_model.{0}.mlp.up_proj"]),
        (r"^language_model\.(.*)$", ["model.language_model.{0}"]),
    ],
    # Qwen3.5 (Qwen/Qwen3.5-0.8B, its fine-tunings): model.X, q k v and gate up concatenated, the conv1d renamed
    "qwen3_5": [
        (r"^model\.(.*)\.self_attn\.c_attn$", ["model.language_model.{0}.self_attn.q_proj", "model.language_model.{0}.self_attn.k_proj", "model.language_model.{0}.self_attn.v_proj"]),
        (r"^model\.(.*)\.mlp\.gate_up_proj$", ["model.language_model.{0}.mlp.gate_proj", "model.language_model.{0}.mlp.up_proj"]),
        (r"^model\.(.*)\.linear_attn\.conv1d_weight$", ["model.language_model.{0}.linear_attn.conv1d"]),
        (r"^model\.(.*)$", ["model.language_model.{0}"]),
    ],
}


def safetensors(directory):
    """name -> (file, dtype, shape, offset) of the safetensors files of a directory."""
    tensors = {}
    for path in sorted(Path(directory).glob("*.safetensors")):
        with open(path, "rb") as f:
            size = struct.unpack("<Q", f.read(8))[0]
            header = json.loads(f.read(size))
        for name, info in header.items():
            if name != "__metadata__":
                tensors[name] = (path, info["dtype"], info["shape"], 8 + size + info["data_offsets"][0])
    return tensors


def hf_name(name):
    """MLX-LM names the tensors of a fused Gemma 4 language_model.model.X, Hugging Face model.language_model.X."""
    return "model.language_model." + name.removeprefix("language_model.model.") \
        if name.startswith("language_model.model.") else name


def load(entry):
    path, dtype, shape, offset = entry
    count = int(np.prod(shape))
    if dtype == "BF16":
        raw = np.fromfile(path, dtype=np.uint16, count=count, offset=offset)
        return (raw.astype(np.uint32) << 16).view(np.float32).reshape(shape)
    numpy_dtype = {"F16": np.float16, "F32": np.float32}[dtype]
    return np.fromfile(path, dtype=numpy_dtype, count=count, offset=offset).astype(np.float32).reshape(shape)


def raw(entry):
    path, dtype, shape, offset = entry
    size = int(np.prod(shape)) * {"BF16": 2, "F16": 2, "F32": 4}[dtype]
    with open(path, "rb") as f:
        f.seek(offset)
        return f.read(size)


def quantize(weight, scaling="divide", zero=MAX_INT):
    """q4f16_1 of a [out, in] weight: (q_weight [out, in/8] uint32, q_scale [out, in/32] float16). The scale, in
    float16: the maximum divided by 7, or multiplied by 1/7, as the version of MLC of the package (both seen). zero:
    the 4-bit value of the groups of zeros (scale 0, so any value: 7 or 0 as the package)."""
    out, size = weight.shape
    groups = weight.reshape(out, size // GROUP, GROUP).astype(np.float16)
    maximum = np.abs(groups).max(-1, keepdims=True)
    scale = (maximum / np.float16(MAX_INT) if scaling == "divide" else maximum * np.float16(1 / MAX_INT)).astype(np.float16)
    scale_or_one = np.where(scale == 0, np.float16(1), scale)
    values = np.clip(np.round(groups / scale_or_one) + MAX_INT, 0, 2 * MAX_INT)
    values = np.where(scale == 0, zero, values).astype(np.uint32)
    values = values.reshape(out, size // 8, 8)
    packed = np.zeros((out, size // 8), np.uint32)
    for i in range(8):
        packed |= values[..., i] << (4 * i)
    return packed, scale.reshape(out, size // GROUP)


def nibbles(packed):
    return np.stack([(packed >> (4 * i)) & 15 for i in range(8)], -1)


def bf16_stored(record):
    """A float32 tensor stored as bfloat16 (format f32-to-bf16: 2 bytes a value)."""
    return record["dtype"] == "float32" and record.get("format") == "f32-to-bf16"


def stored(value, record):
    """The bytes of a value as the package stores it (bfloat16: rounded to the nearest, ties to even)."""
    if bf16_stored(record):
        bits = value.astype(np.float32).view(np.uint32)
        return ((bits + 0x7FFF + ((bits >> 16) & 1)) >> 16).astype(np.uint16).tobytes()
    return value.astype(record["dtype"]).tobytes()


def tensor(source, names, shape):
    values = [load(source[n]) for n in names]
    value = np.concatenate(values) if len(values) > 1 else values[0]
    return value.reshape(shape)


class Package:
    """The MLC package of the base model: its tensors, by name, in its shards."""

    def __init__(self, directory):
        self.directory = Path(directory)
        # the shards by name: a name of tensor-cache.json is never a path out of the package
        self.files = {path.name: path for path in self.directory.iterdir()}
        self.model_type = json.loads(self.files["mlc-chat-config.json"].read_text())["model_type"]
        self.cache = json.loads(self.files["tensor-cache.json"].read_text())
        self.records = {r["name"]: (shard["dataPath"], r) for shard in self.cache["records"] for r in shard["records"]}

    def value(self, name):
        shard, record = self.records[name]
        with open(self.files[shard], "rb") as f:
            f.seek(record["byteOffset"])
            data = f.read(record["nbytes"])
        if bf16_stored(record):
            return (np.frombuffer(data, dtype=np.uint16).astype(np.uint32) << 16).view(np.float32).reshape(record["shape"])
        return np.frombuffer(data, dtype=record["dtype"]).reshape(record["shape"])

    def targets(self):
        """The tensors: name without suffix -> quantized or not."""
        targets = {}
        for name in self.records:
            stem = re.sub(r"\.(q_weight|q_scale)$", "", name)
            targets[stem] = stem != name
        return targets

    def write(self, out, writes):
        """The package copied to [out], with the blocks of [writes]: (shard, offset, bytes)."""
        if out.exists():
            shutil.rmtree(out)
        # copyfile: not the read-only mode of the files of the Hugging Face cache
        shutil.copytree(self.directory, out, ignore=shutil.ignore_patterns(".cache", ".git*", "README.md"),
                        copy_function=shutil.copyfile)
        files = {path.name: path for path in out.iterdir()}
        for shard, offset, data in writes:
            with open(files[shard], "r+b") as f:
                f.seek(offset)
                f.write(data)
        # the checksums of the shards written, for the clients that check them
        written = {shard for shard, _, _ in writes}
        for shard in self.cache["records"]:
            if shard["dataPath"] in written and "md5sum" in shard:
                shard["md5sum"] = hashlib.md5(files[shard["dataPath"]].read_bytes(), usedforsecurity=False).hexdigest()
        files["tensor-cache.json"].write_text(json.dumps(self.cache, indent=4))


def sources(rules, mlc, base, model):
    """The Hugging Face tensors, in the base and the model, of a tensor of MLC (its name without suffix); None: not of
    the text model (e.g. the audio of Gemma 4)."""
    for pattern, parts in rules:
        match = pattern.match(mlc)
        if match:
            break
    else:
        return None
    names = [p.format(*match.groups()) for p in parts]
    names = [n + WEIGHT if n + WEIGHT in base else n for n in names]
    missing = [n for n in names if n not in base or n not in model]
    if missing:
        sys.exit(f"{mlc}: {missing} not in the base model or the model")
    return names


def zero_value(scales, weights):
    """The 4-bit value of the package in its groups of zeros."""
    zeros = scales == 0
    if not zeros.any():
        return MAX_INT
    return int(np.bincount(nibbles(weights[np.repeat(zeros, GROUP // 8, -1)]).ravel()).argmax())


def quantize_as(weight, scales, candidates, zero):
    """[weight] quantized with the first scaling of [candidates] that gives [scales]: (scaling, q_weight), else None."""
    for candidate in candidates:
        q_weight, q_scale = quantize(weight, candidate, zero)
        if (q_scale == scales).all():
            return candidate, q_weight
    return None


def quantized_writes(mlc, parts, base, model, package):
    """The blocks of a quantized tensor of the model, that of the base checked against the package."""
    (w_shard, w_record), (s_shard, s_record) = package.records[mlc + ".q_weight"], package.records[mlc + ".q_scale"]
    rows, columns = w_record["shape"][0], w_record["shape"][1] * 8
    base_weight, model_weight = tensor(base, parts, [rows, columns]), tensor(model, parts, [rows, columns])
    ref_scale, ref_weight = package.value(mlc + ".q_scale"), package.value(mlc + ".q_weight")
    zero = zero_value(ref_scale, ref_weight)
    writes, scalings = [], ("divide", "multiply")
    compared, equal, worst = 0, 0, 0
    step = max(1, 2_000_000 // columns)  # by blocks of rows: the memory of an embedding of 250k rows
    for start in range(0, rows, step):
        block = slice(start, start + step)
        same = quantize_as(base_weight[block], ref_scale[block], scalings, zero)
        if same is None:
            sys.exit(f"{mlc}: the scales of the base model quantized here differ from the MLC model")
        scaling, q_weight = same
        scalings = (scaling,)
        difference = np.abs(nibbles(q_weight).astype(np.int8) - nibbles(ref_weight[block]).astype(np.int8))
        compared, equal, worst = compared + difference.size, equal + int((difference == 0).sum()), max(worst, int(difference.max()))
        q_weight, q_scale = quantize(model_weight[block], scaling, zero)
        writes.append((w_shard, w_record["byteOffset"] + start * q_weight.shape[1] * 4, q_weight.astype(np.uint32).tobytes()))
        writes.append((s_shard, s_record["byteOffset"] + start * q_scale.shape[1] * 2, q_scale.astype(np.float16).tobytes()))
    if worst > 1 or equal / compared < 0.99:
        sys.exit(f"{mlc}: the base model quantized here differs from the MLC model "
                 f"(4-bit values equal {equal / compared:.4f}, difference up to {worst})")
    return writes


def plain_write(mlc, parts, base, model, package):
    """The block of a tensor of the model not quantized, that of the base checked against the package."""
    shard, record = package.records[mlc]
    # as is, or + 1: the norms of Qwen3.5 (1 + w) stored with their 1 added
    base_value, reference = tensor(base, parts, record["shape"]), package.value(mlc)
    offset = next((o for o in (0, 1) if stored(base_value + o, record) == stored(reference, record)), None)
    if offset is None:
        sys.exit(f"{mlc}: the base model differs from the MLC model")
    return shard, record["byteOffset"], stored(tensor(model, parts, record["shape"]) + offset, record)


def main(base_dir, model_dir, ref_dir, out_dir):
    base = safetensors(base_dir)
    model = {hf_name(n): e for n, e in safetensors(model_dir).items()}
    package = Package(ref_dir)
    rules = [(re.compile(pattern), parts) for pattern, parts in RULES[package.model_type]]
    targets = package.targets()

    writes, unchanged, kept = [], 0, 0
    for mlc, quantized in targets.items():
        parts = sources(rules, mlc if quantized else mlc.removesuffix(WEIGHT), base, model)
        if parts is None:
            kept += 1
            continue
        if all(base[p][1] == model[p][1] and raw(base[p]) == raw(model[p]) for p in parts):
            unchanged += 1
            continue
        if quantized:
            writes += quantized_writes(mlc, parts, base, model, package)
        else:
            writes.append(plain_write(mlc, parts, base, model, package))
        print(f"{mlc}: checked")
    print(f"{len(targets)} tensors of MLC: {len(targets) - unchanged - kept} changed, {unchanged} the same, {kept} not of the text model")

    package.write(Path(out_dir), writes)
    print(f"{len(writes)} blocks written in {out_dir}")


if __name__ == "__main__":
    if len(sys.argv) != 5:
        sys.exit(__doc__)
    main(*sys.argv[1:])
