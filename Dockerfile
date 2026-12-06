ARG ES_VERSION=9.5.4
FROM maven:3.9.9-eclipse-temurin-21-alpine AS build
ARG ES_VERSION

WORKDIR /app
COPY pom.xml LICENSE NOTICE ./
COPY src ./src
RUN mvn --batch-mode -Drevision=${ES_VERSION} clean verify

FROM docker.elastic.co/elasticsearch/elasticsearch:${ES_VERSION}
ARG ES_VERSION
RUN --mount=type=bind,from=build,source=/app/target/releases,target=/tmp/synonym-releases,ro \
    bin/elasticsearch-plugin install --batch "file:///tmp/synonym-releases/elasticsearch-analysis-dynamic-synonym-${ES_VERSION}.zip"
