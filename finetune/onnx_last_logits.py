"""An ONNX export of a causal LM (Transformers.js) computing the logits of the last position only.

    python onnx_last_logits.py SRC_DIR OUT_DIR GRAPH...    # e.g. GRAPH model.onnx model_fp16.onnx

Some exports (onnx-community/functiongemma-270m-it-ONNX) give the logits of every position of the prompt: with the
262k tokens of the vocabulary of Gemma 3, 1.7 GB in fp32 for a prompt of 1600 tokens, at each prefill (slow, then out
of GPU memory). Generation reads the last position only: a Slice of it before lm_head. OUT_DIR: SRC_DIR (a snapshot of
the Hugging Face Hub) with the GRAPHs of onnx/ patched, their weights (external data) the same files, and no other
graph of onnx/.
"""
import shutil
import sys
from pathlib import Path

import onnx
from onnx import helper, numpy_helper
import numpy as np


# between lm_head and the logits: a Cast to float32, a softcap (Div, Tanh, Mul)
AFTER_LM_HEAD = {"Cast", "Div", "Tanh", "Mul"}


def last_logits(graph: onnx.GraphProto) -> None:
    producer = {o: n for n in graph.node for o in n.output}
    node = producer.get("logits")
    while node is not None and node.op_type in AFTER_LM_HEAD:
        node = producer.get(node.input[0])
    if node is None or node.op_type not in ("MatMul", "MatMulNBits"):  # MatMulNBits: lm_head in 4 or 8 bits
        raise SystemExit(f"lm_head not found before the logits: {node.op_type if node else 'no node'}")
    hidden = node.input[0]
    sliced = hidden + "/last_position"
    constants = {
        "last_position/starts": [-1],
        "last_position/ends": [np.iinfo(np.int64).max],
        "last_position/axes": [1],
    }
    for name, value in constants.items():
        graph.initializer.append(numpy_helper.from_array(np.array(value, dtype=np.int64), name))
    slice_node = helper.make_node("Slice", [hidden, *constants], [sliced], name="/last_position/Slice")
    node.input[0] = sliced
    # before the MatMul, in topological order
    nodes = list(graph.node)
    graph.ClearField("node")
    for n in nodes:
        if n is node:
            graph.node.append(slice_node)
        graph.node.append(n)
    for output in graph.output:
        if output.name == "logits":
            dim = output.type.tensor_type.shape.dim[1]
            dim.ClearField("dim_param")
            dim.dim_value = 1


def main(src: str, out: str, graphs: list[str]) -> None:
    src_dir, out_dir = Path(src), Path(out)
    # all patched first: the previous output kept if one cannot be
    models = {name: onnx.load(src_dir / "onnx" / name, load_external_data=False) for name in graphs}
    for model in models.values():
        last_logits(model.graph)
    if out_dir.exists():
        shutil.rmtree(out_dir)
    shutil.copytree(src_dir, out_dir, copy_function=shutil.copyfile,
                    ignore=shutil.ignore_patterns(".cache", ".git*", "README.md", "onnx"))
    (out_dir / "onnx").mkdir()
    for name, model in models.items():
        onnx.save(model, out_dir / "onnx" / name)
        for tensor in model.graph.initializer:
            for entry in tensor.external_data:
                if entry.key == "location" and not (out_dir / "onnx" / entry.value).exists():
                    shutil.copyfile(src_dir / "onnx" / entry.value, out_dir / "onnx" / entry.value)
        print(f"{name}: logits of the last position")


if __name__ == "__main__":
    if len(sys.argv) < 4:
        sys.exit(__doc__)
    main(sys.argv[1], sys.argv[2], sys.argv[3:])
