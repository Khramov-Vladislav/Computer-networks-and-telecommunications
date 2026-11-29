FROM python:3.12-slim

RUN pip install --no-cache-dir pika==1.3.2

WORKDIR /app
COPY lab.py .
ENTRYPOINT ["python", "-u", "lab.py"]
