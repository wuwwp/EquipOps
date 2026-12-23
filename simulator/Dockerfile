FROM python:3.12-alpine
WORKDIR /app
COPY equipops_simulator.py /app/equipops_simulator.py
RUN chmod 444 /app/equipops_simulator.py
USER 10001:10001
ENTRYPOINT ["python3", "/app/equipops_simulator.py"]