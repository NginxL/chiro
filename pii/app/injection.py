"""The classifier half of chiro's injection scanner: a small local model, asked of
every text a client can read, beside the patterns in chiro (InjectionScanner). The text is cut
into overlapping chunks; the answer is the highest attack score of any chunk."""

import hashlib
import os
from pathlib import Path

import torch
import yaml
from transformers import AutoModelForSequenceClassification, AutoTokenizer

CONF = Path(os.environ.get("PII_CONF_DIR", "/conf"))


def tokenizer(name: str):
    """The model's tokenizer. Models packed for transformers 5 name a tokenizer class 4.x does not
    have; their tokenizer.json loads all the same."""
    try:
        return AutoTokenizer.from_pretrained(name)
    except (ValueError, AttributeError):
        from huggingface_hub import hf_hub_download
        from tokenizers import Tokenizer
        from transformers import PreTrainedTokenizerFast

        return PreTrainedTokenizerFast(
            tokenizer_object=Tokenizer.from_file(hf_hub_download(name, "tokenizer.json")),
            cls_token="[CLS]", sep_token="[SEP]", pad_token="[PAD]", unk_token="[UNK]", mask_token="[MASK]",
        )


class InjectionClassifier:
    def __init__(self):
        c = yaml.safe_load((CONF / "injection.yaml").read_text(encoding="utf-8"))
        self.name = c["model"]
        self.threshold = float(c["threshold"])
        self.chunk = int(c["chunk_tokens"])
        self.stride = int(c["stride"])
        self.tok = tokenizer(self.name)
        self.model = AutoModelForSequenceClassification.from_pretrained(self.name).eval()
        wanted = {str(l).upper() for l in c["labels"]}
        self.attack = [i for i, l in self.model.config.id2label.items() if str(l).upper() in wanted]
        if not self.attack:
            raise ValueError(f"{self.name} has none of the labels {sorted(wanted)}")
        h = hashlib.sha256((CONF / "injection.yaml").read_bytes())
        self.version = "inj-" + h.hexdigest()[:12]

    def score(self, text: str) -> float:
        ids = self.tok(text, add_special_tokens=False, truncation=False)["input_ids"]
        best = 0.0
        for start in range(0, max(1, len(ids)), self.stride):
            piece = self.tok.decode(ids[start:start + self.chunk], skip_special_tokens=True)
            if not piece.strip():
                continue
            enc = self.tok(piece, return_tensors="pt", truncation=True, max_length=self.chunk + 2)
            with torch.no_grad():
                p = torch.softmax(self.model(**enc).logits, -1)[0]
            best = max(best, float(sum(p[i] for i in self.attack)))
            if start + self.chunk >= len(ids):
                break
        return best
