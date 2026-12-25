FROM python:3.11-slim

WORKDIR /app

RUN apt-get update \
    && apt-get install -y --no-install-recommends curl ffmpeg libgl1 libglib2.0-0 \
    && rm -rf /var/lib/apt/lists/*

COPY requirements.txt .
RUN pip install --no-cache-dir --timeout 120 --retries 5 -r requirements.txt

COPY src ./src
COPY weights ./weights
COPY docker-entrypoint.sh ./docker-entrypoint.sh
RUN sed -i 's/\r$//' ./docker-entrypoint.sh && chmod +x ./docker-entrypoint.sh

ENV AI_MODEL_URL=""
ENV AI_MODEL_PATH=/app/weights/fire-smoke-dfire.pt

EXPOSE 8090
ENTRYPOINT ["./docker-entrypoint.sh"]
