# ----- Stage 1: Build -----
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml .
RUN mvn dependency:go-offline -B
COPY src ./src
RUN mvn clean package -DskipTests -B

# ----- Stage 2: Runtime -----
FROM eclipse-temurin:21-jre
WORKDIR /app

# Python + the mlflow CLI, which generates the serving images' Dockerfiles (generate-dockerfile).
# Keep MLFLOW_VERSION equal to the MLflow server's version (docker-compose.yml, ghcr.io/mlflow/mlflow):
# an unpinned CLI moved to 3.13+, which removed --enable-mlserver and broke every image build.
ARG MLFLOW_VERSION=3.18.0
RUN apt-get update && \
    apt-get install -y --no-install-recommends python3 python3-pip python3-venv docker.io && \
    python3 -m venv /opt/mlflow-venv && \
    /opt/mlflow-venv/bin/pip install --no-cache-dir "mlflow==${MLFLOW_VERSION}" boto3 && \
    apt-get clean && rm -rf /var/lib/apt/lists/*

ENV PATH="/opt/mlflow-venv/bin:${PATH}"

COPY --from=build /app/target/controllers-tmf915-*.jar app.jar

EXPOSE 13082

ENTRYPOINT ["java", "-jar", "app.jar"]
