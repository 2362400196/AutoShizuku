FROM python:3.12-slim

WORKDIR /app

RUN pip install --no-cache-dir aiohttp==3.10.11

COPY server.py .

ENV PORT=8765
EXPOSE 8765

CMD ["python", "server.py"]
