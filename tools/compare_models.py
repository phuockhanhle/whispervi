"""Measure speech recognition and compare translators on FLEURS (EN/FR -> VI).

Translators receive the real Parakeet transcript, not clean text, because that is
what the app gives them. Runs in GitHub Actions; see .github/workflows/compare.yml.
"""
import argparse, csv, io, json, re, subprocess, sys, tarfile, time, unicodedata, urllib.request
from pathlib import Path

FLEURS = "https://huggingface.co/datasets/google/fleurs/resolve/main/data"
LANGS = {"en": ("en_us", "English", "eng_Latn"), "fr": ("fr_fr", "French", "fra_Latn")}


def rows(config):
    with urllib.request.urlopen(f"{FLEURS}/{config}/test.tsv") as r:
        return list(csv.reader(io.TextIOWrapper(r, "utf-8"), delimiter="\t", quoting=csv.QUOTE_NONE))


def norm(text):
    text = unicodedata.normalize("NFKC", text).lower().replace("’", "'")
    return " ".join(re.sub(r"[^\w\s']", " ", text).split())


def load(lang, limit):
    """One recording per sentence that also has a Vietnamese reference."""
    vi = {r[0]: r[2] for r in rows("vi_vn")}
    wanted, seen = {}, set()
    for r in rows(LANGS[lang][0]):
        if r[0] in vi and r[0] not in seen and len(wanted) < limit:
            seen.add(r[0])
            wanted[r[1]] = {"id": r[0], "source": r[2], "reference": vi[r[0]]}
    import soundfile as sf
    with urllib.request.urlopen(f"{FLEURS}/{LANGS[lang][0]}/audio/test.tar.gz") as r:
        with tarfile.open(fileobj=r, mode="r|gz") as tar:
            for m in tar:
                name = Path(m.name).name
                if name in wanted:
                    audio, rate = sf.read(io.BytesIO(tar.extractfile(m).read()), dtype="float32")
                    wanted[name].update(audio=audio, rate=rate)
    return [w for w in wanted.values() if "audio" in w]


def transcribe(items, model_dir):
    import sherpa_onnx
    d = Path(model_dir)
    asr = sherpa_onnx.OfflineRecognizer.from_transducer(
        encoder=str(d / "encoder.int8.onnx"), decoder=str(d / "decoder.int8.onnx"),
        joiner=str(d / "joiner.int8.onnx"), tokens=str(d / "tokens.txt"),
        num_threads=4, model_type="nemo_transducer")
    seconds = spent = 0
    for it in items:
        s = asr.create_stream()
        s.accept_waveform(it["rate"], it["audio"])
        t = time.time()
        asr.decode_stream(s)
        spent += time.time() - t
        seconds += len(it["audio"]) / it["rate"]
        it["asr"] = s.result.text.strip()
        del it["audio"]
    import jiwer
    return {"wer": jiwer.wer([norm(i["source"]) for i in items], [norm(i["asr"]) for i in items]),
            "rtf": spent / seconds, "audio_s": seconds}


def seq2seq(name, src=None):
    import torch
    from transformers import AutoModelForSeq2SeqLM, AutoTokenizer
    tok = AutoTokenizer.from_pretrained(name, **({"src_lang": src} if src else {}))
    model = AutoModelForSeq2SeqLM.from_pretrained(name).eval()
    extra = {"forced_bos_token_id": tok.convert_tokens_to_ids("vie_Latn")} if src else {}
    prefix = ">>vie<< " if ">>vie<<" in tok.get_vocab() else ""

    def run(text):
        with torch.no_grad():
            out = model.generate(**tok(prefix + text, return_tensors="pt"), num_beams=4, max_new_tokens=200, **extra)
        return tok.decode(out[0], skip_special_tokens=True)
    return run


def hymt():
    from huggingface_hub import hf_hub_download
    from llama_cpp import Llama
    llm = Llama(hf_hub_download("tencent/Hy-MT3-1.8B-GGUF", "Hy-MT3-1.8B-Q4_K_M.gguf"),
                n_ctx=1024, n_threads=4, verbose=False)

    def run(text):
        msg = ("Translate the following text into Vietnamese. Note that you should only output "
               f"the translated result without any additional explanation:\n\n{text}")
        r = llm.create_chat_completion([{"role": "user", "content": msg}], temperature=0, repeat_penalty=1.05, max_tokens=300)
        return r["choices"][0]["message"]["content"].strip()
    return run


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--parakeet", required=True)
    p.add_argument("--limit", type=int, default=100)
    p.add_argument("--out", default="comparison.json")
    a = p.parse_args()
    import sacrebleu
    result = {}
    for lang in LANGS:
        items = load(lang, a.limit)
        result[lang] = {"n": len(items), "asr": transcribe(items, a.parakeet), "translators": {}, "items": items}
        print(lang, len(items), result[lang]["asr"], flush=True)
        makers = {
            "MarianMT": lambda: seq2seq(f"Helsinki-NLP/opus-mt-{lang}-vi"),
            "NLLB-600M": lambda: seq2seq("facebook/nllb-200-distilled-600M", LANGS[lang][2]),
            "Hy-MT3-1.8B-Q4": hymt,
        }
        for name, make in makers.items():
            try:
                run = make()
                t = time.time()
                out = [run(i["asr"]) for i in items]
                per = (time.time() - t) / len(items)
                refs = [[i["reference"] for i in items]]
                score = {"chrf": sacrebleu.corpus_chrf(out, refs).score,
                         "bleu": sacrebleu.corpus_bleu(out, refs, lowercase=True).score, "s_per_sentence": per}
                for i, o in zip(items, out):
                    i[name] = o
            except Exception as e:  # report one failure without losing the others
                score = {"error": repr(e)[:300]}
            result[lang]["translators"][name] = score
            print(lang, name, score, flush=True)
        for i in items[:12]:
            print(json.dumps(i, ensure_ascii=False, indent=1), flush=True)
    Path(a.out).write_text(json.dumps(result, ensure_ascii=False, indent=1))


main()
