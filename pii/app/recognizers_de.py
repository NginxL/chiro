"""German recognizers for chiro, built from conf/recognizers-de.yaml.

Presidio 2.2.366 ships German recognizers (tax ID, tax number, social insurance number,
health insurance number, licence plate, ...) but disables them by default and only matches
the unspaced forms. This module enables them and adds what they do not cover:

- spaced and dotted print forms of the checksummed numbers ("12 345 678 901", "12 150790 M 123")
- street addresses and postcode + city
- dates of birth (a date close after a birth-date keyword)
- identifiers that only a label makes personal ("Kundennummer: 4711-0815")
- German context words for Presidio's phone recognizer
"""

import re
from pathlib import Path
from typing import List, Optional

import yaml
from presidio_analyzer import (
    AnalysisExplanation,
    EntityRecognizer,
    LocalRecognizer,
    Pattern,
    PatternRecognizer,
    RecognizerResult,
)
from presidio_analyzer.nlp_engine import NlpArtifacts
from presidio_analyzer.predefined_recognizers import (
    DeFuehrerscheinRecognizer,
    DeHealthInsuranceRecognizer,
    DeIdCardRecognizer,
    DeKfzRecognizer,
    DePassportRecognizer,
    DeSocialSecurityRecognizer,
    DeTaxIdRecognizer,
    DeTaxNumberRecognizer,
    PhoneRecognizer,
)

LANG = "de"

# Presidio's own German recognizers that chiro turns on. Business identifiers (VAT ID,
# Handelsregister) and doctor/practice numbers (LANR, BSNR) stay off; a bare postcode
# (DePlzRecognizer) is not personal on its own and DePostcodeCityRecognizer covers addresses.
BUILTIN_DE = [
    DeTaxIdRecognizer,
    DeTaxNumberRecognizer,
    DeSocialSecurityRecognizer,
    DeHealthInsuranceRecognizer,
    DeKfzRecognizer,
    DeIdCardRecognizer,
    DePassportRecognizer,
    DeFuehrerscheinRecognizer,
]

PHONE_CONTEXT_DE = ["telefon", "tel", "mobil", "handy", "fax", "rufnummer", "telefonnummer",
                    "mobilnummer", "durchwahl", "erreichbar"]

DATE_RE = re.compile(
    r"\b(?:0?[1-9]|[12]\d|3[01])\s?\.\s?(?:0?[1-9]|1[0-2])\s?\.\s?(?:19|20)?\d{2}\b"
    r"|\b(?:0?[1-9]|[12]\d|3[01])\.?\s+(?:Januar|Jänner|Februar|März|April|Mai|Juni|Juli|August"
    r"|September|Oktober|November|Dezember|Jan|Feb|Mär|Apr|Jun|Jul|Aug|Sep|Sept|Okt|Nov|Dez)\.?"
    r"\s+(?:19|20)\d{2}\b"
    r"|\b(?:19|20)\d{2}-(?:0[1-9]|1[0-2])-(?:0[1-9]|[12]\d|3[01])\b"
)
# A keyed value: letters/digits with inner separators, at least one digit, no line break.
VALUE_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9 ./-]*[A-Za-z0-9]|[0-9]")


class SpacedChecksumRecognizer(PatternRecognizer):
    """Matches a spaced or dotted print form, validates with a built-in recognizer's checksum
    after removing the separators."""

    def __init__(self, name: str, entity: str, regex: str, score: float, context: List[str],
                 validator: PatternRecognizer):
        self._validator = validator
        super().__init__(supported_entity=entity, name=name, supported_language=LANG,
                         patterns=[Pattern(f"{name} spaced", regex, score)], context=context)

    def validate_result(self, pattern_text: str) -> Optional[bool]:
        compact = re.sub(r"[\s.]", "", pattern_text)
        if compact == pattern_text:
            return False  # unspaced form: the built-in recognizer reports it
        return bool(self._validator.validate_result(compact))


def norm_label(label: str) -> str:
    """'Kunden-Nr.:' -> 'kundennummer', 'Steuer-IdNr' -> 'steueridnummer'."""
    s = re.sub(r"[\s.:\-]", "", label.lower())
    return s[:-2] + "nummer" if s.endswith("nr") else s


class KeyedValueRecognizer(LocalRecognizer):
    """A value shortly after a label, e.g. 'Kundennummer: 4711 0815' or
    'Geburtsdatum\\n01.02.1990'. The label itself is not part of the entity. Labels are either
    a keyword list or a regex for label-shaped words, minus an exclude list."""

    def __init__(self, name: str, entity: str, score: float, max_gap: int,
                 keywords: Optional[List[str]] = None, label_regex: Optional[str] = None,
                 exclude: Optional[List[str]] = None, value: str = "id", min_digits: int = 4,
                 entity_overrides: Optional[dict] = None):
        self.entity = entity
        self.score = score
        self.max_gap = max_gap
        self.value_kind = value
        self.min_digits = min_digits
        self.overrides = {norm_label(k): v for k, v in (entity_overrides or {}).items()}
        self.exclude = {norm_label(k) for k in (exclude or [])}
        if label_regex:
            self.keyword_re = re.compile(label_regex)
        else:
            # Longest keyword first so "geboren am" wins over "geboren".
            kws = sorted(keywords, key=len, reverse=True)
            self.keyword_re = re.compile(
                r"(?<![\wäöüß])(" + "|".join(re.escape(k) for k in kws) + r")(?![a-zäöüß])",
                re.IGNORECASE)
        entities = sorted({entity, *self.overrides.values()})
        super().__init__(supported_entities=entities, name=name, supported_language=LANG)

    def load(self) -> None:
        pass

    def _value_in(self, text: str, start: int) -> Optional[tuple]:
        window = text[start:start + self.max_gap]
        # Allow ":", "-", ".", spaces and one line break between keyword and value.
        lead = re.match(r"[\s:.\-–#()]*?(?:Nr\.?|Nummer)?[\s:.\-–#]*", window)
        pos = lead.end() if lead else 0
        if window[:pos].count("\n") > 1:
            return None
        rest = window[pos:]
        if self.value_kind == "date":
            m = DATE_RE.match(rest)
            return (start + pos, start + pos + m.end()) if m else None
        line = rest.split("\n", 1)[0]
        m = VALUE_RE.match(line)
        if not m:
            return None
        value = m.group(0).rstrip(" ./-")
        # Stop at a double space (next column in pdftotext output).
        value = re.split(r"\s{2,}", value)[0]
        if sum(c.isdigit() for c in value) < self.min_digits:
            return None
        return (start + pos, start + pos + len(value))

    def analyze(self, text: str, entities: List[str],
                nlp_artifacts: Optional[NlpArtifacts] = None) -> List[RecognizerResult]:
        results = []
        for m in self.keyword_re.finditer(text):
            label = norm_label(m.group(1))
            if label in self.exclude:
                continue
            span = self._value_in(text, m.end())
            if not span:
                continue
            entity = self.overrides.get(label, self.entity)
            if entities and entity not in entities:
                continue
            results.append(RecognizerResult(
                entity_type=entity, start=span[0], end=span[1], score=self.score,
                analysis_explanation=AnalysisExplanation(
                    recognizer=self.name, original_score=self.score,
                    textual_explanation=f"value after keyword '{m.group(1)}'"),
                recognition_metadata={
                    RecognizerResult.RECOGNIZER_NAME_KEY: self.name,
                    RecognizerResult.RECOGNIZER_IDENTIFIER_KEY: self.id,
                }))
        return EntityRecognizer.remove_duplicates(results)


def german_recognizers(conf_path: Path) -> List[EntityRecognizer]:
    conf = yaml.safe_load(conf_path.read_text(encoding="utf-8"))
    recs: List[EntityRecognizer] = [cls(supported_language=LANG) for cls in BUILTIN_DE]
    recs.append(PhoneRecognizer(supported_language=LANG, context=PHONE_CONTEXT_DE,
                                supported_regions=("DE", "AT", "CH"),
                                name="DePhoneRecognizer"))
    validators = {
        "steuer_id": DeTaxIdRecognizer(supported_language=LANG),
        "rvnr": DeSocialSecurityRecognizer(supported_language=LANG),
        "kvnr": DeHealthInsuranceRecognizer(supported_language=LANG),
    }
    for p in conf.get("patterns", []):
        recs.append(PatternRecognizer(
            supported_entity=p["entity"], name=p["name"], supported_language=LANG,
            patterns=[Pattern(x["name"], x["regex"], x["score"]) for x in p["patterns"]],
            context=p.get("context")))
    for c in conf.get("checksums", []):
        recs.append(SpacedChecksumRecognizer(
            name=c["name"], entity=c["entity"], regex=c["regex"], score=c["score"],
            context=c.get("context"), validator=validators[c["algorithm"]]))
    for k in conf.get("keyed", []):
        recs.append(KeyedValueRecognizer(
            name=k["name"], entity=k["entity"], score=k["score"], max_gap=k["max_gap"],
            keywords=k.get("keywords"), label_regex=k.get("label_regex"),
            exclude=k.get("exclude"), value=k.get("value", "id"),
            min_digits=k.get("min_digits", 4), entity_overrides=k.get("entity_overrides")))
    return recs


# --- Text normalisation and result filtering around Presidio (German variants) ------------

# Runs of 4+ single characters separated by single spaces: comb fields in PDF forms come out
# as "D E 1 2 3 4 ...", which no pattern matches.
SPACED_RUN = re.compile(r"(?<!\S)\S(?: \S){3,}(?!\S)")


def despace(text: str) -> tuple[str, List[int]]:
    """Collapse letter-spaced runs. Returns the new text and, for each of its characters, the
    index of that character in the original text."""
    out, index, pos = [], [], 0
    for m in SPACED_RUN.finditer(text):
        out.append(text[pos:m.start()])
        index.extend(range(pos, m.start()))
        for i in range(m.start(), m.end(), 2):
            out.append(text[i])
            index.append(i)
        pos = m.end()
    out.append(text[pos:])
    index.extend(range(pos, len(text)))
    return "".join(out), index


def load_allow_list(path: Path) -> set[str]:
    return {ln.strip().lower() for ln in path.read_text(encoding="utf-8").splitlines()
            if ln.strip() and not ln.startswith("#")}


def allowed_person(span_text: str, allow: set[str]) -> bool:
    words = re.findall(r"[\wäöüß.]+", span_text.lower())
    return bool(words) and all(w in allow for w in words)
