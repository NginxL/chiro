"""chiro's PII analyzer: Presidio with spaCy de_core_news_md NER, GLiNER
urchade/gliner_multi_pii-v1 with its embedding table stored as fp16 and prompted with chiro's
labels only, and Presidio's German recognizers enabled plus chiro's additions
(conf/recognizers-de.yaml). Letter-spaced runs are collapsed before analysis; PERSON hits made
only of pronouns and role words (conf/allow-list-de.txt) are dropped afterwards.

The answer names detector entities (PERSON, IBAN_CODE, DE_TAX_ID, ...); chiro maps them to its
placeholder types and decides which to redact (core: chiro.core.pii.PresidioDetector).
"""

import ctypes
import hashlib
import os
from pathlib import Path

import yaml
from presidio_analyzer import AnalyzerEngine, RecognizerRegistry
from presidio_analyzer.chunkers import CharacterBasedTextChunker
from presidio_analyzer.nlp_engine import NerModelConfiguration, NlpEngineProvider
from presidio_analyzer.predefined_recognizers import GLiNERRecognizer

from recognizers_de import allowed_person, despace, german_recognizers, load_allow_list

CONF = Path(os.environ.get("PII_CONF_DIR", "/conf"))
SPACY_MODEL = "de_core_news_md"


class ChiroGLiNERRecognizer(GLiNERRecognizer):
    """Prompts GLiNER with the configured labels only. Presidio's GLiNERRecognizer appends
    every entity name any recognizer supports to the label list, which roughly doubles the
    labels: slower, and noisier."""

    def _GLiNERRecognizer__create_input_labels(self, entities):  # overrides the private method
        return list(self.gliner_labels)


def half_embeddings(model) -> int:
    """Stores large embedding tables (mdeberta's 250k-token vocabulary, ~70 % of the weights)
    as fp16: identical results, 0.55 GB less. Returns the rows converted."""
    import torch

    class HalfEmbedding(torch.nn.Module):
        def __init__(self, emb: torch.nn.Embedding):
            super().__init__()
            self.weight = torch.nn.Parameter(emb.weight.detach().half(), requires_grad=False)
            self.padding_idx = emb.padding_idx

        def forward(self, ids):
            return torch.nn.functional.embedding(ids, self.weight, self.padding_idx).float()

    halved = 0
    for parent in list(model.modules()):
        for name, child in list(parent.named_children()):
            if isinstance(child, torch.nn.Embedding) and child.num_embeddings > 50_000:
                setattr(parent, name, HalfEmbedding(child))
                halved += child.num_embeddings
    try:  # hand the freed fp32 weights back to the OS
        ctypes.CDLL("libc.so.6").malloc_trim(0)
    except OSError:
        pass
    return halved


def config_version() -> str:
    """Identifies what this analyzer finds: the configuration files and the pinned versions.
    chiro analyses a text again when it changes."""
    h = hashlib.sha256()
    for name in ("gliner.yaml", "recognizers-de.yaml", "allow-list-de.txt"):
        h.update(name.encode())
        h.update((CONF / name).read_bytes())
    h.update(Path("/app/requirements.txt").read_bytes() if Path("/app/requirements.txt").exists() else b"")
    return "l-" + h.hexdigest()[:12]


def build() -> tuple[AnalyzerEngine, dict]:
    ner = NerModelConfiguration(
        model_to_presidio_entity_mapping={"PER": "PERSON", "LOC": "LOCATION",
                                          "ORG": "ORGANIZATION"},
        labels_to_ignore=["MISC"],
    )
    nlp_engine = NlpEngineProvider(nlp_configuration={
        "nlp_engine_name": "spacy",
        "models": [{"lang_code": "de", "model_name": SPACY_MODEL}],
        "ner_model_configuration": ner.to_dict(),
    }).create_engine()

    registry = RecognizerRegistry(supported_languages=["de"])
    registry.load_predefined_recognizers(languages=["de"], nlp_engine=nlp_engine)

    g = yaml.safe_load((CONF / "gliner.yaml").read_text(encoding="utf-8"))
    rec = ChiroGLiNERRecognizer(
        supported_language="de",
        entity_mapping=g["labels"],
        model_name=g["model"],
        threshold=float(g["threshold"]),
        map_location="cpu",
        text_chunker=CharacterBasedTextChunker(chunk_size=int(g["chunk_chars"]),
                                               chunk_overlap=int(g["chunk_overlap"])),
    )
    halved = half_embeddings(rec.gliner)
    registry.add_recognizer(rec)
    # The German phone recognizer (context words, DE/AT/CH) replaces the default one.
    registry.remove_recognizer("PhoneRecognizer", language="de")
    for r in german_recognizers(CONF / "recognizers-de.yaml"):
        registry.add_recognizer(r)

    engine = AnalyzerEngine(registry=registry, nlp_engine=nlp_engine, supported_languages=["de"])
    info = {
        "version": config_version(),
        "spacy": SPACY_MODEL,
        "gliner": {"model": g["model"], "threshold": g["threshold"],
                   "embedding_rows_fp16": halved},
        "recognizers": sorted(r.name for r in registry.get_recognizers("de", all_fields=True)),
    }
    return engine, info


_ALLOW: set[str] | None = None


def analyze(engine: AnalyzerEngine, text: str) -> list:
    """Presidio's analysis of the despaced text, offsets mapped back to [text], without
    PERSON hits that are only pronouns and role words."""
    global _ALLOW
    if _ALLOW is None:
        _ALLOW = load_allow_list(CONF / "allow-list-de.txt")
    norm, index = despace(text)
    out = []
    for r in engine.analyze(text=norm, language="de"):
        if r.end <= r.start:
            continue
        if r.entity_type == "PERSON" and allowed_person(norm[r.start:r.end], _ALLOW):
            continue
        r.start, r.end = index[r.start], index[r.end - 1] + 1
        out.append(r)
    return out
