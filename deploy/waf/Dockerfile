ARG WAF_BASE_IMAGE=python:3.12-alpine
FROM ${WAF_BASE_IMAGE}

WORKDIR /app
COPY waf_proxy.py /app/waf_proxy.py

EXPOSE 8080
CMD ["python", "/app/waf_proxy.py"]
