FROM python:3.12-slim
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir --disable-pip-version-check -r requirements.txt && mkdir -p /data && chown 10001:10001 /data
COPY service.py reports.py ./
COPY static ./static
USER 10001:10001
ENV MONITOR_DATA=/data PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1
CMD ["python", "service.py"]
