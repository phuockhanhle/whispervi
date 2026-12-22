# Benchmarks

## Which translator?

100 English and 100 French recordings from the [FLEURS](https://huggingface.co/datasets/google/fleurs) test set (CC-BY-4.0), 33 minutes in total. Each translator received the real Parakeet transcript, mistakes included. Higher chrF and BLEU are better.

| Translator | EN→VI chrF | EN→VI BLEU | FR→VI chrF | FR→VI BLEU |
|---|---|---|---|---|
| MarianMT (OPUS-MT) | 50.7 | 32.3 | 44.8 | 26.3 |
| NLLB-200 600M | 53.7 | 36.2 | **49.8** | **31.6** |
| Hy-MT3 1.8B Q4 | **55.9** | **37.8** | 49.7 | 30.5 |

**Choice: NLLB-200 600M.** MarianMT made serious French errors. For example, it turned "sa tournée" (the band's tour) into "của cô ấy" (hers). Hy-MT3 was best in English and level in French, but its file is 1.35 GB, which would not fit the 2 GB memory budget next to Parakeet.

With 100 sentences per language, differences of a point or two are not meaningful.

## What shipped

The app uses its own INT8 conversion, which scores 26,617 Vietnamese word pieces instead of all 256,204.

| Beams | EN→VI chrF | FR→VI chrF | Seconds per sentence |
|---|---|---|---|
| 1 | 53.2 | 47.5 | 1.16 |
| 2 | 53.7 | 48.6 | 1.20 |
| **4** | **54.2** | **49.2** | 1.28 |

## Speech recognition

Parakeet TDT 0.6B v3, INT8, on the same recordings.

| Language | Word error rate | Processing time / audio time |
|---|---|---|
| English | 5.7% | 0.04 |
| French | 6.1% | 0.04 |

Numbers written as digits instead of words count as errors, so real accuracy is slightly better.

## Memory

The whole pipeline peaked at 1.67 GB in the desktop CLI.

## Limits of these numbers

Times were measured on 4-core GitHub servers, whose speed varies between runs. **They say nothing reliable about the Galaxy S25.** FLEURS is clean, read speech, so expect more mistakes with noise, accents and conversation.

## Galaxy S25: to be measured

| Test | Target | Result |
|---|---|---|
| Captured, 30 min locked | 99% or more | |
| Translation delay, typical / slowest 5% | under 3 s | |
| Peak memory | under 2 GB | |
| Battery used in 1 hour | | |
| Still running after 1 hour locked | Yes | |

Reproduce the comparison with the **Compare models** workflow.
