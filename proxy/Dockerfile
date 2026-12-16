FROM python:3.12-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    TIKTOKEN_CACHE_DIR=/opt/tiktoken-cache

WORKDIR /srv
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

# Pre-fetch the tokenizer vocabulary at build time so the container also works offline.
# If the build machine is offline this step is skipped and the proxy falls back to a char heuristic.
RUN mkdir -p "$TIKTOKEN_CACHE_DIR" && \
    (python -c "import tiktoken; tiktoken.get_encoding('cl100k_base')" || \
     echo "WARNING: tiktoken vocabulary not downloaded")

COPY app ./app
RUN useradd --create-home --uid 10001 proxy && chown -R proxy /srv
USER proxy

ENV PORT=8787 BASE_URL=https://api.anthropic.com
EXPOSE 8787
HEALTHCHECK --interval=30s --timeout=3s --retries=3 \
  CMD python -c "import os,urllib.request as u; u.urlopen(f'http://127.0.0.1:{os.environ[\"PORT\"]}/healthz', timeout=2)"

# IMPORTANT: keep a single worker - the cache and in-flight coalescing live in process memory.
CMD ["sh", "-c", "exec uvicorn app.main:app --host 0.0.0.0 --port ${PORT} --no-access-log"]
