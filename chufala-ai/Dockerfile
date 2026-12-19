FROM python:3.12-slim
COPY --from=ghcr.io/astral-sh/uv:0.9.26 /uv /usr/local/bin/uv
WORKDIR /app
COPY pyproject.toml uv.lock ./
COPY src ./src
RUN uv sync --frozen --no-dev --no-editable
USER 65534:65534
EXPOSE 8010
CMD ["/app/.venv/bin/uvicorn", "chufala_ai.main:app", "--host", "0.0.0.0", "--port", "8010", "--no-access-log"]
