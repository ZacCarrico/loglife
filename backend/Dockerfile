FROM python:3.12-slim

ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
WORKDIR /app

COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

COPY main.py .

# Cloud Run sets PORT. One worker is plenty for one person's recordings.
CMD exec gunicorn --bind :$PORT --workers 1 --threads 4 --timeout 30 "main:create_app()"
