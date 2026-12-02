# chiro's PII service, published as ghcr.io/verbindolai/chiro-pii:
# Python packages in the image (about 2.5 GB), the GLiNER and prompt-guard models (1.6 GB) in the
# Hugging Face cache at /models, a volume, downloaded at the first start.
FROM python:3.12.16-slim

ENV PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    HOME=/tmp \
    HF_HOME=/models/hf \
    HF_HUB_DISABLE_TELEMETRY=1 \
    TOKENIZERS_PARALLELISM=false \
    PII_CONF_DIR=/conf

WORKDIR /app
COPY requirements.txt /app/requirements.txt
RUN pip install torch==2.15.0 --index-url https://download.pytorch.org/whl/cpu \
 && pip install -r /app/requirements.txt \
 && pip install "https://github.com/explosion/spacy-models/releases/download/de_core_news_md-3.8.0/de_core_news_md-3.8.0-py3-none-any.whl"
COPY conf /conf
COPY app /app
# The model cache's mount point, owned by the user below, so a named volume there starts writable
# (docker/compose.yaml).
RUN mkdir -p /models && chown 99:100 /models

USER 99:100
EXPOSE 3000
# /health answers at once, also while a model works.
HEALTHCHECK --interval=30s --timeout=5s --start-period=300s \
  CMD python -c "import urllib.request,sys; sys.exit(0 if b'\"ready\"' in urllib.request.urlopen('http://127.0.0.1:3000/health', timeout=4).read() else 1)"
CMD ["python", "server.py"]
