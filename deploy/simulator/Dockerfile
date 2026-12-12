ARG SIMULATOR_BASE_IMAGE=python:3.12-alpine
FROM ${SIMULATOR_BASE_IMAGE}

WORKDIR /app
COPY provider_simulator.py /app/provider_simulator.py

EXPOSE 8090
CMD ["python", "/app/provider_simulator.py"]
