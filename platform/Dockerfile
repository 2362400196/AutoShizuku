FROM python:3.12-slim
WORKDIR /app
RUN pip install --no-cache-dir aiohttp Pillow numpy opencv-python-headless
COPY server.py .
COPY llm_key.txt .
COPY static/ static/
ENV PORT=8787
EXPOSE 8787
CMD ["python", "server.py"]
