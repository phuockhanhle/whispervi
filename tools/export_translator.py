"""Export a MarianMT or NLLB model to two INT8 ONNX graphs plus a plain-text vocabulary.

encoder.int8.onnx  input_ids[1,S] -> cross_{k,v}_i[1,H,S,D]
decoder.int8.onnx  one token per beam; reorders its own cache with beam_idx

The caller only passes tensors along, so the Kotlin beam search stays small.
"""
import argparse, json, tempfile
from pathlib import Path

import torch
from torch import nn


class Encoder(nn.Module):
    def __init__(self, model):
        super().__init__()
        self.encoder, self.layers = model.model.encoder, model.model.decoder.layers

    def forward(self, input_ids):
        hidden = self.encoder(input_ids=input_ids, attention_mask=torch.ones_like(input_ids)).last_hidden_state
        out = []
        for layer in self.layers:
            a = layer.encoder_attn
            for proj in (a.k_proj, a.v_proj):
                x = proj(hidden)
                out.append(x.view(1, -1, a.num_heads, a.head_dim).transpose(1, 2))
        return tuple(out)


class Decoder(nn.Module):
    """A single decoding step written out by hand, so the cache may start empty."""

    def __init__(self, model):
        super().__init__()
        self.decoder, self.lm_head = model.model.decoder, model.lm_head
        self.bias = getattr(model, "final_logits_bias", None)
        self.scale = model.config.d_model ** 0.5 if model.config.scale_embedding else 1.0
        self.pre_norm = model.config.model_type == "m2m_100"
        emb = self.decoder.embed_positions
        with torch.no_grad():
            if self.pre_norm:
                table = emb.get_embedding(512, emb.embedding_dim, emb.padding_idx)[emb.padding_idx + 1:]
            else:
                table = emb.weight[:512]
        self.register_buffer("positions", table.clone().float())

    @staticmethod
    def attend(a, q, k, v):
        b = q.shape[0]
        q = a.q_proj(q).view(b, 1, a.num_heads, a.head_dim).transpose(1, 2)
        w = torch.softmax(torch.matmul(q, k.transpose(2, 3)) * a.head_dim ** -0.5, dim=-1)
        return a.out_proj(torch.matmul(w, v).transpose(1, 2).reshape(b, 1, a.num_heads * a.head_dim))

    def forward(self, token, position, beam_idx, *cache):
        n = len(self.decoder.layers)
        cross, past = cache[: 2 * n], cache[2 * n:]
        x = self.decoder.embed_tokens.weight[token] * self.scale + self.positions[position]
        present = []
        for i, layer in enumerate(self.decoder.layers):
            a = layer.self_attn
            residual, h = x, layer.self_attn_layer_norm(x) if self.pre_norm else x
            b = h.shape[0]
            k = a.k_proj(h).view(b, 1, a.num_heads, a.head_dim).transpose(1, 2)
            v = a.v_proj(h).view(b, 1, a.num_heads, a.head_dim).transpose(1, 2)
            k = torch.cat([past[2 * i].index_select(0, beam_idx), k], dim=2)
            v = torch.cat([past[2 * i + 1].index_select(0, beam_idx), v], dim=2)
            present += [k, v]
            x = residual + self.attend(a, h, k, v)
            if not self.pre_norm:
                x = layer.self_attn_layer_norm(x)
            residual, h = x, layer.encoder_attn_layer_norm(x) if self.pre_norm else x
            x = residual + self.attend(layer.encoder_attn, h, cross[2 * i], cross[2 * i + 1])
            if not self.pre_norm:
                x = layer.encoder_attn_layer_norm(x)
            residual, h = x, layer.final_layer_norm(x) if self.pre_norm else x
            x = residual + layer.fc2(layer.activation_fn(layer.fc1(h)))
            if not self.pre_norm:
                x = layer.final_layer_norm(x)
        if getattr(self.decoder, "layer_norm", None) is not None:
            x = self.decoder.layer_norm(x)
        logits = self.lm_head(x[:, 0])
        if self.bias is not None:
            logits = logits + self.bias
        return (torch.log_softmax(logits, dim=-1), *present)


def export_graphs(model, out):
    from onnxruntime.quantization import QuantType, quantize_dynamic

    model = model.eval().float()
    n = len(model.model.decoder.layers)
    a = model.model.decoder.layers[0].self_attn
    names = [f"{t}_{i}" for i in range(n) for t in ("k", "v")]
    out.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as tmp, torch.no_grad():
        ids = torch.tensor([[5, 6, 7, 8, 9, model.config.eos_token_id]])
        enc = Encoder(model).eval()
        cross = enc(ids)
        torch.onnx.export(
            enc, (ids,), f"{tmp}/encoder.onnx", opset_version=17, dynamo=False,
            input_names=["input_ids"], output_names=[f"cross_{x}" for x in names],
            dynamic_axes={"input_ids": {1: "s"}, **{f"cross_{x}": {2: "s"} for x in names}})
        beams = 2
        past = [torch.randn(beams, a.num_heads, 3, a.head_dim) for _ in range(2 * n)]
        args = (torch.tensor([[1], [2]]), torch.tensor([3]), torch.tensor([0, 1]), *cross, *past)
        torch.onnx.export(
            Decoder(model).eval(), args, f"{tmp}/decoder.onnx", opset_version=17, dynamo=False,
            input_names=["token", "position", "beam_idx", *[f"cross_{x}" for x in names], *[f"past_{x}" for x in names]],
            output_names=["logprobs", *[f"present_{x}" for x in names]],
            dynamic_axes={"token": {0: "b"}, "beam_idx": {0: "b"}, "logprobs": {0: "b"},
                          **{f"cross_{x}": {2: "s"} for x in names},
                          **{f"past_{x}": {0: "pb", 2: "t"} for x in names},
                          **{f"present_{x}": {0: "b", 2: "t1"} for x in names}})
        for part in ("encoder", "decoder"):
            quantize_dynamic(f"{tmp}/{part}.onnx", out / f"{part}.int8.onnx",
                             weight_type=QuantType.QInt8, per_channel=True,
                             op_types_to_quantize=["MatMul", "Gather"])
    return {"layers": n, "heads": a.num_heads, "headDim": a.head_dim}


def export_vocab(name, tok, model, out):
    """vocab.tsv: id <tab> score <tab> piece, in id order. Scores drive segmentation."""
    import sentencepiece as spm
    from huggingface_hub import hf_hub_download

    marian = model.config.model_type == "marian"
    sp = spm.SentencePieceProcessor(model_file=hf_hub_download(name, "source.spm" if marian else "sentencepiece.bpe.model"))
    scores = {sp.id_to_piece(i): sp.get_score(i) for i in range(sp.get_piece_size())
              if not sp.is_control(i) and not sp.is_unknown(i)}
    size, known = model.config.vocab_size, len(tok)  # len(tok) is slow, so ask once
    with open(out / "vocab.tsv", "w", encoding="utf-8", newline="\n") as f:
        for i in range(size):
            piece = tok.convert_ids_to_tokens(i) if i < known else None
            piece = "" if piece is None else piece
            f.write(f"{i}\t{scores.get(piece, '')}\t{piece}\n")
    if marian:
        sources = {}
        prefix = [tok.get_vocab()[">>vie<<"]] if ">>vie<<" in tok.get_vocab() else []
        start = [model.config.decoder_start_token_id]
    else:
        prefix = []
        sources = {k: tok.convert_tokens_to_ids(v) for k, v in {"en": "eng_Latn", "fr": "fra_Latn"}.items()}
        start = [model.config.decoder_start_token_id, tok.convert_tokens_to_ids("vie_Latn")]
    return {"algorithm": "unigram" if marian else "bpe", "unk": tok.unk_token_id, "eos": tok.eos_token_id,
            "pad": tok.pad_token_id, "prefix": prefix, "start": start,
            **{f"source_{k}": v for k, v in sources.items()}}


def write_check(tok, model, out, texts):
    """Reference tokens and translations for TranslatorParityTest."""
    with torch.no_grad(), open(out / "check.tsv", "w", encoding="utf-8", newline="\n") as f:
        extra = {} if model.config.model_type == "marian" else {"forced_bos_token_id": tok.convert_tokens_to_ids("vie_Latn")}
        mark = ">>vie<< " if ">>vie<<" in tok.get_vocab() else ""
        for text in texts:
            enc = tok(mark + text, return_tensors="pt")
            ids = model.generate(**enc, num_beams=4, max_new_tokens=200, **extra)
            f.write("\t".join([text, " ".join(map(str, enc.input_ids[0].tolist())),
                               tok.decode(ids[0], skip_special_tokens=True)]) + "\n")


def main():
    from transformers import AutoModelForSeq2SeqLM, AutoTokenizer
    p = argparse.ArgumentParser()
    p.add_argument("model")
    p.add_argument("out", type=Path)
    p.add_argument("--source", help="NLLB language of the --check sentences, such as fra_Latn")
    p.add_argument("--check", type=Path, help="Text file, one sentence per line")
    a = p.parse_args()
    tok = AutoTokenizer.from_pretrained(a.model, **({"src_lang": a.source} if a.source else {}))
    model = AutoModelForSeq2SeqLM.from_pretrained(a.model)
    config = export_graphs(model, a.out)
    config.update(export_vocab(a.model, tok, model, a.out))
    (a.out / "config.json").write_text(json.dumps(config))
    if a.check:
        write_check(tok, model, a.out, [t for t in a.check.read_text("utf-8").splitlines() if t.strip()])


if __name__ == "__main__":
    main()
