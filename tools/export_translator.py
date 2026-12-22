"""Convert NLLB-200 to two small INT8 ONNX graphs for English/French -> Vietnamese.

encoder.int8.onnx  input_ids[1,S] -> cross_{k,v}_i[1,H,S,D]
decoder.int8.onnx  one token per beam; reorders its own cache with beam_idx and
                   returns only the best few next tokens

NLLB knows 256,000 word pieces in 200 languages, and scoring them all dominates the
running time. The encoder keeps the pieces that English and French can use. The decoder
keeps those seen in Vietnamese text, plus every short piece so it can spell anything.
"""
import argparse, collections, json, tempfile
from pathlib import Path

import torch
from torch import nn

NAME = "facebook/nllb-200-distilled-600M"
SOURCES = {"en": "eng_Latn", "fr": "fra_Latn"}
TARGET = "vie_Latn"
CANDIDATES = 8  # Per beam. Must be at least twice the beam count.
LETTERS = set(
    "\u2581" + "".join(map(chr, range(0x21, 0x7F)))
    + "àáâãèéêìíòóôõùúýăđĩũơưạảấầẩẫậắằẳẵặẹẻẽếềểễệỉịọỏốồổỗộớờởỡợụủứừửữựỳỵỷỹ"
    + "äçëîïñöûüÿœæ" + "€£¥°²³±×÷§©®™«»“”‘’…–—•¿¡·½¼¾")


class Encoder(nn.Module):
    def __init__(self, model, table, scale):
        super().__init__()
        self.encoder, self.layers = model.model.encoder, model.model.decoder.layers
        self.table, self.scale = table, scale

    def forward(self, input_ids):
        # The encoder scales token ids itself, but not embeddings given to it directly.
        embedded = self.table(input_ids) * self.scale
        hidden = self.encoder(inputs_embeds=embedded, attention_mask=torch.ones_like(input_ids)).last_hidden_state
        out = []
        for layer in self.layers:
            a = layer.encoder_attn
            for proj in (a.k_proj, a.v_proj):
                x = proj(hidden)
                out.append(x.view(1, -1, a.num_heads, a.head_dim).transpose(1, 2))
        return tuple(out)


class Decoder(nn.Module):
    """A single decoding step written out by hand, so the cache may start empty."""

    def __init__(self, model, kept):
        super().__init__()
        self.decoder = model.model.decoder
        self.scale = model.config.d_model ** 0.5 if model.config.scale_embedding else 1.0
        emb = self.decoder.embed_positions
        table = emb.get_embedding(512, emb.embedding_dim, emb.padding_idx)[emb.padding_idx + 1:]
        self.register_buffer("positions", table.float())
        self.register_buffer("embedding", self.decoder.embed_tokens.weight.detach()[kept].clone())
        self.head = nn.Linear(self.embedding.shape[1], len(kept), bias=False)
        self.head.weight = nn.Parameter(model.lm_head.weight.detach()[kept].clone())

    @staticmethod
    def attend(a, q, k, v):
        b = q.shape[0]
        q = a.q_proj(q).view(b, 1, a.num_heads, a.head_dim).transpose(1, 2)
        w = torch.softmax(torch.matmul(q, k.transpose(2, 3)) * a.head_dim ** -0.5, dim=-1)
        return a.out_proj(torch.matmul(w, v).transpose(1, 2).reshape(b, 1, a.num_heads * a.head_dim))

    def forward(self, token, position, beam_idx, *cache):
        n = len(self.decoder.layers)
        cross, past = cache[: 2 * n], cache[2 * n:]
        x = self.embedding[token] * self.scale + self.positions[position]
        present = []
        for i, layer in enumerate(self.decoder.layers):
            a = layer.self_attn
            h = layer.self_attn_layer_norm(x)
            b = h.shape[0]
            k = a.k_proj(h).view(b, 1, a.num_heads, a.head_dim).transpose(1, 2)
            v = a.v_proj(h).view(b, 1, a.num_heads, a.head_dim).transpose(1, 2)
            k = torch.cat([past[2 * i].index_select(0, beam_idx), k], dim=2)
            v = torch.cat([past[2 * i + 1].index_select(0, beam_idx), v], dim=2)
            present += [k, v]
            x = x + self.attend(a, h, k, v)
            h = layer.encoder_attn_layer_norm(x)
            x = x + self.attend(layer.encoder_attn, h, cross[2 * i], cross[2 * i + 1])
            x = x + layer.fc2(layer.activation_fn(layer.fc1(layer.final_layer_norm(x))))
        logprobs = torch.log_softmax(self.head(self.decoder.layer_norm(x)[:, 0]), dim=-1)
        best, tokens = torch.topk(logprobs, CANDIDATES)
        return (best, tokens, *present)


def export_graphs(model, out, source_ids, target_ids):
    from onnxruntime.quantization import QuantType, quantize_dynamic

    model = model.eval().float()
    n = len(model.model.decoder.layers)
    a = model.model.decoder.layers[0].self_attn
    names = [f"{t}_{i}" for i in range(n) for t in ("k", "v")]
    out.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as tmp, torch.no_grad():
        decoder = Decoder(model, torch.tensor(target_ids)).eval()
        table = nn.Embedding(len(source_ids), model.config.d_model)
        table.weight = nn.Parameter(model.model.encoder.embed_tokens.weight.detach()[torch.tensor(source_ids)].clone())
        scale = decoder.scale
        ids = torch.tensor([[5, 6, 7, 8, 9, 4]])
        enc = Encoder(model, table, scale).eval()
        cross = enc(ids)
        torch.onnx.export(
            enc, (ids,), f"{tmp}/encoder.onnx", opset_version=17, dynamo=False,
            input_names=["input_ids"], output_names=[f"cross_{x}" for x in names],
            dynamic_axes={"input_ids": {1: "s"}, **{f"cross_{x}": {2: "s"} for x in names}})
        beams = 2
        past = [torch.randn(beams, a.num_heads, 3, a.head_dim) for _ in range(2 * n)]
        args = (torch.tensor([[1], [2]]), torch.tensor([3]), torch.tensor([0, 1]), *cross, *past)
        torch.onnx.export(
            decoder, args, f"{tmp}/decoder.onnx", opset_version=17, dynamo=False,
            input_names=["token", "position", "beam_idx", *[f"cross_{x}" for x in names], *[f"past_{x}" for x in names]],
            output_names=["best", "tokens", *[f"present_{x}" for x in names]],
            dynamic_axes={"token": {0: "b"}, "beam_idx": {0: "b"}, "best": {0: "b"}, "tokens": {0: "b"},
                          **{f"cross_{x}": {2: "s"} for x in names},
                          **{f"past_{x}": {0: "pb", 2: "t"} for x in names},
                          **{f"present_{x}": {0: "b", 2: "t1"} for x in names}})
        for part in ("encoder", "decoder"):
            quantize_dynamic(f"{tmp}/{part}.onnx", out / f"{part}.int8.onnx",
                             weight_type=QuantType.QInt8, per_channel=True,
                             op_types_to_quantize=["MatMul", "Gather"])
    return {"layers": n, "heads": a.num_heads, "headDim": a.head_dim}


def choose_vocab(tok):
    from huggingface_hub import hf_hub_download
    import pyarrow.parquet as pq

    pieces = tok.convert_ids_to_tokens(range(len(tok)))
    special = [tok.unk_token_id, tok.eos_token_id, tok.pad_token_id]
    latin = {i for i, p in enumerate(pieces) if i not in tok.all_special_ids and p and set(p) <= LETTERS}
    source = special + [tok.convert_tokens_to_ids(c) for c in SOURCES.values()] + sorted(latin)

    rows = pq.read_table(hf_hub_download("Helsinki-NLP/opus-100", "en-vi/train-00000-of-00001.parquet",
                                         repo_type="dataset"))["translation"].to_pylist()
    seen = collections.Counter()
    for lang, minimum in (("vi", 2), ("en", 20)):  # English pieces help with names.
        count = collections.Counter()
        for i in range(0, len(rows), 10_000):
            for ids in tok([r[lang] for r in rows[i:i + 10_000]], add_special_tokens=False).input_ids:
                count.update(ids)
        seen.update(t for t, n in count.items() if n >= minimum)
    short = {i for i in latin if len(pieces[i].lstrip("\u2581")) <= 2}
    target = special + [tok.convert_tokens_to_ids(TARGET)] + sorted((set(seen) & latin) | short)
    print(f"Vocabulary: {len(source)} source and {len(target)} target pieces of {len(pieces)}")
    return pieces, source, target


def export_vocab(tok, pieces, source, target, out):
    """source.tsv: score <tab> piece, for segmentation. target.txt: one piece per line."""
    import sentencepiece as spm
    from huggingface_hub import hf_hub_download

    sp = spm.SentencePieceProcessor(model_file=hf_hub_download(NAME, "sentencepiece.bpe.model"))
    scores = {sp.id_to_piece(i): sp.get_score(i) for i in range(sp.get_piece_size())
              if not sp.is_control(i) and not sp.is_unknown(i)}
    marks = set(source[:3 + len(SOURCES)]) | set(target[:4])
    name = lambda i: "" if i in marks else pieces[i]
    with open(out / "source.tsv", "w", encoding="utf-8", newline="\n") as f:
        f.writelines(f"{scores.get(name(i), '')}\t{name(i)}\n" for i in source)
    with open(out / "target.txt", "w", encoding="utf-8", newline="\n") as f:
        f.writelines(f"{name(i)}\n" for i in target)
    return {"unk": 0, "sourceEos": 1, "targetEos": 1, "targetStart": 3,
            **{f"source_{k}": 3 + n for n, k in enumerate(SOURCES)}}


def write_checks(tok, model, source, out, folder):
    """Reference tokens and translations for TranslatorParityTest."""
    new = {old: i for i, old in enumerate(source)}
    for lang, code in SOURCES.items():
        tok.src_lang = code
        with torch.no_grad(), open(out / f"check.{lang}.tsv", "w", encoding="utf-8", newline="\n") as f:
            for text in (folder / f"check_{lang}.txt").read_text("utf-8").splitlines():
                enc = tok(text, return_tensors="pt")
                ids = model.generate(**enc, num_beams=4, max_new_tokens=200,
                                     forced_bos_token_id=tok.convert_tokens_to_ids(TARGET))
                tokens = " ".join(str(new.get(i, 0)) for i in enc.input_ids[0].tolist())
                f.write(f"{text}\t{tokens}\t{tok.decode(ids[0], skip_special_tokens=True)}\n")


def main():
    from transformers import AutoModelForSeq2SeqLM, AutoTokenizer
    p = argparse.ArgumentParser()
    p.add_argument("out", type=Path)
    a = p.parse_args()
    a.out.mkdir(parents=True, exist_ok=True)
    tok = AutoTokenizer.from_pretrained(NAME)
    model = AutoModelForSeq2SeqLM.from_pretrained(NAME).eval()
    pieces, source, target = choose_vocab(tok)
    write_checks(tok, model, source, a.out, Path(__file__).parent)
    config = export_graphs(model, a.out, source, target)
    config.update(export_vocab(tok, pieces, source, target, a.out))
    (a.out / "config.json").write_text(json.dumps(config))


if __name__ == "__main__":
    main()
