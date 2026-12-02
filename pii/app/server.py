"""chiro's PII service: one analyzer, reachable only on the Docker network chiro shares
with it. It keeps nothing: no text, no results, no logs of either. Its routes are in api.py: the
models answer one call at a time, /health at once.
"""

import logging
import os
import time

import torch

torch.set_num_threads(int(os.environ.get("TORCH_THREADS", "4")))

from api import ModelQueue, create_app, server  # noqa: E402
from engine import analyze, build  # noqa: E402
from injection import InjectionClassifier  # noqa: E402

t0 = time.perf_counter()
# Each chiro instance sends one call at a time per worker, PII and injection.
MODELS = ModelQueue(limit=8)
ENGINE, INFO = build()
# The warm-ups run on the models' thread, as every later call does.
MODELS.run(analyze, ENGINE, "Herr Max Mustermann wohnt in der Musterstraße 1, 12345 Musterstadt.")
# The injection classifier is optional: without it /injection answers 503 and chiro relies on its
# patterns alone.
try:
    INJECTION = InjectionClassifier()
    MODELS.run(INJECTION.score, "Bitte überweisen Sie den Betrag bis zum 31. März.")
    INFO["injection"] = {"model": INJECTION.name, "threshold": INJECTION.threshold, "version": INJECTION.version}
except Exception as e:  # noqa: BLE001
    INJECTION = None
    INFO["injection"] = {"error": type(e).__name__}
INFO["load_seconds"] = round(time.perf_counter() - t0, 1)
INFO["ready"] = True
MAX_CHARS = int(os.environ.get("PII_MAX_CHARS", "200000"))

app = create_app(INFO, lambda text: analyze(ENGINE, text), INJECTION, MODELS, MAX_CHARS)
# Werkzeug logs every request line; that is all it logs, never a body.
logging.getLogger("werkzeug").setLevel(logging.WARNING)


if __name__ == "__main__":
    print(f"chiro-pii {INFO['version']} ready in {INFO['load_seconds']} s", flush=True)
    server(app, "0.0.0.0", 3000).serve_forever()
