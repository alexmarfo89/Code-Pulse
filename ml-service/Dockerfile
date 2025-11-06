# syntax=docker/dockerfile:1.7

FROM python:3.11-slim AS build
WORKDIR /wheels
COPY requirements.txt .
RUN pip wheel --no-cache-dir --wheel-dir /wheels/dist -r requirements.txt

FROM python:3.11-slim
WORKDIR /app
COPY --from=build /wheels/dist /wheels/dist
COPY requirements.txt .
RUN pip install --no-cache-dir --no-index --find-links /wheels/dist -r requirements.txt \
    && rm -rf /wheels
COPY src ./src
EXPOSE 8000
CMD ["uvicorn", "src.main:app", "--host", "0.0.0.0", "--port", "8000"]
