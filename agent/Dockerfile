FROM python:3.12-alpine

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PIP_NO_CACHE_DIR=1

WORKDIR /app

COPY agent/requirements.txt /app/agent/requirements.txt
RUN pip install --no-cache-dir -r /app/agent/requirements.txt \
    && addgroup -S -g 10001 equipops \
    && adduser -S -D -H -u 10001 -G equipops equipops

COPY agent/app /app/agent/app
COPY agent/corpus /app/agent/corpus
COPY docs/licenses /app/docs/licenses

WORKDIR /app/agent
USER 10001
EXPOSE 8000
CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8000"]